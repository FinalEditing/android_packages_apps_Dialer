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

import android.media.ToneGenerator
import android.telecom.DisconnectCause
import java.util.Locale

/** Disconnect conditions that can trigger an automatic redial attempt. */
enum class RedialTrigger(val policyKey: String) {
    BUSY("auto_redial_policy_busy"),
    REJECTED("auto_redial_policy_rejected"),
    NO_ANSWER("auto_redial_policy_no_answer"),
    NETWORK_ERROR("auto_redial_policy_network_error"),
    CALL_DROPPED("auto_redial_policy_call_dropped")
}

/** Pure, deterministic classifier mapping call disconnect telemetry to a [RedialTrigger]. */
object RedialTriggerClassifier {

    /**
     * Returns true when [number] is blank, has no dialable digits, or looks like an MMI/USSD or
     * secret code that must never be redialed automatically.
     */
    fun isExcludedNumber(number: String?): Boolean {
        val trimmed = number?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        if (trimmed.startsWith("*#*#") || trimmed.endsWith("#*#*")) return true
        if ((trimmed.startsWith("*") || trimmed.startsWith("#")) && trimmed.endsWith("#")) {
            return true
        }
        val hasDigits = trimmed.any { it.isDigit() }
        if (!hasDigits) return true
        if (trimmed.length <= 4 && (trimmed.contains('*') || trimmed.contains('#'))) {
            return true
        }
        return false
    }

    /**
     * Classifies a disconnected call into a [RedialTrigger], or returns `null` when the call
     * must not trigger automatic redial (e.g., normal call completion, user hang-up, emergency,
     * incoming call, voicemail, conference, or restricted call).
     */
    fun classify(
        isOutgoing: Boolean,
        isIncoming: Boolean,
        isEmergency: Boolean,
        isVoicemail: Boolean,
        isConference: Boolean,
        userInitiatedDisconnect: Boolean,
        autoRingTimedOut: Boolean,
        wasEverActive: Boolean,
        disconnectCode: Int,
        disconnectTone: Int,
        disconnectReason: String?,
        number: String?
    ): RedialTrigger? {
        if (!isOutgoing || isIncoming) return null
        if (isEmergency || isVoicemail || isConference) return null
        if (isExcludedNumber(number)) return null

        // Never redial if the user explicitly ended the call (unless our own ring timeout did).
        if (userInitiatedDisconnect && !autoRingTimedOut) return null

        // Hard Telecom exclusions.
        when (disconnectCode) {
            DisconnectCause.RESTRICTED,
            DisconnectCause.ANSWERED_ELSEWHERE,
            DisconnectCause.CALL_PULLED -> return null
            DisconnectCause.LOCAL -> if (!autoRingTimedOut) return null
        }

        // If our own max-ring-timeout guard disconnected an unanswered attempt, treat as NO_ANSWER.
        if (autoRingTimedOut && !wasEverActive) {
            return RedialTrigger.NO_ANSWER
        }

        // If the call actually connected (conversation happened), ONLY unexpected radio/network
        // errors qualify as CALL_DROPPED. Normal remote hang-ups must NEVER redial.
        if (wasEverActive) {
            return if (disconnectCode == DisconnectCause.ERROR) {
                RedialTrigger.CALL_DROPPED
            } else {
                null
            }
        }

        // Unanswered outgoing call (!wasEverActive): classify precise failure reason.
        val upperReason = disconnectReason?.uppercase(Locale.US).orEmpty()

        if (disconnectCode == DisconnectCause.BUSY ||
            disconnectTone == ToneGenerator.TONE_SUP_BUSY ||
            (disconnectCode != DisconnectCause.REJECTED && upperReason.contains("BUSY"))
        ) {
            return RedialTrigger.BUSY
        }

        if (disconnectCode == DisconnectCause.REJECTED ||
            upperReason.contains("REJECT") ||
            upperReason.contains("DECLIN")
        ) {
            return RedialTrigger.REJECTED
        }

        if (disconnectCode == DisconnectCause.ERROR ||
            disconnectCode == DisconnectCause.CONNECTION_MANAGER_NOT_SUPPORTED ||
            disconnectCode == DisconnectCause.UNKNOWN ||
            disconnectTone == ToneGenerator.TONE_SUP_CONGESTION ||
            disconnectTone == ToneGenerator.TONE_SUP_ERROR ||
            disconnectTone == ToneGenerator.TONE_SUP_RADIO_NOTAVAIL
        ) {
            return RedialTrigger.NETWORK_ERROR
        }

        return when (disconnectCode) {
            DisconnectCause.MISSED,
            DisconnectCause.REMOTE,
            DisconnectCause.CANCELED,
            DisconnectCause.OTHER -> RedialTrigger.NO_ANSWER
            else -> null
        }
    }
}
