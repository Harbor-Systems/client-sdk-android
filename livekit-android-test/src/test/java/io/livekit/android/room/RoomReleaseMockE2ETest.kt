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

package io.livekit.android.room

import io.livekit.android.audio.AudioHandler
import io.livekit.android.audio.AudioRecordPrewarmer
import io.livekit.android.e2ee.E2EEManager
import io.livekit.android.memory.CloseableManager
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.test.MockE2ETest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import livekit.org.webrtc.PeerConnection.IceConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

/**
 * The peer connections use the threads the PeerConnectionFactory owns, so [Room.release] must close
 * them before it closes the resources the factory is one of.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class RoomReleaseMockE2ETest : MockE2ETest() {

    private fun field(name: String) = Room::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun replaceField(name: String, value: Any) = field(name).set(room, value)

    private fun resources() = field("closeableManager").get(room) as CloseableManager

    /** The mock server answers a leave request at once, which would close the engine first. */
    private fun ignoreLeaveRequests() = wsFactory.registerSignalRequestHandler { it.hasLeave() }

    /**
     * The room reports DISCONNECTED, and stops its audio handler, before it closes the engine:
     * releases it from inside that gap, as another thread would.
     */
    private fun releaseInsideDisconnect() {
        ignoreLeaveRequests()
        replaceField(
            "audioHandler",
            object : AudioHandler {
                override fun start() = Unit
                override fun stop() = room.release()
            },
        )
        room.disconnect()
    }

    /** The states of the publisher and the subscriber when the room's resources are released. */
    private fun recordStatesAtResourceRelease(): List<IceConnectionState> {
        val states = mutableListOf<IceConnectionState>()
        val connections = listOf(getPublisherPeerConnection(), getSubscriberPeerConnection())
        resources().registerClosable { states += connections.map { it.iceConnectionState() } }
        return states
    }

    @Test
    fun releaseDuringAnotherDisconnectClosesPeerConnectionsFirst() = runTest {
        connect()
        val statesAtRelease = recordStatesAtResourceRelease()

        releaseInsideDisconnect()

        assertEquals(listOf(IceConnectionState.CLOSED, IceConnectionState.CLOSED), statesAtRelease)
    }

    @Test
    fun releaseWhileConnectedClosesPeerConnectionsFirst() = runTest {
        connect()
        val statesAtRelease = recordStatesAtResourceRelease()

        room.release()

        assertEquals(listOf(IceConnectionState.CLOSED, IceConnectionState.CLOSED), statesAtRelease)
    }

    @Test
    fun noPeerConnectionsAreCreatedAfterRelease() = runTest {
        room.release()

        // A join that was already under way when the room was released.
        connectSignal()

        assertThrows(NullPointerException::class.java) { getPublisherPeerConnection() }
        assertThrows(NullPointerException::class.java) { getSubscriberPeerConnection() }
    }

    @Test
    fun releaseDuringAnotherDisconnectDisposesFrameEncryptionFirst() = runTest {
        connect()
        val calls = mutableListOf<String>()
        val e2eeManager = mock<E2EEManager>()
        whenever(e2eeManager.dispose()).thenAnswer {
            calls.add("encryption")
            Unit
        }
        component.rtcEngine().e2EEManager = e2eeManager
        resources().registerClosable { calls += "resources" }

        releaseInsideDisconnect()

        assertEquals(listOf("encryption", "resources"), calls)
    }

    // WebRTC may be starting the recorder of a connection that is still open.
    @Test
    fun microphoneStopsAfterPeerConnectionsClose() = runTest {
        connect()
        val connections = listOf(getPublisherPeerConnection(), getSubscriberPeerConnection())
        val statesAtStop = mutableListOf<IceConnectionState>()
        onMicrophoneStop { statesAtStop += connections.map { it.iceConnectionState() } }
        ignoreLeaveRequests()

        room.disconnect()

        assertEquals(listOf(IceConnectionState.CLOSED, IceConnectionState.CLOSED), statesAtStop)
    }

    @Test
    fun microphoneStopsWhenClosingTheRoomFails() = runTest {
        connect()
        val e2eeManager = mock<E2EEManager>()
        whenever(e2eeManager.dispose()).thenThrow(IllegalStateException("cannot dispose"))
        replaceField("e2eeManager", e2eeManager)
        var stops = 0
        onMicrophoneStop { stops++ }
        ignoreLeaveRequests()

        assertThrows(IllegalStateException::class.java) { room.disconnect() }

        assertEquals(1, stops)
    }

    private fun onMicrophoneStop(action: () -> Unit) = replaceField(
        "audioRecordPrewarmer",
        object : AudioRecordPrewarmer {
            override fun prewarm(options: LocalAudioTrackOptions) = Unit
            override fun stop() = action()
        },
    )
}
