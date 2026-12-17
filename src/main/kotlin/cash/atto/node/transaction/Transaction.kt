package cash.atto.node.transaction

import cash.atto.commons.AttoBlock
import cash.atto.commons.AttoHash
import cash.atto.commons.AttoHeight
import cash.atto.commons.AttoPublicKey
import cash.atto.commons.AttoSignature
import cash.atto.commons.AttoTransaction
import cash.atto.commons.AttoWork
import cash.atto.node.Event
import cash.atto.node.account.Account
import com.fasterxml.jackson.annotation.JsonIgnore
import kotlinx.io.Buffer
import org.springframework.data.annotation.Id
import org.springframework.data.annotation.Transient
import org.springframework.data.domain.Persistable
import java.net.URI
import java.time.Instant

data class PublicKeyHeight(
    val publicKey: AttoPublicKey,
    val height: AttoHeight,
)

data class Transaction(
    @Transient
    val block: AttoBlock,
    @Transient
    val signature: AttoSignature,
    @Transient
    val work: AttoWork,
    val receivedAt: Instant = Instant.now(),
    val persistedAt: Instant? = null,
    /** Original peer for a live push. HTTP submissions have no sending peer. */
    @Transient
    @get:JsonIgnore
    val receivedFrom: URI? = null,
) : Persistable<AttoHash> {
    companion object {}

    @Id
    val hash = block.hash

    @Transient
    val algorithm = block.algorithm

    val publicKey = block.publicKey
    val height = block.height

    val serialized: Buffer
        get() = this.toAttoTransaction().toBuffer()

    override fun getId(): AttoHash = hash

    override fun isNew(): Boolean = true

    fun toAttoTransaction(): AttoTransaction =
        AttoTransaction(
            block = block,
            signature = signature,
            work = work,
        )

    fun toPublicKeyHeight(): PublicKeyHeight = PublicKeyHeight(this.block.publicKey, this.block.height)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Transaction) return false

        if (block != other.block) return false
        if (signature != other.signature) return false
        if (work != other.work) return false
        if (hash != other.hash) return false
        if (algorithm != other.algorithm) return false
        if (publicKey != other.publicKey) return false

        return true
    }

    override fun hashCode(): Int {
        var result = block.hashCode()
        result = 31 * result + signature.hashCode()
        result = 31 * result + work.hashCode()
        result = 31 * result + hash.hashCode()
        result = 31 * result + algorithm.hashCode()
        result = 31 * result + publicKey.hashCode()
        return result
    }

    override fun toString(): String =
        "Transaction(hash=$hash, publicKey=$publicKey, block=$block, signature=$signature, work=$work, " +
            "receivedAt=$receivedAt, persistedAt=$persistedAt)"
}

fun AttoTransaction.toTransaction(receivedFrom: URI? = null): Transaction =
    Transaction(
        block = block,
        signature = signature,
        work = work,
        receivedFrom = receivedFrom,
    )

/**
 * Reports an unsuccessful local processing attempt. The transaction may already be confirmed or may confirm later.
 */
interface TransactionFailure : Event {
    val transaction: Transaction

    /** Whether the same transaction hash may be retried immediately after this failure. */
    val recoverable: Boolean
        get() = false
}

data class TransactionReceived(
    val transaction: Transaction,
    override val timestamp: Instant = Instant.now(),
) : Event

data class TransactionDropped(
    override val transaction: Transaction,
    override val timestamp: Instant = Instant.now(),
) : TransactionFailure

data class TransactionValidated(
    val account: Account,
    val transaction: Transaction,
    override val timestamp: Instant = Instant.now(),
) : Event

data class TransactionValidationFailed(
    override val transaction: Transaction,
    val cause: Exception,
    override val timestamp: Instant = Instant.now(),
) : TransactionFailure {
    override val recoverable: Boolean
        get() = true
}

enum class TransactionSource {
    BOOTSTRAP,
    ELECTION,
}

enum class TransactionRejectionReason(
    val recoverable: Boolean,
) {
    ALREADY_CONFIRMED(false),
    INVALID_TRANSACTION(false),
    INVALID_NETWORK(false),
    INVALID_BALANCE(false),
    INVALID_AMOUNT(false),
    INVALID_RECEIVER(false),
    INVALID_CHANGE(false),
    INVALID_TIMESTAMP(false),
    INVALID_VERSION(false),
    INVALID_PREVIOUS(false),
    INVALID_REPRESENTATIVE(false),
    PREVIOUS_NOT_FOUND(true),
    RECEIVABLE_NOT_FOUND(true),
    OLD_TRANSACTION(false),
}

data class TransactionRejected(
    val reason: TransactionRejectionReason,
    val message: String,
    val account: Account,
    override val transaction: Transaction,
    override val timestamp: Instant = Instant.now(),
) : TransactionFailure {
    override val recoverable: Boolean
        get() = reason.recoverable
}
