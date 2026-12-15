package cash.atto.node.transaction

import cash.atto.commons.AttoHash
import cash.atto.node.Event
import cash.atto.node.EventPublisher
import cash.atto.node.account.AccountCachedRepository
import cash.atto.node.account.AccountUpdated
import cash.atto.node.getCurrentTransaction
import cash.atto.node.receivable.ReceivableCrudRepository
import cash.atto.node.receivable.ReceivableSaved
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toSet
import org.springframework.stereotype.Component
import org.springframework.transaction.ReactiveTransaction
import org.springframework.transaction.reactive.TransactionSynchronization
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.reactive.executeAndAwait
import reactor.core.publisher.Mono
import java.util.concurrent.ConcurrentHashMap

@Component
class LedgerTransaction(
    private val repository: TransactionRepository,
    private val accounts: AccountCachedRepository,
    private val receivables: ReceivableCrudRepository,
    private val publisher: EventPublisher,
) {
    private val logger = KotlinLogging.logger {}
    private val pendingHashes = ConcurrentHashMap.newKeySet<AttoHash>()

    suspend fun insertAll(transactions: List<Transaction>) {
        val batch = getCurrentTransaction()?.getResource(Batch::class.java) as? Batch
        // Both runtime writers share this node's database. Reserve before the unique INSERT
        // so a competing bootstrap or election cannot supply our commit proof after rollback.
        if (batch != null) {
            for (transaction in transactions) {
                val hash = transaction.hash
                check(pendingHashes.add(hash)) { "Another ledger write is resolving $hash" }
                batch.hashes.add(hash)
            }
        }
        repository.insertAll(transactions)
    }

    suspend fun <T : Any> execute(
        operator: TransactionalOperator,
        block: suspend (ReactiveTransaction) -> T,
    ): T {
        val batch = Batch(publisher)
        var completed: T? = null
        try {
            return operator.executeAndAwait { transaction ->
                if (!transaction.isNewTransaction) return@executeAndAwait block(transaction)
                val manager = checkNotNull(getCurrentTransaction())
                manager.bindResource(Batch::class.java, batch)
                try {
                    val result = block(transaction)
                    if (batch.events.isNotEmpty()) manager.registerSynchronization(batch)
                    completed = result
                    result
                } finally {
                    manager.unbindResource(Batch::class.java)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val result = completed ?: throw failure
            val hash = batch.hashes.firstOrNull() ?: throw failure
            // A plain INSERT succeeded for every hash. One durable row proves the entire transaction committed.
            if (!retryRecovery { repository.findCommittedHash(hash) != null }) throw failure
            logger.warn(failure) { "Recovered committed ledger batch containing $hash" }
            retryRecovery { recover(batch) }
            return result
        } finally {
            batch.hashes.forEach(pendingHashes::remove)
        }
    }

    private suspend fun recover(batch: Batch) {
        // Validation needs the current heads. Weight changes still need the original event snapshots.
        val publicKeys =
            batch.events
                .filterIsInstance<AccountUpdated>()
                .map { it.updatedAccount.publicKey }
                .distinct()
        if (publicKeys.isNotEmpty()) accounts.refreshHeads(publicKeys)

        // Bootstrap can consume a SEND while its commit is being confirmed.
        val hashes = batch.events.filterIsInstance<ReceivableSaved>().map { it.receivable.hash }
        if (hashes.isNotEmpty()) {
            val outstanding = receivables.findAllById(hashes).map { it.hash }.toSet()
            batch.events.removeAll { it is ReceivableSaved && it.receivable.hash !in outstanding }
        }
        batch.publishRemaining()
    }

    private suspend fun <T> retryRecovery(action: suspend () -> T): T {
        var backoff = 100L
        while (true) {
            try {
                return action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                logger.warn(exception) { "Ledger commit recovery failed. Retrying in ${backoff}ms" }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        }
    }

    internal class Batch(
        private val publisher: EventPublisher,
    ) : TransactionSynchronization {
        val hashes = mutableListOf<AttoHash>()
        val events = ArrayDeque<Event>()

        override fun afterCommit(): Mono<Void> = Mono.fromRunnable { publishRemaining() }

        fun publishRemaining() {
            while (events.isNotEmpty()) {
                publisher.publish(events.first())
                events.removeFirst()
            }
        }
    }
}
