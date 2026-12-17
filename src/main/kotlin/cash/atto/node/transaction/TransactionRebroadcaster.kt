package cash.atto.node.transaction

import cash.atto.commons.AttoHash
import cash.atto.node.CacheSupport
import cash.atto.node.network.BroadcastNetworkMessage
import cash.atto.node.network.BroadcastStrategy
import cash.atto.node.network.InboundNetworkMessage
import cash.atto.node.network.MessageSource
import cash.atto.node.network.NetworkMessagePublisher
import cash.atto.protocol.AttoTransactionPush
import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Scheduler
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

@Service
class TransactionRebroadcaster(
    private val messagePublisher: NetworkMessagePublisher,
) : CacheSupport {
    private val peerQueue = ConcurrentLinkedQueue<Transaction>()
    private val senders =
        Caffeine
            .newBuilder()
            .scheduler(Scheduler.systemScheduler())
            .expireAfterWrite(1, TimeUnit.MINUTES)
            .build<AttoHash, MutableSet<URI>>()
            .asMap()

    @EventListener
    fun process(message: InboundNetworkMessage<AttoTransactionPush>) {
        if (message.source != MessageSource.WEBSOCKET) return

        senders.compute(message.payload.transaction.hash) { _, peers ->
            (peers ?: HashSet()).apply { add(message.publicUri) }
        }
    }

    @EventListener
    fun process(event: TransactionValidated) {
        val transaction = event.transaction
        // Validation can finish before the independent inbound listener records any senders.
        if (transaction.receivedFrom != null) {
            peerQueue.add(transaction)
            return
        }

        senders.remove(transaction.hash)
        messagePublisher.publish(
            BroadcastNetworkMessage(BroadcastStrategy.EVERYONE, payload = AttoTransactionPush(transaction.toAttoTransaction())),
        )
    }

    @EventListener
    fun process(event: TransactionRejected) {
        // A recoverable rejection can arrive after a retry of the same hash has already validated.
        if (!event.recoverable) senders.remove(event.transaction.hash)
    }

    @EventListener
    fun process(event: TransactionDropped) {
        senders.remove(event.transaction.hash)
    }

    @Scheduled(fixedRate = 100)
    fun dequeue() {
        while (true) {
            val transaction = peerQueue.poll() ?: return
            val exceptions = senders.remove(transaction.hash) ?: HashSet()
            transaction.receivedFrom?.let(exceptions::add)
            messagePublisher.publish(
                BroadcastNetworkMessage(
                    BroadcastStrategy.VOTERS_AND_SAMPLE,
                    exceptions,
                    AttoTransactionPush(transaction.toAttoTransaction()),
                ),
            )
        }
    }

    override fun clear() {
        senders.clear()
        peerQueue.clear()
    }
}
