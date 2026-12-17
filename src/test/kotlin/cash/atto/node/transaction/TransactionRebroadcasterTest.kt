package cash.atto.node.transaction

import cash.atto.commons.AttoAmount
import cash.atto.commons.AttoReceiveBlock
import cash.atto.commons.toJavaInstant
import cash.atto.node.account.Account
import cash.atto.node.network.BroadcastNetworkMessage
import cash.atto.node.network.BroadcastStrategy
import cash.atto.node.network.InboundNetworkMessage
import cash.atto.node.network.MessageSource
import cash.atto.node.network.NetworkMessagePublisher
import cash.atto.protocol.AttoTransactionPush
import cash.atto.protocol.localTransaction
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI

internal class TransactionRebroadcasterTest {
    private val published = mutableListOf<BroadcastNetworkMessage<*>>()
    private val publisher = mockk<NetworkMessagePublisher>()
    private val rebroadcaster = TransactionRebroadcaster(publisher)
    private val transaction = localTransaction()
    private val peer = URI("ws://peer:8080")
    private val other = URI("ws://other:8080")

    init {
        every { publisher.publish(capture(published)) } returns Unit
    }

    @Test
    fun `HTTP admission broadcasts to everyone immediately and only once even if a peer also sent the transaction`() {
        // Given
        rebroadcaster.process(inbound(peer))

        // When
        rebroadcaster.process(validated(receivedFrom = null))

        // Then
        val message = published.single()
        assertEquals(BroadcastStrategy.EVERYONE, message.strategy)
        assertTrue(message.exceptions.isEmpty())
        assertEquals(AttoTransactionPush(transaction), message.payload)
        rebroadcaster.dequeue()
        assertEquals(1, published.size)
    }

    @Test
    fun `peer admission excludes the original sender even when validation runs before sender tracking`() {
        // Given
        val event = validated(receivedFrom = peer)

        // When
        rebroadcaster.process(event)
        assertTrue(published.isEmpty())
        rebroadcaster.dequeue()

        // Then
        val message = published.single()
        assertEquals(BroadcastStrategy.VOTERS_AND_SAMPLE, message.strategy)
        assertEquals(setOf(peer), message.exceptions)
        assertEquals(AttoTransactionPush(transaction), message.payload)
    }

    @Test
    fun `peer relay excludes all senders observed through dequeue and ignores duplicate REST submissions`() {
        // Given
        rebroadcaster.process(inbound(peer))
        rebroadcaster.process(inbound(URI("ws://local:8080")).copy(source = MessageSource.REST))
        rebroadcaster.process(validated(receivedFrom = peer))

        // When
        rebroadcaster.process(inbound(other))
        rebroadcaster.process(inbound(other))
        rebroadcaster.dequeue()
        rebroadcaster.dequeue()

        // Then
        val message = published.single()
        assertEquals(BroadcastStrategy.VOTERS_AND_SAMPLE, message.strategy)
        assertEquals(setOf(peer, other), message.exceptions)
    }

    @Test
    fun `delayed recoverable rejection preserves the senders of a validated retry`() {
        // Given
        val firstAttempt = transaction.toTransaction(peer)
        val retry = validated(receivedFrom = peer)
        val rejection =
            TransactionRejected(
                TransactionRejectionReason.RECEIVABLE_NOT_FOUND,
                "The receivable was missing on the first attempt",
                retry.account,
                firstAttempt,
            )
        val third = URI("ws://third:8080")
        rebroadcaster.process(inbound(peer))
        rebroadcaster.process(inbound(other))
        rebroadcaster.process(inbound(third))

        // When
        rebroadcaster.process(retry)
        rebroadcaster.process(rejection)
        rebroadcaster.dequeue()

        // Then
        assertEquals(setOf(peer, other, third), published.single().exceptions)
    }

    private fun inbound(uri: URI) =
        InboundNetworkMessage(
            MessageSource.WEBSOCKET,
            uri,
            InetSocketAddress("127.0.0.1", 8080),
            AttoTransactionPush(transaction),
        )

    private fun validated(receivedFrom: URI?): TransactionValidated {
        val block = transaction.block as AttoReceiveBlock
        val account =
            Account(
                publicKey = block.publicKey,
                network = block.network,
                version = block.version,
                algorithm = block.algorithm,
                height = 1,
                balance = block.balance - AttoAmount(1UL),
                lastTransactionTimestamp = block.timestamp.toJavaInstant().minusSeconds(1),
                lastTransactionHash = block.previous,
                representativeAlgorithm = block.algorithm,
                representativePublicKey = block.publicKey,
            )
        return TransactionValidated(account, transaction.toTransaction(receivedFrom))
    }
}
