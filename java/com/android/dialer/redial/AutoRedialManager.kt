/*
 * Copyright (C) 2026 RisingOS / Dialer Auto Redial
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.dialer.redial

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.PhoneNumberUtils
import android.util.Log
import android.widget.Toast
import com.android.dialer.R
import com.android.incallui.call.CallList
import com.android.incallui.call.DialerCall
import com.android.incallui.call.TelecomAdapter
import com.android.incallui.call.state.DialerCallState
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates automatic call redialing across the InCall lifecycle, Foreground Service countdown,
 * and Compose UI surfaces (DialerHome & ExpressiveCallFragment).
 */
object AutoRedialManager : CallList.Listener {

    private const val TAG = "AutoRedialManager"
    private const val PLACE_CALL_SETTLE_RETRY_MS = 350L
    private const val MAX_PLACE_CALL_RETRIES = 6
    private const val DIAL_HANDOFF_TIMEOUT_MS = 12_000L

    private data class CallTrackInfo(
        val callId: String,
        var number: String,
        var displayName: String,
        var accountHandle: PhoneAccountHandle?,
        var videoState: Int,
        var isOutgoing: Boolean,
        var isIncoming: Boolean,
        var isEmergency: Boolean,
        var isVoicemail: Boolean,
        var isConference: Boolean,
        var wasEverActive: Boolean = false,
        var userInitiatedDisconnect: Boolean = false,
        var autoRingTimedOut: Boolean = false,
        var isRedialAttempt: Boolean = false,
        var speakerApplied: Boolean = false
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lookupExecutor = Executors.newSingleThreadExecutor()
    private val sessionIdGen = AtomicLong(1L)

    private val _sessionFlow = MutableStateFlow<RedialSession?>(null)
    val sessionFlow: StateFlow<RedialSession?> = _sessionFlow.asStateFlow()

    private var appContext: Context? = null
    private var initialized = false

    private val trackedCalls = LinkedHashMap<String, CallTrackInfo>()
    private val processedDisconnectCallIds = ArrayDeque<String>()

    private var activeRedialCallId: String? = null
    private var pendingDialSessionId: Long? = null
    private var ringTimeoutCallId: String? = null
    private var ringTimeoutRunnable: Runnable? = null
    private var dialHandoffTimeoutRunnable: Runnable? = null
    private var pendingPlaceCallRunnable: Runnable? = null

    @JvmStatic
    @Synchronized
    fun init(context: Context) {
        appContext = context.applicationContext
        if (!initialized) {
            initialized = true
            CallList.getInstance().addListener(this)
        }
    }

    @JvmStatic
    fun getCurrentSession(): RedialSession? = _sessionFlow.value

    @JvmStatic
    fun isRedialActive(): Boolean {
        val s = _sessionFlow.value ?: return false
        return s.isWaitingToDial || s.isActiveInCall
    }

    /**
     * Called from [DialerCall.disconnect] when a disconnect is initiated locally.
     * Distinguishes real user hang-ups from our own automatic ring-timeout disconnect.
     */
    @JvmStatic
    fun onLocalDisconnectRequested(call: DialerCall?) {
        if (call == null) return
        val callId = call.id ?: return
        runOnMain {
            val track = trackedCalls[callId]
            if (track != null) {
                if (track.autoRingTimedOut) {
                    // Triggered intentionally by max ring timeout; keep redial loop alive.
                    return@runOnMain
                }
                track.userInitiatedDisconnect = true
            }
            if (callId == activeRedialCallId) {
                Log.i(TAG, "User ended active redial attempt; canceling redial session")
                cancelSessionInternal(showToast = false)
            }
        }
    }

    /**
     * Evaluates a disconnected call and starts/advances an Auto Redial session if appropriate.
     * Idempotent per callId so it can safely be called both by [InCallPresenter.onDisconnect]
     * (to suppress PostCall/error popups) and by [onDisconnect].
     *
     * @return `true` if Auto Redial took over this disconnected call.
     */
    @JvmStatic
    fun handleCallDisconnected(call: DialerCall?): Boolean {
        val ctx = appContext ?: return false
        if (call == null) return false
        val callId = call.id ?: return false

        if (processedDisconnectCallIds.contains(callId)) {
            val s = _sessionFlow.value
            return s != null && s.isWaitingToDial &&
                PhoneNumberUtils.compare(s.number, call.number.orEmpty())
        }
        recordProcessedDisconnect(callId)
        cancelRingTimeoutIfMatches(callId)

        val track = trackedCalls.remove(callId)
        val wasRedialCall = (callId == activeRedialCallId) || (track?.isRedialAttempt == true)
        if (callId == activeRedialCallId) {
            activeRedialCallId = null
        }

        val current = _sessionFlow.value
        if (!RedialPreferences.isEnabled(ctx)) {
            if (wasRedialCall) cancelSessionInternal(showToast = false)
            return false
        }

        if (isAirplaneModeOn(ctx)) {
            if (wasRedialCall) cancelSessionInternal(showToast = false)
            return false
        }

        // Never start/continue auto-redial while another call is live or ringing.
        if (CallList.getInstance().hasLiveCall()) {
            if (wasRedialCall) cancelSessionInternal(showToast = false)
            return false
        }

        val number = (track?.number?.takeIf { it.isNotBlank() } ?: call.number.orEmpty()).trim()
        val cause: DisconnectCause = call.disconnectCause ?: DisconnectCause(DisconnectCause.UNKNOWN)
        val wasEverActive = (track?.wasEverActive == true) || (call.connectTimeMillis > 0L)
        val userEnded = track?.userInitiatedDisconnect == true
        val autoRingTimedOut = track?.autoRingTimedOut == true

        val trigger = RedialTriggerClassifier.classify(
            isOutgoing = track?.isOutgoing ?: call.isOutgoing,
            isIncoming = track?.isIncoming ?: call.isIncoming,
            isEmergency = track?.isEmergency ?: call.isEmergencyCall,
            isVoicemail = track?.isVoicemail ?: call.isVoiceMailNumber,
            isConference = track?.isConference ?: call.isConferenceCall,
            userInitiatedDisconnect = userEnded,
            autoRingTimedOut = autoRingTimedOut,
            wasEverActive = wasEverActive,
            disconnectCode = cause.code,
            disconnectTone = cause.tone,
            disconnectReason = cause.reason,
            number = number
        )

        if (trigger == null) {
            if (wasRedialCall) {
                cancelSessionInternal(showToast = false)
            }
            return false
        }

        val continuingSession = wasRedialCall && current != null &&
            PhoneNumberUtils.compare(current.number, number)
        val nextAttempt = if (continuingSession) current!!.attemptNumber + 1 else 1
        val maxAttempts = RedialPreferences.getMaxAttempts(ctx)

        if (!RedialPreferences.isAttemptAllowed(ctx, nextAttempt)) {
            Log.i(TAG, "Auto redial exhausted max attempts ($maxAttempts)")
            clearTimersAndService()
            _sessionFlow.value = null
            Toast.makeText(
                ctx,
                ctx.getString(R.string.auto_redial_exhausted_toast, maxAttempts),
                Toast.LENGTH_SHORT
            ).show()
            return false
        }

        val timing = RedialPreferences.resolveTiming(ctx, trigger, nextAttempt)
        if (timing == null) {
            if (wasRedialCall) {
                cancelSessionInternal(showToast = false)
            }
            return false
        }

        val preservedAccount = if (RedialPreferences.isPreserveSimEnabled(ctx)) {
            track?.accountHandle ?: call.accountHandle ?: current?.accountHandle
        } else {
            null
        }
        val videoState = track?.videoState ?: call.videoState
        val initialName = (current?.takeIf { continuingSession }?.displayName?.takeIf { it.isNotBlank() })
            ?: track?.displayName?.takeIf { it.isNotBlank() }
            ?: call.cnapName.orEmpty()

        val confirmOnly = RedialPreferences.isConfirmOnlyMode(ctx)
        val sessionId = if (continuingSession) current!!.sessionId else sessionIdGen.getAndIncrement()
        val session = RedialSession(
            sessionId = sessionId,
            number = number,
            displayName = initialName,
            accountHandle = preservedAccount,
            videoState = videoState,
            trigger = trigger,
            attemptNumber = nextAttempt,
            maxAttempts = maxAttempts,
            totalDelaySeconds = timing.delaySeconds,
            remainingSeconds = timing.delaySeconds,
            immediate = timing.immediate,
            state = if (confirmOnly) RedialState.WAITING_CONFIRM else RedialState.COUNTDOWN
        )

        Log.i(
            TAG,
            "Scheduling redial session=$sessionId trigger=$trigger attempt=$nextAttempt/$maxAttempts " +
                "delay=${timing.delaySeconds}s immediate=${timing.immediate} confirmOnly=$confirmOnly"
        )
        _sessionFlow.value = session
        if (initialName.isBlank()) {
            resolveContactNameAsync(ctx, sessionId, number)
        }
        AutoRedialService.startOrUpdate(ctx)
        return true
    }

    /** Updates remaining countdown seconds from [AutoRedialService]. */
    internal fun updateRemainingSeconds(sessionId: Long, remainingSeconds: Int) {
        val current = _sessionFlow.value ?: return
        if (current.sessionId != sessionId || current.state != RedialState.COUNTDOWN) return
        _sessionFlow.value = current.copy(remainingSeconds = remainingSeconds.coerceAtLeast(0))
    }

    /** Immediately places the next redial attempt (from timer expiry or user "Redial Now"). */
    @JvmStatic
    fun triggerRedialNow() {
        runOnMain {
            val ctx = appContext ?: return@runOnMain
            val session = _sessionFlow.value ?: return@runOnMain
            if (!session.isWaitingToDial) return@runOnMain

            if (isAirplaneModeOn(ctx)) {
                cancelSessionInternal(showToast = false)
                return@runOnMain
            }
            if (CallList.getInstance().incomingCall != null) {
                if (RedialPreferences.isCancelOnIncomingEnabled(ctx)) {
                    cancelSessionInternal(showToast = false)
                }
                return@runOnMain
            }

            placeRedialCallWhenIdle(ctx, session, retryCount = 0)
        }
    }

    /** Cancels any active or pending Auto Redial session (from notification, UI banner, or InCall pill). */
    @JvmStatic
    fun cancelSession() {
        runOnMain {
            cancelSessionInternal(showToast = false)
        }
    }

    // region CallList.Listener

    override fun onIncomingCall(call: DialerCall) {
        val ctx = appContext ?: return
        val session = _sessionFlow.value
        if (session != null && session.isWaitingToDial &&
            RedialPreferences.isCancelOnIncomingEnabled(ctx)
        ) {
            Log.i(TAG, "Incoming call arrived; canceling pending Auto Redial")
            cancelSessionInternal(showToast = false)
        }
    }

    override fun onUpgradeToVideo(call: DialerCall) {}
    override fun onUpgradeToRtt(call: DialerCall, rttRequestId: Int) {}
    override fun onSessionModificationStateChange(call: DialerCall) {}
    override fun onWiFiToLteHandover(call: DialerCall) {}
    override fun onHandoverToWifiFailed(call: DialerCall) {}
    override fun onInternationalCallOnWifi(call: DialerCall) {}

    override fun onCallListChange(callList: CallList) {
        val ctx = appContext ?: return

        if (callList.incomingCall != null) {
            val session = _sessionFlow.value
            if (session != null && session.isWaitingToDial &&
                RedialPreferences.isCancelOnIncomingEnabled(ctx)
            ) {
                cancelSessionInternal(showToast = false)
            }
        }

        for (call in callList.allCalls) {
            val callId = call.id ?: continue
            val state = call.state
            if (state == DialerCallState.DISCONNECTED) continue

            val number = call.number.orEmpty().trim()
            val track = trackedCalls.getOrPut(callId) {
                CallTrackInfo(
                    callId = callId,
                    number = number,
                    displayName = call.cnapName.orEmpty(),
                    accountHandle = call.accountHandle,
                    videoState = call.videoState,
                    isOutgoing = call.isOutgoing,
                    isIncoming = call.isIncoming,
                    isEmergency = call.isEmergencyCall,
                    isVoicemail = call.isVoiceMailNumber,
                    isConference = call.isConferenceCall
                )
            }

            if (number.isNotBlank() && track.number.isBlank()) {
                track.number = number
            }
            val cnapName = call.cnapName
            if (!cnapName.isNullOrBlank() && track.displayName.isBlank()) {
                track.displayName = cnapName
            }
            if (call.accountHandle != null) {
                track.accountHandle = call.accountHandle
            }
            track.videoState = call.videoState
            track.isOutgoing = track.isOutgoing || call.isOutgoing
            track.isIncoming = track.isIncoming || call.isIncoming
            track.isEmergency = track.isEmergency || call.isEmergencyCall
            track.isVoicemail = track.isVoicemail || call.isVoiceMailNumber
            track.isConference = track.isConference || call.isConferenceCall

            val session = _sessionFlow.value
            if (track.isOutgoing && !track.isIncoming) {
                // Attach freshly placed redial call to its session.
                if (session != null && pendingDialSessionId == session.sessionId &&
                    (number.isBlank() || PhoneNumberUtils.compare(session.number, number))
                ) {
                    pendingDialSessionId = null
                    cancelDialHandoffTimeout()
                    activeRedialCallId = callId
                    track.isRedialAttempt = true
                    _sessionFlow.value = session.copy(
                        state = if (state == DialerCallState.DIALING) RedialState.RINGING else RedialState.DIALING
                    )
                    scheduleRingTimeoutIfNeeded(ctx, callId)
                } else if (session != null && session.isWaitingToDial &&
                    number.isNotBlank() && !PhoneNumberUtils.compare(session.number, number)
                ) {
                    // User manually called someone else while countdown was active.
                    Log.i(TAG, "User initiated call to another number; canceling Auto Redial")
                    cancelSessionInternal(showToast = false)
                }

                // Apply speakerphone early during redial dialing/ringing if configured.
                if (track.isRedialAttempt && !track.speakerApplied &&
                    RedialPreferences.isSpeakerphoneEnabled(ctx) &&
                    (state == DialerCallState.DIALING || state == DialerCallState.ACTIVE)
                ) {
                    track.speakerApplied = true
                    applySpeakerphone()
                }
            }

            if (state == DialerCallState.ACTIVE) {
                track.wasEverActive = true
                cancelRingTimeoutIfMatches(callId)
                if (callId == activeRedialCallId) {
                    Log.i(TAG, "Redial attempt connected! Completing session.")
                    if (RedialPreferences.isVibrateOnAnswerEnabled(ctx)) {
                        vibrateOnAnswer(ctx)
                    }
                    if (RedialPreferences.isSpeakerphoneEnabled(ctx) && !track.speakerApplied) {
                        track.speakerApplied = true
                        applySpeakerphone()
                    }
                    activeRedialCallId = null
                    clearTimersAndService()
                    _sessionFlow.value = null
                }
            }
        }
    }

    override fun onDisconnect(call: DialerCall) {
        handleCallDisconnected(call)
    }

    // endregion

    private fun placeRedialCallWhenIdle(ctx: Context, session: RedialSession, retryCount: Int) {
        pendingPlaceCallRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPlaceCallRunnable = null

        val callList = CallList.getInstance()
        val hasAnyCall = callList.allCalls.any {
            it.state != DialerCallState.DISCONNECTED && it.state != DialerCallState.IDLE
        }
        if (hasAnyCall && retryCount < MAX_PLACE_CALL_RETRIES) {
            val retry = Runnable {
                val latest = _sessionFlow.value
                if (latest != null && latest.sessionId == session.sessionId && latest.isWaitingToDial) {
                    placeRedialCallWhenIdle(ctx, latest, retryCount + 1)
                }
            }
            pendingPlaceCallRunnable = retry
            mainHandler.postDelayed(retry, PLACE_CALL_SETTLE_RETRY_MS)
            return
        }

        if (ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Missing CALL_PHONE permission; canceling Auto Redial")
            cancelSessionInternal(showToast = false)
            return
        }

        val telecomManager = ctx.getSystemService(TelecomManager::class.java)
        if (telecomManager == null) {
            cancelSessionInternal(showToast = false)
            return
        }

        val uri = Uri.fromParts(PhoneAccount.SCHEME_TEL, session.number, null)
        val extras = Bundle().apply {
            if (RedialPreferences.isPreserveSimEnabled(ctx) && session.accountHandle != null) {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, session.accountHandle)
            }
            if (RedialPreferences.isSpeakerphoneEnabled(ctx)) {
                putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
            }
            if (session.videoState != VideoProfile.STATE_AUDIO_ONLY) {
                putInt(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE, session.videoState)
            }
        }

        pendingDialSessionId = session.sessionId
        _sessionFlow.value = session.copy(state = RedialState.DIALING, remainingSeconds = 0)
        AutoRedialService.stop(ctx)
        scheduleDialHandoffTimeout(session.sessionId)

        try {
            @SuppressLint("MissingPermission")
            telecomManager.placeCall(uri, extras)
            Log.i(TAG, "Placed redial attempt #${session.attemptNumber}")
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException placing redial call", e)
            cancelSessionInternal(showToast = false)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to place redial call", e)
            cancelSessionInternal(showToast = false)
        }
    }

    private fun scheduleRingTimeoutIfNeeded(ctx: Context, callId: String) {
        val timeoutSec = RedialPreferences.getRingTimeoutSeconds(ctx)
        if (timeoutSec <= 0) return
        if (ringTimeoutCallId == callId && ringTimeoutRunnable != null) return

        cancelRingTimeout()
        ringTimeoutCallId = callId
        val task = Runnable {
            ringTimeoutRunnable = null
            ringTimeoutCallId = null
            val call = CallList.getInstance().getCallById(callId) ?: return@Runnable
            val state = call.state
            if (state == DialerCallState.DIALING ||
                state == DialerCallState.CONNECTING ||
                state == DialerCallState.SELECT_PHONE_ACCOUNT
            ) {
                Log.i(TAG, "Max ring timeout (${timeoutSec}s) reached; advancing to next redial attempt")
                trackedCalls[callId]?.autoRingTimedOut = true
                call.disconnect()
            }
        }
        ringTimeoutRunnable = task
        mainHandler.postDelayed(task, timeoutSec * 1000L)
    }

    private fun scheduleDialHandoffTimeout(sessionId: Long) {
        cancelDialHandoffTimeout()
        val task = Runnable {
            dialHandoffTimeoutRunnable = null
            if (pendingDialSessionId == sessionId && activeRedialCallId == null) {
                Log.w(TAG, "Timed out waiting for Telecom to create redial call")
                cancelSessionInternal(showToast = false)
            }
        }
        dialHandoffTimeoutRunnable = task
        mainHandler.postDelayed(task, DIAL_HANDOFF_TIMEOUT_MS)
    }

    private fun cancelDialHandoffTimeout() {
        dialHandoffTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        dialHandoffTimeoutRunnable = null
    }

    private fun cancelRingTimeout() {
        ringTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        ringTimeoutRunnable = null
        ringTimeoutCallId = null
    }

    private fun cancelRingTimeoutIfMatches(callId: String) {
        if (ringTimeoutCallId == callId) {
            cancelRingTimeout()
        }
    }

    private fun clearTimersAndService() {
        pendingDialSessionId = null
        cancelDialHandoffTimeout()
        cancelRingTimeout()
        pendingPlaceCallRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPlaceCallRunnable = null
        appContext?.let { AutoRedialService.stop(it) }
    }

    private fun cancelSessionInternal(showToast: Boolean) {
        val hadSession = _sessionFlow.value != null
        activeRedialCallId = null
        clearTimersAndService()
        _sessionFlow.value = null
        if (showToast && hadSession) {
            appContext?.let {
                Toast.makeText(it, R.string.auto_redial_canceled_toast, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applySpeakerphone() {
        try {
            TelecomAdapter.getInstance().setAudioRoute(CallAudioState.ROUTE_SPEAKER)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to set speakerphone route", e)
        }
    }

    private fun vibrateOnAnswer(ctx: Context) {
        try {
            val vibrator: Vibrator? = ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
            if (vibrator != null && vibrator.hasVibrator()) {
                val pattern = longArrayOf(0L, 120L, 80L, 180L)
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to vibrate on answer", e)
        }
    }

    private fun resolveContactNameAsync(ctx: Context, sessionId: Long, number: String) {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        lookupExecutor.execute {
            val resolved = try {
                val uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(number)
                )
                ctx.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
                }.orEmpty()
            } catch (_: RuntimeException) {
                ""
            }
            if (resolved.isNotBlank()) {
                runOnMain {
                    val cur = _sessionFlow.value
                    if (cur != null && cur.sessionId == sessionId && cur.displayName.isBlank()) {
                        _sessionFlow.value = cur.copy(displayName = resolved)
                        if (cur.isWaitingToDial) {
                            AutoRedialService.startOrUpdate(ctx)
                        }
                    }
                }
            }
        }
    }

    private fun isAirplaneModeOn(ctx: Context): Boolean =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    private fun recordProcessedDisconnect(callId: String) {
        processedDisconnectCallIds.addLast(callId)
        while (processedDisconnectCallIds.size > 32) {
            processedDisconnectCallIds.removeFirst()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
