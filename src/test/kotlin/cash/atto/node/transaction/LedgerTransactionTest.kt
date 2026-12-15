package cash.atto.node.transaction

import cash.atto.commons.AttoAmount
import cash.atto.commons.AttoHash
import cash.atto.commons.AttoHeight
import cash.atto.commons.AttoOpenBlock
import cash.atto.commons.AttoPrivateKey
import cash.atto.commons.AttoPublicKey
import cash.atto.commons.AttoSendBlock
import cash.atto.commons.AttoSigner
import cash.atto.commons.toAtto
import cash.atto.commons.worker.AttoWorker
import cash.atto.node.account.Account
import cash.atto.node.account.AccountCrudRepository
import cash.atto.node.account.AccountRepository
import cash.atto.node.account.AccountService
import cash.atto.node.account.AccountUpdated
import cash.atto.node.account.getByAlgorithmAndPublicKey
import cash.atto.node.receivable.ReceivableRepository
import cash.atto.node.receivable.ReceivableSaved
import cash.atto.node.transaction.validation.TransactionValidationManager
import cash.atto.node.vote.weight.VoteWeighter
import io.r2dbc.spi.ConnectionFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationEvent
import org.springframework.context.ApplicationListener
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.PayloadApplicationEvent
import org.springframework.r2dbc.connection.R2dbcTransactionManager
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.reactive.GenericReactiveTransaction
import org.springframework.transaction.reactive.TransactionSynchronizationManager
import org.springframework.transaction.reactive.TransactionalOperator
import reactor.core.publisher.Mono
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.server.port=0", "websocket.port=0"],
)
class LedgerTransactionTest
    @Autowired
    constructor(
        private val context: ConfigurableApplicationContext,
        private val factory: ConnectionFactory,
        private val ledger: LedgerTransaction,
        private val signer: AttoSigner,
        private val accounts: AccountRepository,
        private val storedAccounts: AccountCrudRepository,
        private val accountService: AccountService,
        private val validation: TransactionValidationManager,
        private val transactions: TransactionRepository,
        private val weights: VoteWeighter,
        private val receivables: ReceivableRepository,
    ) {
        @Test
        fun `recovery refreshes a stale cache refill before the next block is validated`() =
            runBlocking {
                // Given
                val previous = checkNotNull(accounts.findById(signer.publicKey))
                val transaction = send(previous)
                val evicted = CompletableDeferred<Unit>()
                val finishCommit = CompletableDeferred<Unit>()
                val manager =
                    object : R2dbcTransactionManager(factory) {
                        private lateinit var commit: Mono<Void>

                        override fun doCommit(
                            synchronizationManager: TransactionSynchronizationManager,
                            status: GenericReactiveTransaction,
                        ): Mono<Void> {
                            // Spring sees an unknown outcome while MySQL is still finishing the commit.
                            commit = super.doCommit(synchronizationManager, status)
                            return Mono.error(TransactionSystemException("Commit acknowledgement unavailable"))
                        }

                        override fun doCleanupAfterCompletion(
                            synchronizationManager: TransactionSynchronizationManager,
                            transaction: Any,
                        ): Mono<Void> {
                            evicted.complete(Unit)
                            return mono { finishCommit.await() }
                                .then(commit)
                                .then(super.doCleanupAfterCompletion(synchronizationManager, transaction))
                        }
                    }

                // When
                val election =
                    async {
                        ledger.execute(TransactionalOperator.create(manager)) {
                            accountService.add(TransactionSource.ELECTION, listOf(transaction))
                        }
                    }
                try {
                    withTimeout(10_000) { evicted.await() }
                    assertEquals(previous.height, accounts.findById(signer.publicKey)?.height)
                } finally {
                    finishCommit.complete(Unit)
                }
                withTimeout(10_000) { election.await() }

                // Then
                val durable = checkNotNull(storedAccounts.findById(signer.publicKey))
                val cached = checkNotNull(accounts.findById(signer.publicKey))
                assertEquals(transaction.hash, durable.lastTransactionHash)
                assertEquals(durable.lastTransactionHash, cached.lastTransactionHash)
                assertNull(validation.validate(cached, send(durable)))
                await().atMost(5, TimeUnit.SECONDS).until { weights.get(previous.representativePublicKey) == durable.balance }
            }

        @Test
        fun `a lost acknowledgement recovers the original voting weight change even after bootstrap advances the head`() =
            runBlocking {
                // Given
                val previous = checkNotNull(accounts.findById(signer.publicKey))
                val send = send(previous)
                val representative = previous.representativePublicKey
                val initialWeight = weights.get(representative)
                val committed = CompletableDeferred<Unit>()
                val reportFailure = CompletableDeferred<Unit>()
                val operator =
                    failingCommit(commitFirst = true) {
                        committed.complete(Unit)
                        reportFailure.await()
                    }
                val updates = CopyOnWriteArrayList<AccountUpdated>()
                val listener =
                    ApplicationListener<ApplicationEvent> { event ->
                        val update = (event as? PayloadApplicationEvent<*>)?.payload as? AccountUpdated
                        if (update?.transaction?.hash == send.hash) updates.add(update)
                    }
                context.addApplicationListener(listener)
                try {
                    // When
                    val election =
                        async {
                            ledger.execute(operator) {
                                accountService.add(TransactionSource.ELECTION, listOf(send))
                            }
                        }
                    withTimeout(10_000) { committed.await() }
                    val next = send(checkNotNull(accounts.findById(signer.publicKey)))
                    ledger.execute(TransactionalOperator.create(R2dbcTransactionManager(factory))) {
                        accountService.add(TransactionSource.BOOTSTRAP, listOf(next))
                    }
                    reportFailure.complete(Unit)
                    val result = withTimeout(10_000) { election.await() }

                    // Then
                    assertEquals(send.hash, transactions.findById(send.hash)?.hash)
                    assertEquals(next.hash, accounts.findById(signer.publicKey)?.lastTransactionHash)
                    await().atMost(5, TimeUnit.SECONDS).until {
                        updates.isNotEmpty() && weights.get(representative) == initialWeight - AttoAmount(20UL)
                    }
                    assertEquals(TransactionSource.ELECTION, updates.single().source)
                    assertEquals(result.single(), updates.single().updatedAccount)
                } finally {
                    reportFailure.complete(Unit)
                    context.removeApplicationListener(listener)
                }
            }

        @ParameterizedTest
        @ValueSource(booleans = [true, false])
        fun `a lost acknowledgement only publishes a receivable if it is still pending`(consumed: Boolean) =
            runBlocking {
                // Given
                val previous = checkNotNull(accounts.findById(signer.publicKey))
                val receiver = AttoPrivateKey.generate().toSigner()
                val send = send(previous, receiver.publicKey)
                assertNull(validation.validate(previous, send))
                val committed = CompletableDeferred<Unit>()
                val reportFailure = CompletableDeferred<Unit>()
                val operator =
                    failingCommit(commitFirst = true) {
                        committed.complete(Unit)
                        reportFailure.await()
                    }
                val published = CopyOnWriteArrayList<AttoHash>()
                val listener =
                    object : ApplicationListener<PayloadApplicationEvent<ReceivableSaved>> {
                        override fun supportsAsyncExecution(): Boolean = false

                        override fun onApplicationEvent(event: PayloadApplicationEvent<ReceivableSaved>) {
                            val receivable = event.payload.receivable
                            if (receivable.receiverPublicKey == receiver.publicKey) published.add(receivable.hash)
                        }
                    }
                val election =
                    async {
                        ledger.execute(operator) {
                            accountService.add(TransactionSource.ELECTION, listOf(send))
                        }
                    }
                try {
                    withTimeout(10_000) { committed.await() }
                    if (consumed) {
                        val open = open(previous, send, receiver)
                        val account = accounts.getByAlgorithmAndPublicKey(previous.algorithm, receiver.publicKey, previous.network)
                        assertNull(validation.validate(account, open))
                        ledger.execute(TransactionalOperator.create(R2dbcTransactionManager(factory))) {
                            accountService.add(TransactionSource.BOOTSTRAP, listOf(open))
                        }
                    }
                    val expected = if (consumed) emptyList() else listOf(send.hash)
                    context.addApplicationListener(listener)
                    assertEquals(expected, receivables.findAllDesc(listOf(receiver.publicKey), AttoAmount(1UL)).toList().map { it.hash })

                    // When
                    reportFailure.complete(Unit)
                    withTimeout(10_000) { election.await() }

                    // Then
                    assertEquals(expected, published)
                    await().atMost(5, TimeUnit.SECONDS).until {
                        weights.get(previous.representativePublicKey) == send.block.balance
                    }
                } finally {
                    reportFailure.complete(Unit)
                    context.removeApplicationListener(listener)
                }
            }

        @Test
        fun `a failed commit before durability releases the hash for bootstrap`() {
            // Given
            val previous = runBlocking { checkNotNull(accounts.findById(signer.publicKey)) }
            val send = runBlocking { send(previous) }

            // When
            assertThrows<IllegalStateException> {
                runBlocking {
                    ledger.execute(failingCommit(commitFirst = false)) {
                        accountService.add(TransactionSource.ELECTION, listOf(send))
                    }
                }
            }

            // Then
            runBlocking {
                assertNull(transactions.findById(send.hash))
                assertEquals(previous.lastTransactionHash, accounts.findById(signer.publicKey)?.lastTransactionHash)
                ledger.execute(TransactionalOperator.create(R2dbcTransactionManager(factory))) {
                    accountService.add(TransactionSource.BOOTSTRAP, listOf(send))
                }
                assertEquals(send.hash, transactions.findById(send.hash)?.hash)
                await().atMost(5, TimeUnit.SECONDS).until {
                    weights.get(previous.representativePublicKey) == send.block.balance
                }
            }
        }

        private fun failingCommit(
            commitFirst: Boolean,
            afterCleanup: suspend () -> Unit = {},
        ): TransactionalOperator {
            val manager =
                object : R2dbcTransactionManager(factory) {
                    override fun doCommit(
                        synchronizationManager: TransactionSynchronizationManager,
                        status: GenericReactiveTransaction,
                    ): Mono<Void> {
                        val failure = Mono.error<Void>(IllegalStateException("Commit acknowledgement unavailable"))
                        if (!commitFirst) return failure
                        return super.doCommit(synchronizationManager, status).then(failure)
                    }

                    override fun doCleanupAfterCompletion(
                        synchronizationManager: TransactionSynchronizationManager,
                        transaction: Any,
                    ): Mono<Void> = super.doCleanupAfterCompletion(synchronizationManager, transaction).then(mono { afterCleanup() }).then()
                }
            return TransactionalOperator.create(manager)
        }

        private suspend fun open(
            previous: Account,
            send: Transaction,
            receiver: AttoSigner,
        ): Transaction {
            val block =
                AttoOpenBlock(
                    network = previous.network,
                    version = previous.version,
                    algorithm = previous.algorithm,
                    publicKey = receiver.publicKey,
                    balance = (send.block as AttoSendBlock).amount,
                    timestamp = previous.lastTransactionTimestamp.plusMillis(2).toAtto(),
                    sendHashAlgorithm = previous.algorithm,
                    sendHash = send.hash,
                    representativeAlgorithm = previous.algorithm,
                    representativePublicKey = receiver.publicKey,
                )
            return Transaction(block, receiver.sign(block), AttoWorker.cpu().work(block))
        }

        private suspend fun send(
            previous: Account,
            receiver: AttoPublicKey = AttoPublicKey(Random.nextBytes(32)),
        ): Transaction {
            val block =
                AttoSendBlock(
                    network = previous.network,
                    algorithm = previous.algorithm,
                    publicKey = previous.publicKey,
                    version = previous.version,
                    height = AttoHeight(previous.height.toULong() + 1UL),
                    balance = previous.balance - AttoAmount(10UL),
                    previous = previous.lastTransactionHash,
                    timestamp = previous.lastTransactionTimestamp.plusMillis(1).toAtto(),
                    receiverAlgorithm = previous.algorithm,
                    receiverPublicKey = receiver,
                    amount = AttoAmount(10UL),
                )
            return Transaction(block, signer.sign(block), AttoWorker.cpu().work(block))
        }
    }
