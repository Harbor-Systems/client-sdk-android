/*
 * Copyright 2026 LiveKit, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.livekit.android.dagger

import io.livekit.android.memory.CloseableManager
import io.livekit.android.webrtc.peerconnection.RTCThreadToken
import io.livekit.android.webrtc.peerconnection.executeBlockingOnRTCThread
import livekit.org.webrtc.PeerConnectionFactory
import org.junit.Test
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Harbor fork: rooms in one process must not share an audio processing module.
 *
 * LiveKit's AudioProcessingFactory hands every factory the same process-wide APM, and from
 * WebRTC m144 on the APM resamples playout 48→32→48 kHz and writes it back, so two rooms'
 * playout threads interleave on one resampler state and the audio crackles. Without an
 * audio processing factory each PeerConnectionFactory builds its own built-in APM.
 */
class RTCModuleAudioProcessingTest {

    private val initToken = object : RTCThreadToken {
        override val isDisposed: Boolean
            get() = false
    }

    @Test
    fun `each PeerConnectionFactory is built without the shared audio processing factory`() {
        val builder = mock<PeerConnectionFactory.Builder>(defaultAnswer = RETURNS_SELF)
        whenever(builder.createPeerConnectionFactory()).thenReturn(mock<PeerConnectionFactory>())

        // Static mocks are per thread, and the provider builds the factory on the RTC thread,
        // so the whole call runs there (the provider then runs its block inline).
        executeBlockingOnRTCThread(initToken) {
            mockStatic(PeerConnectionFactory::class.java).use { factory ->
                factory.`when`<PeerConnectionFactory.Builder> { PeerConnectionFactory.builder() }.thenReturn(builder)
                RTCModule.peerConnectionFactoryManager(
                    webrtcInitialization = LibWebrtcInitialization,
                    audioDeviceModule = mock(),
                    videoEncoderFactory = mock(),
                    videoDecoderFactory = mock(),
                    peerConnectionFactoryOptions = null,
                    memoryManager = CloseableManager(),
                )
            }
        }

        verify(builder).createPeerConnectionFactory()
        verify(builder, never()).setAudioProcessingFactory(any())
    }
}
