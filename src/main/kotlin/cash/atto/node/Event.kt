package cash.atto.node

import cash.atto.node.transaction.LedgerTransaction
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component
import java.time.Instant

interface Event {
    val timestamp: Instant
}

@Component
class EventPublisher(
    private val publisher: ApplicationEventPublisher,
) {
    private val logger = KotlinLogging.logger {}

    fun publish(event: Event) {
        logger.trace { "$event" }
        publisher.publishEvent(event)
    }

    suspend fun publishAfterCommit(event: Event) {
        val batch = getCurrentTransaction()?.getResource(LedgerTransaction.Batch::class.java) as? LedgerTransaction.Batch
        if (batch == null) {
            executeAfterCommit { publish(event) }
        } else {
            batch.callbacks.addLast { publish(event) }
        }
    }
}
