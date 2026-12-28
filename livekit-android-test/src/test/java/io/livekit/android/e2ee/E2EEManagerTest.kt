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

package io.livekit.android.e2ee

import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.TrackPublication
import io.livekit.android.test.mock.e2ee.NoopKeyProvider
import io.livekit.android.test.mock.e2ee.ReversingDataPacketCryptorManager
import livekit.org.webrtc.FrameCryptor
import livekit.org.webrtc.FrameCryptor.FrameCryptionState
import livekit.org.webrtc.FrameCryptorFactory
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

/**
 * WebRTC reports the encryption state from its own thread, where a thrown exception aborts the
 * process, and can do so after the track was unpublished and [TrackPublication.track] cleared.
 */
@RunWith(RobolectricTestRunner::class)
class E2EEManagerTest {

    private val room = mock<Room>()
    private val cryptor = mock<FrameCryptor>()
    private val events = mutableListOf<RoomEvent>()

    private fun manager(): E2EEManager {
        val cryptorManagerFactory = object : DataPacketCryptorManager.Factory {
            override fun create(keyProvider: KeyProvider): DataPacketCryptorManager = ReversingDataPacketCryptorManager()
        }
        return E2EEManager(NoopKeyProvider(), mock<PeerConnectionFactory>(), cryptorManagerFactory).apply {
            setup(this@E2EEManagerTest.room) { events += it }
        }
    }

    private fun publicationOf(track: Track): TrackPublication {
        whenever(track.kind).thenReturn(Track.Kind.AUDIO)
        val publication = mock<TrackPublication>()
        whenever(publication.sid).thenReturn("TR_audio")
        whenever(publication.track).thenReturn(track)
        return publication
    }

    /** Reports a state while the track is published and another once it was cleared; only the first is an event. */
    private fun assertOnlyPublishedTrackReportsState(track: Track, publication: TrackPublication) {
        val observer = argumentCaptor<FrameCryptor.Observer>()
        verify(cryptor).setObserver(observer.capture())

        observer.firstValue.onFrameCryptionStateChanged("identity", FrameCryptionState.OK)
        whenever(publication.track).thenReturn(null)
        observer.firstValue.onFrameCryptionStateChanged("identity", FrameCryptionState.MISSINGKEY)

        val event = events.single() as RoomEvent.TrackE2EEStateEvent
        assertSame(track, event.track)
        assertEquals(E2EEState.OK, event.state)
    }

    /** Runs [block] with a subscribed camera track whose frames [cryptor] decrypts. */
    private fun withRemoteTrack(block: (track: RemoteAudioTrack, publication: TrackPublication, participant: RemoteParticipant) -> Unit) {
        mockStatic(FrameCryptorFactory::class.java).use { factory ->
            factory.`when`<FrameCryptor> {
                FrameCryptorFactory.createFrameCryptorForRtpReceiver(any(), any(), any(), any(), anyOrNull())
            }.thenReturn(cryptor)
            val receiver = mock<RtpReceiver>()
            val track = mock<RemoteAudioTrack>()
            whenever(track.receiver).thenReturn(receiver)
            val participant = mock<RemoteParticipant>()
            whenever(participant.identity).thenReturn(Participant.Identity("camera"))
            block(track, publicationOf(track), participant)
        }
    }

    @Test
    fun receiverStateAfterTrackCleared() = withRemoteTrack { track, publication, participant ->
        manager().addSubscribedTrack(track, publication, participant, room)

        assertOnlyPublishedTrackReportsState(track, publication)
    }

    // A cryptor's own thread posts to a thread of the PeerConnectionFactory for as long as it lives.
    @Test
    fun disposeDisposesTheCryptorsOnce() = withRemoteTrack { track, publication, participant ->
        val manager = manager()
        manager.addSubscribedTrack(track, publication, participant, room)

        manager.dispose()
        verify(cryptor).dispose()

        manager.dispose()
        manager.removeSubscribedTrack(track, publication, participant, room)

        verify(cryptor, times(1)).dispose()
    }

    @Test
    fun cryptorOfATrackAddedAfterDisposeIsDisposed() = withRemoteTrack { track, publication, participant ->
        val manager = manager()
        manager.dispose()

        manager.addSubscribedTrack(track, publication, participant, room)

        verify(cryptor, times(1)).dispose()
    }

    @Test
    fun senderStateAfterTrackCleared() {
        mockStatic(FrameCryptorFactory::class.java).use { factory ->
            factory.`when`<FrameCryptor> {
                FrameCryptorFactory.createFrameCryptorForRtpSender(any(), any(), any(), any(), anyOrNull())
            }.thenReturn(cryptor)
            val sender = mock<RtpSender>()
            val track = mock<LocalAudioTrack>()
            whenever(track.sender).thenReturn(sender)
            val publication = publicationOf(track)
            val participant = mock<LocalParticipant>()
            whenever(participant.identity).thenReturn(Participant.Identity("monitor"))

            manager().addPublishedTrack(track, publication, participant, room)

            assertOnlyPublishedTrackReportsState(track, publication)
        }
    }
}
