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

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.android.dialer.R
import com.android.dialer.main.impl.MainActivity
import com.android.dialer.notification.NotificationChannelId
import com.android.dialer.notification.NotificationChannelManager

/**
 * Foreground service that maintains a drift-free Auto Redial countdown, keeps the process alive
 * while the screen is off (when configured), and displays an interactive live notification with
 * "Redial now" and "Cancel" controls.
 */
class AutoRedialService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenOffReceiverRegistered = false
    private var activeSessionId: Long = -1L
    private var activeAttemptNumber: Int = -1
    private var targetElapsedMs: Long = 0L

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (Intent.ACTION_SCREEN_OFF == intent.action &&
                !RedialPreferences.isContinueScreenOffEnabled(this@AutoRedialService)
            ) {
                Log.i(TAG, "Screen turned off and continue-screen-off is disabled; canceling redial")
                AutoRedialManager.cancelSession()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                AutoRedialManager.cancelSession()
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_REDIAL_NOW -> {
                cancelTick()
                AutoRedialManager.triggerRedialNow()
                return START_NOT_STICKY
            }
        }

        val session = AutoRedialManager.getCurrentSession()
        if (session == null || !session.isWaitingToDial) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        NotificationChannelManager.initChannels(this)
        startForegroundSafe(buildNotification(session))
        updateScreenOffWatcher()

        val isNewCountdown = (activeSessionId != session.sessionId) ||
            (activeAttemptNumber != session.attemptNumber) ||
            (session.state == RedialState.COUNTDOWN && tickRunnable == null)
        activeSessionId = session.sessionId
        activeAttemptNumber = session.attemptNumber

        if (session.state == RedialState.WAITING_CONFIRM) {
            cancelTick()
            releaseWakeLock()
            return START_NOT_STICKY
        }

        if (isNewCountdown) {
            startCountdown(session)
        }
        return START_NOT_STICKY
    }

    private fun startCountdown(session: RedialSession) {
        cancelTick()
        val durationMs = if (session.immediate || session.totalDelaySeconds <= 0) {
            RedialPreferences.IMMEDIATE_SETTLE_MS
        } else {
            session.totalDelaySeconds * 1000L
        }

        if (RedialPreferences.isContinueScreenOffEnabled(this)) {
            acquireWakeLock(durationMs + 15_000L)
        } else {
            releaseWakeLock()
        }

        targetElapsedMs = SystemClock.elapsedRealtime() + durationMs

        if (session.immediate || session.totalDelaySeconds <= 0) {
            val task = Runnable {
                tickRunnable = null
                val current = AutoRedialManager.getCurrentSession()
                if (current != null && current.sessionId == session.sessionId && current.isWaitingToDial) {
                    AutoRedialManager.triggerRedialNow()
                } else {
                    stopSelfCleanly()
                }
            }
            tickRunnable = task
            handler.postDelayed(task, durationMs)
            return
        }

        val ticker = object : Runnable {
            override fun run() {
                val current = AutoRedialManager.getCurrentSession()
                if (current == null || current.sessionId != session.sessionId ||
                    current.state != RedialState.COUNTDOWN
                ) {
                    stopSelfCleanly()
                    return
                }
                val remainingMs = targetElapsedMs - SystemClock.elapsedRealtime()
                if (remainingMs <= 0L) {
                    tickRunnable = null
                    AutoRedialManager.updateRemainingSeconds(session.sessionId, 0)
                    AutoRedialManager.triggerRedialNow()
                    return
                }
                val remainingSec = ((remainingMs + 999L) / 1000L).toInt()
                AutoRedialManager.updateRemainingSeconds(session.sessionId, remainingSec)
                val updated = AutoRedialManager.getCurrentSession() ?: return
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, buildNotification(updated))
                val nextDelay = (remainingMs % 1000L).let { if (it == 0L) 1000L else it }
                handler.postDelayed(this, nextDelay)
            }
        }
        tickRunnable = ticker
        handler.postDelayed(ticker, 1000L)
    }

    private fun buildNotification(session: RedialSession): Notification {
        val triggerLabel = triggerLabel(this, session.trigger)
        val attemptLabel = if (session.isUnlimited) {
            getString(R.string.auto_redial_attempt_unlimited, session.attemptNumber)
        } else {
            getString(R.string.auto_redial_attempt_of, session.attemptNumber, session.maxAttempts)
        }

        val title = getString(R.string.auto_redial_notif_title, session.label)
        val subtitle = when {
            session.state == RedialState.WAITING_CONFIRM ->
                getString(R.string.auto_redial_notif_confirm, triggerLabel, attemptLabel)
            session.immediate || session.totalDelaySeconds <= 0 ->
                getString(R.string.auto_redial_notif_immediate, triggerLabel, attemptLabel)
            else ->
                getString(
                    R.string.auto_redial_notif_countdown,
                    triggerLabel,
                    attemptLabel,
                    session.remainingSeconds
                )
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val redialNowIntent = PendingIntent.getService(
            this,
            REQ_REDIAL_NOW,
            Intent(this, AutoRedialService::class.java).setAction(ACTION_REDIAL_NOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = PendingIntent.getService(
            this,
            REQ_CANCEL,
            Intent(this, AutoRedialService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, NotificationChannelId.AUTO_REDIAL)
            .setSmallIcon(R.drawable.ic_ms_replay_24)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent)
            .addAction(
                R.drawable.ic_ms_call_24,
                getString(R.string.auto_redial_action_now),
                redialNowIntent
            )
            .addAction(
                R.drawable.ic_ms_close_24,
                getString(R.string.auto_redial_action_cancel),
                cancelIntent
            )

        if (session.state == RedialState.COUNTDOWN && session.totalDelaySeconds > 0) {
            val elapsed = (session.totalDelaySeconds - session.remainingSeconds)
                .coerceIn(0, session.totalDelaySeconds)
            builder.setProgress(session.totalDelaySeconds, elapsed, false)
        } else if (session.state == RedialState.COUNTDOWN && session.immediate) {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    private fun startForegroundSafe(notification: Notification) {
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "Falling back to untyped startForeground", e)
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (inner: RuntimeException) {
                Log.e(TAG, "Unable to start foreground service", inner)
            }
        }
    }

    private fun updateScreenOffWatcher() {
        val needWatcher = !RedialPreferences.isContinueScreenOffEnabled(this)
        if (needWatcher && !screenOffReceiverRegistered) {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            screenOffReceiverRegistered = true
        } else if (!needWatcher && screenOffReceiverRegistered) {
            unregisterScreenOffWatcher()
        }
    }

    private fun unregisterScreenOffWatcher() {
        if (screenOffReceiverRegistered) {
            try {
                unregisterReceiver(screenOffReceiver)
            } catch (_: IllegalArgumentException) {
            }
            screenOffReceiverRegistered = false
        }
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        releaseWakeLock()
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialer:AutoRedial").apply {
                setReferenceCounted(false)
                acquire(timeoutMs.coerceAtLeast(5_000L))
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to acquire WakeLock", e)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            try {
                if (it.isHeld) it.release()
            } catch (_: RuntimeException) {
            }
        }
        wakeLock = null
    }

    private fun cancelTick() {
        tickRunnable?.let { handler.removeCallbacks(it) }
        tickRunnable = null
    }

    private fun stopSelfCleanly() {
        cancelTick()
        releaseWakeLock()
        unregisterScreenOffWatcher()
        activeSessionId = -1L
        activeAttemptNumber = -1
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: RuntimeException) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        cancelTick()
        releaseWakeLock()
        unregisterScreenOffWatcher()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AutoRedialService"
        private const val NOTIFICATION_ID = 49102
        private const val REQ_OPEN_APP = 4911
        private const val REQ_REDIAL_NOW = 4912
        private const val REQ_CANCEL = 4913

        const val ACTION_START_OR_UPDATE = "com.android.dialer.redial.ACTION_START_OR_UPDATE"
        const val ACTION_REDIAL_NOW = "com.android.dialer.redial.ACTION_REDIAL_NOW"
        const val ACTION_CANCEL = "com.android.dialer.redial.ACTION_CANCEL"

        @JvmStatic
        fun startOrUpdate(context: Context) {
            val intent = Intent(context, AutoRedialService::class.java)
                .setAction(ACTION_START_OR_UPDATE)
            try {
                context.startForegroundService(intent)
            } catch (e: RuntimeException) {
                Log.w(TAG, "startForegroundService failed; trying startService", e)
                try {
                    context.startService(intent)
                } catch (inner: RuntimeException) {
                    Log.e(TAG, "Unable to start AutoRedialService", inner)
                }
            }
        }

        @JvmStatic
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, AutoRedialService::class.java))
            } catch (_: RuntimeException) {
            }
        }

        @JvmStatic
        fun triggerLabel(context: Context, trigger: RedialTrigger): String = when (trigger) {
            RedialTrigger.BUSY -> context.getString(R.string.auto_redial_cause_busy)
            RedialTrigger.REJECTED -> context.getString(R.string.auto_redial_cause_rejected)
            RedialTrigger.NO_ANSWER -> context.getString(R.string.auto_redial_cause_no_answer)
            RedialTrigger.NETWORK_ERROR -> context.getString(R.string.auto_redial_cause_network_error)
            RedialTrigger.CALL_DROPPED -> context.getString(R.string.auto_redial_cause_call_dropped)
        }
    }
}
