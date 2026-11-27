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

import android.telecom.PhoneAccountHandle
import android.telecom.VideoProfile

/** Lifecycle state of an active Auto Redial session. */
enum class RedialState {
    COUNTDOWN,
    WAITING_CONFIRM,
    DIALING,
    RINGING,
    CONNECTED,
    CANCELED,
    EXHAUSTED
}

/** Immutable snapshot of an Auto Redial session observed by UI and foreground service. */
data class RedialSession(
    val sessionId: Long,
    val number: String,
    val displayName: String,
    val accountHandle: PhoneAccountHandle?,
    val videoState: Int = VideoProfile.STATE_AUDIO_ONLY,
    val trigger: RedialTrigger,
    val attemptNumber: Int,
    val maxAttempts: Int,
    val totalDelaySeconds: Int,
    val remainingSeconds: Int,
    val immediate: Boolean,
    val state: RedialState
) {
    val label: String
        get() = displayName.ifBlank { number }

    val isWaitingToDial: Boolean
        get() = state == RedialState.COUNTDOWN || state == RedialState.WAITING_CONFIRM

    val isActiveInCall: Boolean
        get() = state == RedialState.DIALING || state == RedialState.RINGING

    val isUnlimited: Boolean
        get() = maxAttempts == 0
}
