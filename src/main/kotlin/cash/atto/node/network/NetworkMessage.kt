package cash.atto.node.network

import cash.atto.node.network.guardian.ExpectedResponses
import cash.atto.protocol.AttoMessage
import cash.atto.protocol.AttoNode
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.context.ApplicationEventPublisher
import org.springframework.core.ResolvableType
import org.springframework.core.ResolvableTypeProvider
import org.springframework.stereotype.Component
import java.net.InetSocketAddress
import java.net.URI
import java.time.Instant
import kotlin.math.ceil
import kotlin.math.ln

sealed interface NetworkMessage<T : AttoMessage> : ResolvableTypeProvider {
    val payload: T
    val timestamp: Instant

    override fun getResolvableType(): ResolvableType =
        ResolvableType.forClassWithGenerics(this.javaClass, ResolvableType.forInstance(payload))
}

enum class MessageSource {
    WEBSOCKET,
    REST,
}

data class InboundNetworkMessage<T : AttoMessage>(
    val source: MessageSource,
    val publicUri: URI,
    val socketAddress: InetSocketAddress,
    override val payload: T,
    override val timestamp: Instant = Instant.now(),
) : NetworkMessage<T>

data class DirectNetworkMessage<T : AttoMessage>(
    val publicUri: URI,
    override val payload: T,
    val expectedResponseCount: ULong = 0UL,
    override val timestamp: Instant = Instant.now(),
) : NetworkMessage<T>

enum class BroadcastStrategy {
    EVERYONE,
    VOTERS,
    VOTERS_AND_SAMPLE,
}

data class BroadcastNetworkMessage<T : AttoMessage>(
    val strategy: BroadcastStrategy,
    val exceptions: Set<URI> = setOf(),
    override val payload: T,
    override val timestamp: Instant = Instant.now(),
) : NetworkMessage<T> {
    fun recipients(nodes: Sequence<AttoNode>): List<URI> {
        val eligible = nodes.filter { it.publicUri !in exceptions }
        return when (strategy) {
            BroadcastStrategy.EVERYONE -> {
                eligible.map { it.publicUri }.toList()
            }

            BroadcastStrategy.VOTERS -> {
                eligible.filter { it.isVoter() }.map { it.publicUri }.toList()
            }

            BroadcastStrategy.VOTERS_AND_SAMPLE -> {
                val (voters, others) = eligible.partition { it.isVoter() }
                // Voters are additional recipients and never consume a random slot.
                val sample =
                    if (others.size <= 2) {
                        others
                    } else {
                        val fanout = ceil(ln((voters.size + others.size).toDouble())).toInt()
                        others.shuffled().take(fanout)
                    }
                (voters + sample).map { it.publicUri }
            }
        }
    }
}

@Component
class NetworkMessagePublisher(
    private val publisher: ApplicationEventPublisher,
    private val expectedResponses: ExpectedResponses,
) {
    private val logger = KotlinLogging.logger {}

    fun publish(message: NetworkMessage<*>) {
        logger.trace { "$message" }
        // Reserve response credits before an asynchronous transport listener can send the request.
        if (message is DirectNetworkMessage<*>) {
            expectedResponses.record(message)
        }
        publisher.publishEvent(message)
    }
}
