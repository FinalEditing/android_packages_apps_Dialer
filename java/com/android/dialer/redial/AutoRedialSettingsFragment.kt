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

import android.os.Bundle
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.android.dialer.R
import com.android.dialer.expressive.ExpressivePreferenceFragment

/**
 * Material 3 Expressive settings screen for Auto Redial, hosted under Settings > Other settings.
 */
class AutoRedialSettingsFragment : ExpressivePreferenceFragment(),
    Preference.OnPreferenceChangeListener,
    Preference.OnPreferenceClickListener {

    private var enabledPref: SwitchPreferenceCompat? = null
    private var modePref: ListPreference? = null
    private var maxAttemptsPref: ListPreference? = null
    private var defaultDelayPref: ListPreference? = null
    private var customDelayPref: EditTextPreference? = null
    private var progressiveDelayPref: SwitchPreferenceCompat? = null

    private var busyPolicyPref: ListPreference? = null
    private var rejectedPolicyPref: ListPreference? = null
    private var noAnswerPolicyPref: ListPreference? = null
    private var networkErrorPolicyPref: ListPreference? = null
    private var callDroppedPolicyPref: ListPreference? = null

    private var ringTimeoutPref: ListPreference? = null
    private var speakerphonePref: SwitchPreferenceCompat? = null
    private var vibratePref: SwitchPreferenceCompat? = null
    private var preserveSimPref: SwitchPreferenceCompat? = null
    private var cancelOnIncomingPref: SwitchPreferenceCompat? = null
    private var continueScreenOffPref: SwitchPreferenceCompat? = null
    private var resetPref: Preference? = null

    private val policyPrefs: List<Pair<RedialTrigger, ListPreference?>>
        get() = listOf(
            RedialTrigger.BUSY to busyPolicyPref,
            RedialTrigger.REJECTED to rejectedPolicyPref,
            RedialTrigger.NO_ANSWER to noAnswerPolicyPref,
            RedialTrigger.NETWORK_ERROR to networkErrorPolicyPref,
            RedialTrigger.CALL_DROPPED to callDroppedPolicyPref
        )

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.auto_redial_settings)

        enabledPref = findPreference(RedialPreferences.KEY_ENABLED)
        modePref = findPreference(RedialPreferences.KEY_MODE)
        maxAttemptsPref = findPreference(RedialPreferences.KEY_MAX_ATTEMPTS)
        defaultDelayPref = findPreference(RedialPreferences.KEY_DEFAULT_DELAY)
        customDelayPref = findPreference(RedialPreferences.KEY_CUSTOM_DELAY)
        progressiveDelayPref = findPreference(RedialPreferences.KEY_PROGRESSIVE_DELAY)

        busyPolicyPref = findPreference(RedialPreferences.KEY_POLICY_BUSY)
        rejectedPolicyPref = findPreference(RedialPreferences.KEY_POLICY_REJECTED)
        noAnswerPolicyPref = findPreference(RedialPreferences.KEY_POLICY_NO_ANSWER)
        networkErrorPolicyPref = findPreference(RedialPreferences.KEY_POLICY_NETWORK_ERROR)
        callDroppedPolicyPref = findPreference(RedialPreferences.KEY_POLICY_CALL_DROPPED)

        ringTimeoutPref = findPreference(RedialPreferences.KEY_RING_TIMEOUT)
        speakerphonePref = findPreference(RedialPreferences.KEY_SPEAKERPHONE)
        vibratePref = findPreference(RedialPreferences.KEY_VIBRATE_ON_ANSWER)
        preserveSimPref = findPreference(RedialPreferences.KEY_PRESERVE_SIM)
        cancelOnIncomingPref = findPreference(RedialPreferences.KEY_CANCEL_ON_INCOMING)
        continueScreenOffPref = findPreference(RedialPreferences.KEY_CONTINUE_SCREEN_OFF)
        resetPref = findPreference(RedialPreferences.KEY_RESET_DEFAULTS)

        enabledPref?.onPreferenceChangeListener = this
        modePref?.onPreferenceChangeListener = this
        maxAttemptsPref?.onPreferenceChangeListener = this
        defaultDelayPref?.onPreferenceChangeListener = this
        customDelayPref?.onPreferenceChangeListener = this
        ringTimeoutPref?.onPreferenceChangeListener = this
        policyPrefs.forEach { (_, pref) -> pref?.onPreferenceChangeListener = this }
        resetPref?.onPreferenceClickListener = this

        refreshAllSummaries()
    }

    override fun onResume() {
        super.onResume()
        refreshAllSummaries()
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
        val ctx = context ?: return false
        when (preference.key) {
            RedialPreferences.KEY_ENABLED -> {
                val enabled = newValue as? Boolean ?: false
                if (!enabled) {
                    AutoRedialManager.cancelSession()
                }
                return true
            }
            RedialPreferences.KEY_MODE -> {
                val value = newValue as? String ?: return false
                updateSimpleListSummary(modePref, value)
                return true
            }
            RedialPreferences.KEY_MAX_ATTEMPTS -> {
                val value = newValue as? String ?: return false
                updateSimpleListSummary(maxAttemptsPref, value)
                return true
            }
            RedialPreferences.KEY_DEFAULT_DELAY -> {
                val value = newValue as? String ?: return false
                updateDefaultDelayUi(value, RedialPreferences.getCustomDelaySeconds(ctx))
                refreshPolicySummaries(defaultDelayRawOverride = value)
                return true
            }
            RedialPreferences.KEY_CUSTOM_DELAY -> {
                val raw = (newValue as? String)?.trim().orEmpty()
                val parsed = raw.toIntOrNull()
                if (parsed == null ||
                    parsed < RedialPreferences.MIN_CUSTOM_DELAY_SEC ||
                    parsed > RedialPreferences.MAX_CUSTOM_DELAY_SEC
                ) {
                    Toast.makeText(ctx, R.string.auto_redial_custom_delay_invalid, Toast.LENGTH_SHORT).show()
                    return false
                }
                customDelayPref?.summary = getString(R.string.auto_redial_custom_delay_summary, parsed)
                refreshPolicySummaries(customDelayOverride = parsed)
                return true
            }
            RedialPreferences.KEY_RING_TIMEOUT -> {
                val value = newValue as? String ?: return false
                updateRingTimeoutSummary(value)
                return true
            }
            RedialPreferences.KEY_POLICY_BUSY,
            RedialPreferences.KEY_POLICY_REJECTED,
            RedialPreferences.KEY_POLICY_NO_ANSWER,
            RedialPreferences.KEY_POLICY_NETWORK_ERROR,
            RedialPreferences.KEY_POLICY_CALL_DROPPED -> {
                val value = newValue as? String ?: return false
                updatePolicySummary(preference as? ListPreference, value)
                return true
            }
        }
        return true
    }

    override fun onPreferenceClick(preference: Preference): Boolean {
        if (preference.key == RedialPreferences.KEY_RESET_DEFAULTS) {
            val ctx = context ?: return false
            RedialPreferences.resetToDefaults(ctx)
            syncValuesFromPrefs()
            refreshAllSummaries()
            Toast.makeText(ctx, R.string.auto_redial_reset_toast, Toast.LENGTH_SHORT).show()
            return true
        }
        return false
    }

    private fun syncValuesFromPrefs() {
        val ctx = context ?: return
        modePref?.value = RedialPreferences.getMode(ctx)
        maxAttemptsPref?.value = RedialPreferences.getMaxAttempts(ctx).toString()
        defaultDelayPref?.value = RedialPreferences.getDefaultDelayRaw(ctx)
        customDelayPref?.text = RedialPreferences.getCustomDelaySeconds(ctx).toString()
        progressiveDelayPref?.isChecked = RedialPreferences.isProgressiveDelayEnabled(ctx)

        policyPrefs.forEach { (trigger, pref) ->
            pref?.value = RedialPreferences.getPolicyRaw(ctx, trigger)
        }

        ringTimeoutPref?.value = RedialPreferences.getRingTimeoutSeconds(ctx).toString()
        speakerphonePref?.isChecked = RedialPreferences.isSpeakerphoneEnabled(ctx)
        vibratePref?.isChecked = RedialPreferences.isVibrateOnAnswerEnabled(ctx)
        preserveSimPref?.isChecked = RedialPreferences.isPreserveSimEnabled(ctx)
        cancelOnIncomingPref?.isChecked = RedialPreferences.isCancelOnIncomingEnabled(ctx)
        continueScreenOffPref?.isChecked = RedialPreferences.isContinueScreenOffEnabled(ctx)
    }

    private fun refreshAllSummaries() {
        val ctx = context ?: return
        updateSimpleListSummary(modePref, modePref?.value ?: RedialPreferences.getMode(ctx))
        updateSimpleListSummary(
            maxAttemptsPref,
            maxAttemptsPref?.value ?: RedialPreferences.getMaxAttempts(ctx).toString()
        )
        val defaultDelayRaw = defaultDelayPref?.value ?: RedialPreferences.getDefaultDelayRaw(ctx)
        val customDelaySec = RedialPreferences.getCustomDelaySeconds(ctx)
        updateDefaultDelayUi(defaultDelayRaw, customDelaySec)
        refreshPolicySummaries(defaultDelayRawOverride = defaultDelayRaw, customDelayOverride = customDelaySec)
        updateRingTimeoutSummary(ringTimeoutPref?.value ?: RedialPreferences.getRingTimeoutSeconds(ctx).toString())
    }

    private fun updateDefaultDelayUi(rawValue: String, customSec: Int) {
        val isCustom = rawValue == RedialPreferences.DELAY_CUSTOM
        customDelayPref?.isVisible = isCustom
        customDelayPref?.summary = getString(R.string.auto_redial_custom_delay_summary, customSec)
        if (isCustom) {
            defaultDelayPref?.summary = getString(
                R.string.auto_redial_custom_delay_summary,
                customSec
            )
        } else {
            updateSimpleListSummary(defaultDelayPref, rawValue)
        }
    }

    private fun refreshPolicySummaries(
        defaultDelayRawOverride: String? = null,
        customDelayOverride: Int? = null
    ) {
        val ctx = context ?: return
        val defaultRaw = defaultDelayRawOverride ?: RedialPreferences.getDefaultDelayRaw(ctx)
        val customSec = customDelayOverride ?: RedialPreferences.getCustomDelaySeconds(ctx)
        val resolvedDefaultLabel = formatDefaultDelayLabel(defaultRaw, customSec)
        policyPrefs.forEach { (trigger, pref) ->
            val currentVal = pref?.value ?: RedialPreferences.getPolicyRaw(ctx, trigger)
            updatePolicySummary(pref, currentVal, resolvedDefaultLabel)
        }
    }

    private fun updatePolicySummary(
        pref: ListPreference?,
        value: String,
        resolvedDefaultLabel: String? = null
    ) {
        if (pref == null) return
        if (value == RedialPreferences.POLICY_DEFAULT) {
            val ctx = context ?: return
            val label = resolvedDefaultLabel ?: formatDefaultDelayLabel(
                RedialPreferences.getDefaultDelayRaw(ctx),
                RedialPreferences.getCustomDelaySeconds(ctx)
            )
            pref.summary = getString(R.string.auto_redial_policy_default_resolved, label)
        } else {
            updateSimpleListSummary(pref, value)
        }
    }

    private fun formatDefaultDelayLabel(raw: String, customSec: Int): String {
        if (raw == RedialPreferences.DELAY_CUSTOM) {
            return getString(R.string.auto_redial_custom_delay_summary, customSec)
        }
        val pref = defaultDelayPref
        if (pref != null) {
            val idx = pref.findIndexOfValue(raw)
            if (idx >= 0) return pref.entries[idx].toString()
        }
        val sec = raw.toIntOrNull() ?: 5
        return if (sec == 0) {
            getString(R.string.auto_redial_delay_immediate)
        } else {
            getString(R.string.auto_redial_custom_delay_summary, sec)
        }
    }

    private fun updateRingTimeoutSummary(value: String) {
        val pref = ringTimeoutPref ?: return
        val idx = pref.findIndexOfValue(value)
        if (idx < 0) return
        val entry = pref.entries[idx].toString()
        pref.summary = if (value == "0") {
            entry
        } else {
            getString(R.string.auto_redial_ring_timeout_summary_active, entry)
        }
    }

    private fun updateSimpleListSummary(pref: ListPreference?, value: String) {
        if (pref == null) return
        val idx = pref.findIndexOfValue(value)
        if (idx >= 0) {
            pref.summary = pref.entries[idx]
        }
    }
}
