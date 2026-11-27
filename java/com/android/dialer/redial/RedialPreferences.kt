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

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.android.dialer.R

/** Policy controlling how a specific [RedialTrigger] should be handled. */
sealed class RedialConditionPolicy {
    object Disabled : RedialConditionPolicy()
    object Immediate : RedialConditionPolicy()
    object UseDefault : RedialConditionPolicy()
    data class FixedSeconds(val seconds: Int) : RedialConditionPolicy()
}

/** Resolved execution timing for a redial attempt. */
data class ResolvedRedialTiming(
    val delaySeconds: Int,
    val immediate: Boolean
)

/** Centralized typed preferences for the Auto Redial feature. */
object RedialPreferences {

    const val KEY_ENABLED = "auto_redial_enabled"
    const val KEY_MODE = "auto_redial_mode"
    const val KEY_MAX_ATTEMPTS = "auto_redial_max_attempts"
    const val KEY_DEFAULT_DELAY = "auto_redial_default_delay"
    const val KEY_CUSTOM_DELAY = "auto_redial_custom_delay"
    const val KEY_PROGRESSIVE_DELAY = "auto_redial_progressive_delay"

    const val KEY_POLICY_BUSY = "auto_redial_policy_busy"
    const val KEY_POLICY_REJECTED = "auto_redial_policy_rejected"
    const val KEY_POLICY_NO_ANSWER = "auto_redial_policy_no_answer"
    const val KEY_POLICY_NETWORK_ERROR = "auto_redial_policy_network_error"
    const val KEY_POLICY_CALL_DROPPED = "auto_redial_policy_call_dropped"

    const val KEY_RING_TIMEOUT = "auto_redial_ring_timeout"
    const val KEY_SPEAKERPHONE = "auto_redial_speakerphone"
    const val KEY_VIBRATE_ON_ANSWER = "auto_redial_vibrate_on_answer"
    const val KEY_PRESERVE_SIM = "auto_redial_preserve_sim"
    const val KEY_CANCEL_ON_INCOMING = "auto_redial_cancel_on_incoming"
    const val KEY_CONTINUE_SCREEN_OFF = "auto_redial_continue_screen_off"
    const val KEY_RESET_DEFAULTS = "auto_redial_reset_defaults"

    const val MODE_AUTO = "auto"
    const val MODE_CONFIRM = "confirm"

    const val POLICY_DISABLED = "disabled"
    const val POLICY_IMMEDIATE = "immediate"
    const val POLICY_DEFAULT = "default"

    const val DELAY_CUSTOM = "custom"

    const val DEFAULT_MAX_ATTEMPTS = "5"
    const val DEFAULT_DELAY_VALUE = "5"
    const val DEFAULT_CUSTOM_DELAY = "10"
    const val DEFAULT_RING_TIMEOUT = "0"

    const val MIN_CUSTOM_DELAY_SEC = 1
    const val MAX_CUSTOM_DELAY_SEC = 300
    const val PROGRESSIVE_STEP_SEC = 5
    const val PROGRESSIVE_MAX_SEC = 60

    /**
     * Short telecom/IMS teardown settle buffer for "Immediate" redials so rapid retries do not
     * collide with the previous call teardown in RIL/IMS.
     */
    const val IMMEDIATE_SETTLE_MS = 900L

    private fun prefs(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context)

    @JvmStatic
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun getMode(context: Context): String =
        prefs(context).getString(KEY_MODE, MODE_AUTO) ?: MODE_AUTO

    fun isConfirmOnlyMode(context: Context): Boolean =
        getMode(context) == MODE_CONFIRM

    /** Returns max attempts, or `0` for unlimited. */
    fun getMaxAttempts(context: Context): Int =
        prefs(context).getString(KEY_MAX_ATTEMPTS, DEFAULT_MAX_ATTEMPTS)?.toIntOrNull()?.coerceAtLeast(0) ?: 5

    fun isAttemptAllowed(context: Context, nextAttemptNumber: Int): Boolean {
        val max = getMaxAttempts(context)
        return max == 0 || nextAttemptNumber <= max
    }

    fun getDefaultDelayRaw(context: Context): String =
        prefs(context).getString(KEY_DEFAULT_DELAY, DEFAULT_DELAY_VALUE) ?: DEFAULT_DELAY_VALUE

    fun getCustomDelaySeconds(context: Context): Int =
        prefs(context).getString(KEY_CUSTOM_DELAY, DEFAULT_CUSTOM_DELAY)
            ?.trim()
            ?.toIntOrNull()
            ?.coerceIn(MIN_CUSTOM_DELAY_SEC, MAX_CUSTOM_DELAY_SEC)
            ?: 10

    fun getDefaultDelaySeconds(context: Context): Int {
        val raw = getDefaultDelayRaw(context)
        return if (raw == DELAY_CUSTOM) {
            getCustomDelaySeconds(context)
        } else {
            raw.toIntOrNull()?.coerceAtLeast(0) ?: 5
        }
    }

    fun isProgressiveDelayEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PROGRESSIVE_DELAY, false)

    fun defaultPolicyRawFor(trigger: RedialTrigger): String = when (trigger) {
        RedialTrigger.BUSY -> POLICY_IMMEDIATE
        RedialTrigger.REJECTED -> POLICY_DISABLED
        RedialTrigger.NO_ANSWER -> POLICY_DEFAULT
        RedialTrigger.NETWORK_ERROR -> POLICY_DEFAULT
        RedialTrigger.CALL_DROPPED -> POLICY_IMMEDIATE
    }

    fun getPolicyRaw(context: Context, trigger: RedialTrigger): String =
        prefs(context).getString(trigger.policyKey, defaultPolicyRawFor(trigger))
            ?: defaultPolicyRawFor(trigger)

    fun parsePolicy(raw: String): RedialConditionPolicy = when (raw) {
        POLICY_DISABLED -> RedialConditionPolicy.Disabled
        POLICY_IMMEDIATE -> RedialConditionPolicy.Immediate
        POLICY_DEFAULT -> RedialConditionPolicy.UseDefault
        else -> {
            val sec = raw.toIntOrNull()
            if (sec != null && sec > 0) RedialConditionPolicy.FixedSeconds(sec)
            else if (sec == 0) RedialConditionPolicy.Immediate
            else RedialConditionPolicy.Disabled
        }
    }

    fun getPolicy(context: Context, trigger: RedialTrigger): RedialConditionPolicy =
        parsePolicy(getPolicyRaw(context, trigger))

    /**
     * Resolves the effective timing for [trigger] at 1-based [nextAttemptNumber], or returns `null`
     * if [trigger] is disabled.
     */
    fun resolveTiming(
        context: Context,
        trigger: RedialTrigger,
        nextAttemptNumber: Int
    ): ResolvedRedialTiming? {
        return computeTiming(
            policy = getPolicy(context, trigger),
            defaultDelaySeconds = getDefaultDelaySeconds(context),
            progressiveDelay = isProgressiveDelayEnabled(context),
            nextAttemptNumber = nextAttemptNumber
        )
    }

    /** Pure calculation helper for timing resolution and unit tests. */
    fun computeTiming(
        policy: RedialConditionPolicy,
        defaultDelaySeconds: Int,
        progressiveDelay: Boolean,
        nextAttemptNumber: Int
    ): ResolvedRedialTiming? {
        val baseSeconds = when (policy) {
            RedialConditionPolicy.Disabled -> return null
            RedialConditionPolicy.Immediate -> 0
            RedialConditionPolicy.UseDefault -> defaultDelaySeconds.coerceAtLeast(0)
            is RedialConditionPolicy.FixedSeconds -> policy.seconds.coerceAtLeast(0)
        }
        if (baseSeconds == 0) {
            return ResolvedRedialTiming(delaySeconds = 0, immediate = true)
        }
        val effectiveSeconds = if (progressiveDelay && nextAttemptNumber > 1) {
            val extra = (nextAttemptNumber - 1) * PROGRESSIVE_STEP_SEC
            (baseSeconds + extra).coerceAtMost(maxOf(baseSeconds, PROGRESSIVE_MAX_SEC))
        } else {
            baseSeconds
        }
        return ResolvedRedialTiming(delaySeconds = effectiveSeconds, immediate = false)
    }

    /** Max ring timeout in seconds per redial attempt, or `0` if disabled. */
    fun getRingTimeoutSeconds(context: Context): Int =
        prefs(context).getString(KEY_RING_TIMEOUT, DEFAULT_RING_TIMEOUT)?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    fun isSpeakerphoneEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SPEAKERPHONE, false)

    fun isVibrateOnAnswerEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VIBRATE_ON_ANSWER, true)

    fun isPreserveSimEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PRESERVE_SIM, true)

    fun isCancelOnIncomingEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CANCEL_ON_INCOMING, true)

    fun isContinueScreenOffEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CONTINUE_SCREEN_OFF, true)

    fun resetToDefaults(context: Context) {
        prefs(context).edit()
            .putString(KEY_MODE, MODE_AUTO)
            .putString(KEY_MAX_ATTEMPTS, DEFAULT_MAX_ATTEMPTS)
            .putString(KEY_DEFAULT_DELAY, DEFAULT_DELAY_VALUE)
            .putString(KEY_CUSTOM_DELAY, DEFAULT_CUSTOM_DELAY)
            .putBoolean(KEY_PROGRESSIVE_DELAY, false)
            .putString(KEY_POLICY_BUSY, defaultPolicyRawFor(RedialTrigger.BUSY))
            .putString(KEY_POLICY_REJECTED, defaultPolicyRawFor(RedialTrigger.REJECTED))
            .putString(KEY_POLICY_NO_ANSWER, defaultPolicyRawFor(RedialTrigger.NO_ANSWER))
            .putString(KEY_POLICY_NETWORK_ERROR, defaultPolicyRawFor(RedialTrigger.NETWORK_ERROR))
            .putString(KEY_POLICY_CALL_DROPPED, defaultPolicyRawFor(RedialTrigger.CALL_DROPPED))
            .putString(KEY_RING_TIMEOUT, DEFAULT_RING_TIMEOUT)
            .putBoolean(KEY_SPEAKERPHONE, false)
            .putBoolean(KEY_VIBRATE_ON_ANSWER, true)
            .putBoolean(KEY_PRESERVE_SIM, true)
            .putBoolean(KEY_CANCEL_ON_INCOMING, true)
            .putBoolean(KEY_CONTINUE_SCREEN_OFF, true)
            .apply()
    }

    /** Compact localized summary shown in Settings > Other settings. */
    @JvmStatic
    fun buildOverviewSummary(context: Context): String {
        if (!isEnabled(context)) {
            return context.getString(R.string.auto_redial_summary_off)
        }
        val max = getMaxAttempts(context)
        val attemptsPart = if (max == 0) {
            context.getString(R.string.auto_redial_attempts_unlimited_short)
        } else {
            context.getString(R.string.auto_redial_attempts_short, max)
        }
        val activeTriggers = RedialTrigger.values().count {
            getPolicy(context, it) !is RedialConditionPolicy.Disabled
        }
        return if (activeTriggers == 0) {
            context.getString(R.string.auto_redial_summary_no_conditions)
        } else {
            context.getString(
                R.string.auto_redial_summary_on,
                attemptsPart,
                activeTriggers
            )
        }
    }
}
