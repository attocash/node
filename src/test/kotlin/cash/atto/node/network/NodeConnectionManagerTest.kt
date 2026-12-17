package cash.atto.node.network

import cash.atto.commons.AttoAlgorithm
import cash.atto.commons.AttoNetwork
import cash.atto.commons.AttoPublicKey
import cash.atto.node.EventPublisher
import cash.atto.protocol.AttoKeepAlive
import cash.atto.protocol.AttoNode
import cash.atto.protocol.AttoTransactionPush
import cash.atto.protocol.NodeFeature
import cash.atto.protocol.localTransaction
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.net.InetSocketAddress
import java.net.URI

@OptIn(ExperimentalCoroutinesApi::class)
class NodeConnectionManagerTest {
    @ParameterizedTest
    @CsvSource(
        "0,0,0",
        "0,1,1",
        "0,2,2",
        "0,3,2",
        "0,7,2",
        "0,8,3",
        "0,60,5",
        "3,0,0",
        "8,1,1",
        "5,3,3",
        "20,3,3",
        "3,7,3",
        "10,50,5",
    )
    fun `peer relay targets all eligible voters and a separate sample of non-voters`(
        voterCount: Int,
        otherCount: Int,
        expectedSample: Int,
    ) = runTest {
        // Given
        val manager = manager()
        val voterSender = node(1).copy(features = setOf(NodeFeature.VOTING))
        val otherSender = node(2)
        val senders = setOf(voterSender.publicUri, otherSender.publicUri)
        val voters =
            (1..voterCount).map {
                val features = if (it == 1) setOf(NodeFeature.VOTING, NodeFeature.HISTORICAL) else setOf(NodeFeature.VOTING)
                node((it + 2).toByte()).copy(features = features)
            }
        val others = (1..otherCount).map { node((it + voterCount + 2).toByte()) }
        val sessions = (listOf(voterSender, otherSender) + voters + others).associateWith { ChannelSession() }
        try {
            sessions.forEach { (peer, session) ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    manager.manage(peer, InetSocketAddress("127.0.0.1", peer.publicUri.port), session)
                }
            }
            val push = AttoTransactionPush(localTransaction())

            // When
            manager.send(BroadcastNetworkMessage(BroadcastStrategy.VOTERS_AND_SAMPLE, senders, push))

            // Then
            assertEquals(0, sessions.getValue(voterSender).sent)
            assertEquals(0, sessions.getValue(otherSender).sent)
            voters.forEach { assertEquals(1, sessions.getValue(it).sent) }
            assertEquals(expectedSample, others.count { sessions.getValue(it).sent == 1 })
            assertTrue(sessions.values.all { it.sent <= 1 })
        } finally {
            sessions.values.forEach { it.cancel() }
            manager.stop()
        }
    }

    @Test
    fun `everyone and voter broadcasts retain all matching peers except excluded URIs`() {
        // Given
        val peers = (1..10).map { node(it.toByte()) }
        val voter = node(11).copy(features = setOf(NodeFeature.VOTING))
        val excluded = node(12).copy(features = setOf(NodeFeature.VOTING))
        val nodes = peers + voter + excluded
        val message = BroadcastNetworkMessage(BroadcastStrategy.EVERYONE, setOf(excluded.publicUri), AttoKeepAlive())

        // When
        val everyone = message.recipients(nodes.asSequence())
        val voters = message.copy(strategy = BroadcastStrategy.VOTERS).recipients(nodes.asSequence())

        // Then
        assertEquals((peers + voter).map { it.publicUri }, everyone)
        assertEquals(listOf(voter.publicUri), voters)
    }

    @Test
    fun `connection metadata immediately follows registration replacement and completion`() =
        runTest {
            // Given
            val manager = manager()
            val original = node(1)
            val replacement = original.copy(publicKey = publicKey(2))
            val firstSocket = InetSocketAddress("127.0.0.1", 10_001)
            val nextSocket = InetSocketAddress("127.0.0.1", 10_002)
            val firstSession = ChannelSession()
            val nextSession = ChannelSession()
            try {
                // When
                val first = launch(start = CoroutineStart.UNDISPATCHED) { manager.manage(original, firstSocket, firstSession) }
                val initialSnapshot = manager.snapshot()

                // Then
                assertEquals(listOf(ConnectedPeer(original, firstSocket)), initialSnapshot)
                assertTrue(manager.isConnected(original.publicUri))

                // When
                val next = launch(start = CoroutineStart.UNDISPATCHED) { manager.manage(replacement, nextSocket, nextSession) }
                firstSession.messages.close()
                first.join()

                // Then
                assertEquals(listOf(ConnectedPeer(replacement, nextSocket)), manager.snapshot())
                assertEquals(listOf(ConnectedPeer(original, firstSocket)), initialSnapshot)

                // When
                nextSession.messages.close()
                next.join()

                // Then
                assertTrue(manager.snapshot().isEmpty())
                assertFalse(manager.isConnected(original.publicUri))
            } finally {
                firstSession.cancel()
                nextSession.cancel()
                manager.stop()
            }
        }

    @Test
    fun `buffered keepalive from replaced session cannot restore old connection`() =
        runTest {
            // Given
            val manager = manager()
            val original = node(1)
            val replacement = original.copy(publicKey = publicKey(2))
            val firstSocket = InetSocketAddress("127.0.0.1", 10_001)
            val nextSocket = InetSocketAddress("127.0.0.1", 10_002)
            val firstSession = ChannelSession()
            val nextSession = ChannelSession()
            try {
                val first = launch(start = CoroutineStart.UNDISPATCHED) { manager.manage(original, firstSocket, firstSession) }
                firstSession.messages.send(NetworkSerializer.serialize(AttoKeepAlive()))

                // When: replace before the scheduled old frame collector resumes.
                val next = launch(start = CoroutineStart.UNDISPATCHED) { manager.manage(replacement, nextSocket, nextSession) }
                runCurrent()

                // Then
                assertEquals(listOf(ConnectedPeer(replacement, nextSocket)), manager.snapshot())

                // When
                firstSession.messages.close()
                nextSession.messages.close()
                first.join()
                next.join()
            } finally {
                firstSession.cancel()
                nextSession.cancel()
                manager.stop()
            }
        }

    @Test
    fun `cancelling managed work removes peer and initiates transport close`() =
        runTest {
            // Given
            val manager = manager()
            val peer = node(1)
            val session = ChannelSession()
            try {
                val managed =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        manager.manage(peer, InetSocketAddress("127.0.0.1", 10_001), session)
                    }

                // When
                managed.cancelAndJoin()

                // Then
                assertFalse(manager.isConnected(peer.publicUri))
                assertTrue(manager.snapshot().isEmpty())
                assertTrue(session.closeInitiated)
            } finally {
                session.cancel()
                manager.stop()
            }
        }

    private fun manager(): NodeConnectionManager =
        NodeConnectionManager(
            thisNode = node(100),
            messagePublisher = mockk(relaxed = true),
            eventPublisher = mockk<EventPublisher>(relaxed = true),
        )

    // Sending Close starts graceful shutdown; frames already received can still be consumed until the peer closes.
    private class ChannelSession : PeerSession {
        val messages = Channel<ByteArray>(Channel.UNLIMITED)
        override val incoming = messages.consumeAsFlow()
        var closeInitiated = false
            private set

        var sent = 0
            private set

        override suspend fun send(message: ByteArray) {
            sent++
        }

        override suspend fun close() {
            closeInitiated = true
        }

        override fun cancel() {
            messages.cancel()
        }
    }

    private fun node(marker: Byte): AttoNode =
        AttoNode(
            network = AttoNetwork.LOCAL,
            protocolVersion = AttoNode.CURRENT_PROTOCOL_VERSION,
            algorithm = AttoAlgorithm.V1,
            publicKey = publicKey(marker),
            publicUri = URI("ws://127.0.0.1:${8_000 + marker}"),
            features = setOf(NodeFeature.HISTORICAL),
        )

    private fun publicKey(marker: Byte): AttoPublicKey = AttoPublicKey(ByteArray(32) { marker })
}
