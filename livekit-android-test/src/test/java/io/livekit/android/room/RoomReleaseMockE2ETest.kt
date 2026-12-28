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
import io.livekit.android.memory.CloseableManager
import io.livekit.android.test.MockE2ETest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import livekit.org.webrtc.PeerConnection.IceConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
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

    /** The states of the publisher and the subscriber when the room's resources are released. */
    private fun recordStatesAtResourceRelease(): List<IceConnectionState> {
        val states = mutableListOf<IceConnectionState>()
        val connections = listOf(getPublisherPeerConnection(), getSubscriberPeerConnection())
        val closeableManager = field("closeableManager").get(room) as CloseableManager
        closeableManager.registerClosable { states += connections.map { it.iceConnectionState() } }
        return states
    }

    @Test
    fun releaseDuringAnotherDisconnectClosesPeerConnectionsFirst() = runTest {
        connect()
        val statesAtRelease = recordStatesAtResourceRelease()

        // The mock server answers a leave request at once, which would close the engine first.
        wsFactory.registerSignalRequestHandler { it.hasLeave() }
        // The room reports DISCONNECTED, and stops its audio handler, before it closes the engine:
        // release it from inside that gap, as another thread would.
        replaceField(
            "audioHandler",
            object : AudioHandler {
                override fun start() = Unit
                override fun stop() = room.release()
            },
        )
        room.disconnect()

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
}
