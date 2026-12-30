# How Atto nodes confirm payments

Atto is a digital currency with no protocol fee for payments. An Atto node can confirm Alice's payment to Bob
while Bob is offline. Carol can pay Dan at the same time. The senders update separate **account chains**,
so the network can process both payments without choosing which happened first. Each [transaction][transaction]
carries one account update, called a **block**, the owner's signature and proof of work. Representatives
vote on valid blocks, and each node records the result in its own ledger.

What if Alice signs two payments that spend the same money? A valid signature tells the node that Alice
authorized a payment. The node still has to check her balance, detect the conflict and decide which payment
to record. Those steps explain both the speed of an ordinary payment and the limits of Atto's security.

## What one node can check

Suppose Alice has 25 ATTO. Her last confirmed block is at height 48, the 48th position on her chain. Call its
hash `A48`. She signs a **Send** of 10 ATTO to Bob at height 49, naming `A48` as its predecessor and 15 ATTO
as her new balance.

A wallet can submit the transaction to `POST /transactions`. A peer can relay it over WebSocket. Both paths
lead to the same [ledger checks][validators]. The node [looks up Alice's current account state][validation],
so it can check her proposal without replaying her first 48 blocks.

| What the node checks | What that catches |
| --- | --- |
| Network, block format and owner's [Ed25519 signature][signature] over the block hash | Changing Bob's address, the amount or the signed timestamp invalidates the signature. |
| Height 49 and the [exact previous hash][previous] `A48` | Height 50 leaves a gap. A block at 49 built on another history fails the hash check. |
| A positive amount and `15 + 10 = 25` | A Send that pays Bob while leaving Alice with 25 ATTO fails, even if Alice signs it. |
| Increasing timestamp, supported version and valid proof of work | A block must be later than its predecessor and meet the work requirement for its timestamp. |

Now suppose Alice also signs a Send of 20 ATTO to Carol leaving 5 ATTO, again at 49 after `A48`.
**Each proposal passes on its own.** Together they would spend 30 ATTO from a balance of 25.
The node needs a rule for choosing one successor, even if both transfers would individually be affordable.

## How Atto handles a double spend <!-- #how-the-node-resolves-a-competing-spend -->

Atto uses **Open Representative Voting (ORV)**. Account holders delegate voting weight to representatives
while keeping their spending keys. A representative signs a vote naming a block hash. Creating more voting
keys gives an operator no extra balance.

The node starts an [election][election] for Alice at height 49 even if it has seen only one candidate.
If both candidates arrive while the election is open, they compete in the same election. Invalid blocks
fail before voting, regardless of how much support they have.

### How Atto counts votes and reaches quorum

**Quorum** is the minimum weight a candidate needs. At startup and then hourly, the node [calculates
the threshold][weight] from the weight of representatives it has seen vote in the last 14 days.
It starts with [votes stored in its database][weight-query] and tracks newly validated votes in memory.

The [default threshold][settings] is 65% of that online weight, with a floor of 10 billion ATTO.
A node with no stored vote history starts at the floor. In the smallest units, called raw, the exact
rule is `max(10 billion ATTO expressed in raw, 65 × floor(online raw / 100))`.

With 18 billion ATTO online, a candidate needs 11.7 billion. With 12 billion online, 65% would be 7.8 billion,
so the floor applies. If only 9 billion can respond, even unanimous support falls short. A representative
who just went offline may still count toward the threshold.

The node checks [vote signatures][vote] and keeps each representative's latest accepted vote. It ranks candidates
by current delegated weight. If a representative switches, the old candidate loses that support immediately.
For five seconds after observing the switch, the node excludes that weight when testing the leader for quorum.
The next accepted vote triggers a new check. First votes have no such delay.

### Which votes do Atto voters and historical nodes see?

Atto separates **voting** from **serving ledger history**. A representative runs a voting node to sign
votes. A historical node stores and serves account history. Both check blocks and count votes locally.
A node can [perform both roles][roles].

The [voting node][voter] chooses who gets each broadcast. Peers that [relay votes][relay] follow the
same [routing rule][routing].

| Vote | What it says | Who normally receives it |
| --- | --- | --- |
| Provisional | The representative currently supports this block and can change its choice. | Voting peers, including voters that also serve history. |
| Final | The representative marks its choice as final. In a live election the reference voter broadcasts this after committing the winner locally. | All connected peers, including historical nodes that do not vote. |

Suppose Bob checks his payment through a **historical-only node**. Under normal broadcasts it sees only
final votes. It still checks the Send and needs enough eligible voting weight to confirm it locally.
The sender controls which peers receive each broadcast. If Bob's node does receive a valid provisional
vote, its [live election][tally] can count it under the same rules as a voting node.

### When Bob can spend the money

A voter can reach quorum on provisional votes alone. The node then queues the winner for storage.
Suppose Bob's payment wins. In [one database transaction][save], the node records Alice's new balance and
creates a **receivable** worth 10 ATTO for Bob. A [unique index][schema] permits one stored block per
account and height. After commit, [voting nodes][voter] can broadcast their final votes.

Bob can verify the confirmed Send while the amount is still receivable. To spend it, he signs a **Receive**
referencing the Send hash, or an **Open** if this is his first block. The node [checks the recipient and exact
credit][receive] and [removes the receivable][consume] when saving the receipt. A second claim has no receivable
left to consume. Alice cannot cancel a confirmed Send by spending the 10 ATTO again.

## What makes an Atto node fast? <!-- #where-the-node-saves-time -->

**An Atto node runs live elections in memory and stores the confirmed ledger in MySQL.** It can count
votes as they arrive without a database query for each vote. As soon as Alice's payment reaches quorum,
the node can start saving it. There is no scheduled block interval.

### What does an Atto node keep in memory?

Suppose the node just confirmed `A48` and Alice sends 10 ATTO to Bob. The node first checks its
in-memory account cache for Alice's latest balance and block hash. A second cache helps when Bob claims
the payment.

| What the node keeps in RAM | How it helps with this payment |
| --- | --- |
| [Recent account states][accounts], indexed by public key | A cache hit gives the node Alice's balance of 25 ATTO, height 48, hash `A48` and previous timestamp without reading her account from MySQL. |
| [Recent receivables][receivables], indexed by Send hash | Once the Send commits, the node can check Bob's claim against the cached recipient, amount and timestamp. |
| [Representative weights][weight], indexed by voting key | At startup the node [sums account balances by representative][weight-query]. It adjusts the totals as it processes committed account changes, so each tally can use the totals already in memory. |
| [Active elections][election], indexed by account and height | The node keeps both candidates for Alice's height 49 and each representative's latest accepted vote together. It can change the leader without writing either candidate to the ledger. |

The account and receivable caches each hold up to **100,000 entries**. Entries expire ten minutes after
the node writes them to the cache. A full cache can evict them sooner. On a miss, the node reads the
account or receivable from MySQL.

What if Bob comes back tomorrow? **The 10 ATTO do not expire with the cache entry.** The node can still
find the outstanding receivable by its Send hash and apply the same [receipt checks][receive].

### When does the node write to MySQL?

Suppose Alice's payment has 11.5 billion ATTO of eligible support. A first vote from a representative
with 200 million takes it to the 11.7 billion threshold. The node now has a winner in memory. If the
process stops before the database commit, that decision alone leaves no confirmed payment in its ledger.

The [election processor][processor] can save Alice's payment without waiting for a batch to fill.
Under load, the node can group up to 1,000 winners into one commit, stopping before a second update
to the same account. It can [insert many signed transactions in one SQL statement][bulk-insert].
Each payment still wins its own election.

The node commits [Alice's balance of 15 ATTO][save] together with [her signed Send and Bob's 10 ATTO
receivable][ledger-write]. After commit, the node publishes an account update. The [publication API][publication]
matches the hash to Alice's pending request and returns the confirmed transaction in the original HTTP
reply. Her wallet can wait for that reply without polling the node.

### How Atto reduces network and signing delays

- **Prepare proof of work early.** Alice's wallet can search for a nonce using `A48` before she picks
  Bob or the amount. An Open uses the account public key. Finding a nonce can take many attempts, while
  [checking one][work] costs one hash. The nonce must meet the threshold for the block Alice eventually signs.
  Work makes spam costlier. It gives the sender no extra voting weight.
- **Handle messages that arrive out of order.** If Bob's Receive arrives while Alice's Send is pending,
  the [transaction queue][queue] can hold the Receive in memory and retry it when the Send commits.
  The node can also [buffer an early vote][early-votes] until the election opens, so the representative
  need not send it again.
- **Limit vote traffic.** Sending [provisional votes only to voters][routing] saves historical-only
  nodes the bandwidth and signature checks for every change of preference during an election.
- **Prepare a final vote during the election.** An eligible voter can [start signing][pre-sign] a final
  vote while votes are still arriving. After the local commit it [compares the cached block hash][reuse]
  with the winner's hash before deciding whether to reuse the signed vote. This can shorten the wait for
  historical nodes to hear the result.

### Why unrelated payments can run in parallel

Alice's payment to Bob and Carol's payment to Dan can confirm in either order. The [transaction queue][queue]
filters duplicate hashes. [Balance groups][groups] have separate queue limits, so a burst in one group
cannot fill the others. While Bob waits for Alice's Send, Carol's payment can proceed. Bob must receive
the money from Alice before he can spend it.

[Guerraoui and colleagues][consensus] (2019) explain why this distinction matters. With one owner per
account, a payment system can order each owner's withdrawals and check dependencies across accounts
without ordering every payment globally. Their result leaves open how Atto resolves competing withdrawals.

### What confirmation speed measures

The [Atto metrics page](https://atto.cash/metrics#confirmation-speed) measures the interval between
`received_at` and `persisted_at` in the [transaction table][schema]. For a live payment, the clock
starts when the node receives it. During catch-up, the node [reloads a staged transaction][reload]
with a [fresh receipt time][received-at]. The interval can then omit time spent waiting for missing blocks.

MySQL sets `persisted_at` on insert. The commit and the wallet's reply can come later. The
[collector](https://atto.cash/docs/whitepaper/technical#what-determines-payment-latency) combines two
node databases. A Send stored by both can contribute twice. A submission that never reaches storage
contributes no completed interval.

A customer's wait also includes preparing the payment, contacting a node and getting the reply. Bob's receipt
is another transaction. Nodes share CPU, bandwidth and database capacity. A full queue can drop a submission,
and slow or unavailable representatives can delay a decision even on an idle server.

<details>
<summary>Measure seven days on one historical node (MySQL 8)</summary>

Run this in a separate read-only session on a snapshot taken after the week ends. The query can
scan the transaction table and sort a large sample. Set the start to a UTC time after the node
finished syncing. Each day begins at that same UTC time. A row received exactly at a boundary
counts toward the new day. The query excludes rows where `persisted_at` precedes `received_at`.

```sql
SET SESSION time_zone = '+00:00';
SET @start_utc = '2026-12-01 08:00:00.000';

WITH RECURSIVE buckets (day_no) AS (
  SELECT 0
  UNION ALL
  SELECT day_no + 1 FROM buckets WHERE day_no < 7
), observations AS (
  SELECT 1 + TIMESTAMPDIFF(DAY, @start_utc, received_at) AS day_no,
         TIMESTAMPDIFF(MICROSECOND, received_at, persisted_at) / 1000.0 AS ms
  FROM `transaction`
  WHERE received_at >= @start_utc
    AND received_at < DATE_ADD(@start_utc, INTERVAL 7 DAY)
    AND persisted_at >= received_at
), samples AS (
  SELECT day_no, ms FROM observations
  UNION ALL
  SELECT 0, ms FROM observations
), ranked AS (
  SELECT day_no, ms,
         ROW_NUMBER() OVER (PARTITION BY day_no ORDER BY ms) AS pos,
         COUNT(*) OVER (PARTITION BY day_no) AS n
  FROM samples
)
SELECT IF(b.day_no = 0, 'week', CONCAT('day ', b.day_no)) AS sample_window,
       COUNT(r.ms) AS sample_count,
       AVG(r.ms) AS mean_ms,
       MAX(CASE WHEN r.pos = CEIL(r.n * 0.50) THEN r.ms END) AS p50_ms,
       MAX(CASE WHEN r.pos = CEIL(r.n * 0.95) THEN r.ms END) AS p95_ms,
       MAX(CASE WHEN r.pos = CEIL(r.n * 0.99) THEN r.ms END) AS p99_ms
FROM buckets AS b
LEFT JOIN ranked AS r ON r.day_no = b.day_no
GROUP BY b.day_no
ORDER BY b.day_no = 0, b.day_no;
```

Bucket 0 pools all observations for the week. The query uses nearest-rank percentiles. For p95,
it takes the value at rank `CEIL(0.95 × sample_count)` in ascending order. If day 1 has nineteen
10 ms observations, day 2 has one 1,000 ms observation and the rest of the week is empty, the
weekly p95 is the 19th value, **10 ms**. Averaging the two daily p95s would give 505 ms.

Days without samples still appear with a count of 0 and `NULL` timings. Check node logs for gaps
before comparing weeks. A row count alone cannot establish uptime.

</details>

## How signed timestamps define time-based epochs <!-- #timestamp-epochs -->

An Atto block carries an [owner-signed timestamp][signed-time] in [milliseconds][millis]. For a confirmed
transaction stamped `X`, a node that passed the time check had a clock reading **at least `X − 60 seconds`**
at validation. Every valid successor on that account must carry a timestamp **strictly after X**.

### What the 60-second tolerance means

Atto's [future-time check][future] rejects a block timestamp more than 60 seconds ahead of the validating node's clock.
For a block stamped `12:00:00.000`, a node reading `11:59:00.000` can accept the time. A node reading
`11:58:59.999` is one millisecond too early. The same signed block may pass later without changing a byte.

The bound applies to each validating clock. Its relationship to real time depends on clock accuracy.
The signature tells you which time the owner put in the block. The owner could have signed it earlier,
submitted it later, or chosen an old time. A confirmation alone cannot establish the exact time of signing,
first publication or delivery to Bob.

### Which transactions must come after X?

Alice's next block must be [later than her previous block][ordering]. Bob's Open or Receive must be
[later than the Send][receive] it claims. If his account already exists, his earliest possible receipt
timestamp is `max(Bob's previous timestamp, Alice's Send timestamp) + 1 ms`.

Suppose Alice's Send says `12:00:00.000` and Bob's previous block says `12:00:00.040`. A Receive at
`12:00:00.001` comes after the Send but fails on Bob's chain. His earliest valid time is `12:00:00.041`.
Every later payment from Bob must also come after that receipt.

For unrelated accounts, equal timestamps are legal and a later-dated payment can confirm first. This is the
one-way implication in [Leslie Lamport's Clock Condition][lamport], applied here to ledger dependencies.
Following a link forward increases time. Comparing two times alone cannot tell you whether a link exists.

### A rule change at midnight

Atto uses the block's UTC year and network to select a [proof-of-work threshold][work].
This creates a **time-based epoch** for that rule. A node checking an old payment can reconstruct the work
requirement from the block, even years after the payment.

On the LIVE network, a work hash passes if its unsigned 64-bit value is at most the threshold.
The node divides the [initial threshold][network] by `floor(2^((year − 2024) / 2))` and rounds the result
down to an integer.

| Signed UTC year | Largest accepted value | Number of accepted hash values |
| --- | --- | --- |
| 2025 | 8,589,934,591 | 2³³ |
| 2026 | 4,294,967,295 | 2³² |
| 2027 | 4,294,967,295 | 2³² |

The 2026 rule accepts half as many outputs as 2025, doubling the expected search effort for uniformly
distributed hashes. Rounding leaves 2027 unchanged. A wallet that prepared work in December should check
it again against the threshold for the timestamp it signs in January.

Suppose Alice's Send is stamped **1 January 2026 at 00:00:00 UTC**. A node whose clock still reads
23:59:30 on 31 December checks it under the 2026 rule. Once that Send confirms, Alice cannot return to
2025 on her next block. Bob cannot use 2025 to claim it either. The Send alone leaves Bob's chain untouched.

If Carol's last block was in 2024, she could still publish a valid block dated 2025 in 2026.
The tolerance limits future dates. There is no corresponding rolling age limit, although a large gap
between block time and arrival time can reduce [queue priority][groups]. An old rule can therefore remain
usable on a dormant chain. A policy that must retire old rules everywhere at once would need another mechanism.

### Why a scheduled change needs no upgrade block

Every Atto node that knows the schedule can calculate the work requirement from the same signed block.
The node needs no message announcing the new year and no special signature to upgrade Alice's account.
Once a block carries a 2026 timestamp, every block that depends on it must be dated 2026 or later.
An unrelated account can follow its own timeline.

This works for rules the software already knows. Atto's [block version][version] is separate from the
work schedule. The node supports version 0 and [rejects account downgrades][ordering]. Introducing an
incompatible format would still require new software and a way to activate it.

## What Atto's security depends on <!-- #what-security-depends-on -->

**Safety** means honest nodes do not confirm incompatible histories. **Liveness** means that eligible
payments can eventually make progress. A system can preserve safety while a payment waits indefinitely.
For example, too little reachable voting weight can stop confirmations even when every available voter agrees.

Atto checks ownership, balances and dependencies locally. Its database rules protect the local ledger.
Agreement across nodes also depends on which representatives they count, how much weight each has and
when votes arrive. Many representatives can share one operator or hosting provider, so the number of online
keys alone tells you little about independent control.

### Can a split in provisional votes cause a double spend?

**A split among voters alone does not establish a successful double spend.** Suppose Bob and Carol are
merchants, each running a historical-only Atto node. As long as provisional votes stay among voters,
neither merchant's node counts them toward either of Alice's competing Sends at height 49.

Now suppose the voters commit different choices. Both merchants see the same final votes, assign them
the same weights and require 11.7 billion ATTO for quorum. If the Send to Bob gets 10 billion in final
votes and the Send to Carol gets 8 billion, neither node confirms either payment from those votes.

What changes if Bob's node also votes? It can [commit a winner on provisional support][election].
A representative whose provisional vote counted for Bob can [change its choice][voter] and cast its
final vote for Carol. Even with identical weights, Bob's earlier tally and Carol's tally of final votes
could favor different Sends without anyone signing two final votes. That possibility alone does not
show that two merchants accepted conflicting payments on the live network.

**Normal broadcast routing alone cannot guarantee that a historical node counts only final votes.**
The [live vote check][push] verifies the signed vote. The [quorum test][tally] counts eligible weight
and has no separate final-vote requirement for historical nodes. Other paths explicitly require final
votes. For example, historical nodes [retain only final votes from a winning tally][record] for later
use, and the [vote stream for an advertised head][stream] requires final votes during catch-up.

### Why a timestamp cannot freeze voting weight

Imagine two nodes that agree perfectly on the time. A third account changes its representative from R to S.
One node has processed that change and the other is still catching up. Both can verify the same signatures on
Alice's competing payments. They may assign very different weights to votes from R and S.

Atto [publishes account changes after commit][save]. The [weight calculator][weight] then subtracts a Send
from the sender's representative, adds received funds to the recipient's representative, or moves an account's
balance on a Change. A pending candidate alone does not move that balance. A signed timestamp orders the
blocks along a chain, but it cannot tell the node which other accounts have changed representatives.

If both nodes used the **same fixed distribution** of 18 billion ATTO, any two sets of supporters with
11.7 billion each would overlap by at least `11.7 + 11.7 − 18 = 5.4` billion. Under those assumptions,
two conflicting quorums made entirely of final votes would require representatives holding at least
5.4 billion ATTO of voting weight to sign both choices. That calculation depends on both nodes using
the same weights and threshold. It gives no general minimum cost for a double spend.

An Atto vote signs a block hash without binding it to a common weight snapshot. The [node security notes][security]
document two limitations. **SEC-L001** concerns different local views of delegation. **SEC-L002** concerns
the timing of asynchronous updates to local weight calculations. Controlled examples produced opposing local
quorum decisions. They did not establish simultaneous conflicting network finality, its likelihood on the
live network or an economic cost to cause it.

## How a node catches up

Suppose an Atto node last saw Alice at height 48. A peer advertises a newer head at 52. The height tells
the node what is missing. The hashes tell it which history fits. There are three steps on this path.

1. **Check the advertised head.** The node requests [signed final votes][stream] for the head. It
   [filters and counts these votes][head] using its local weights and quorum, with a minimum of 1 million
   ATTO per admitted representative. In a live election the [incoming vote weight check][live-weight]
   requires positive weight, and provisional votes can count.
2. **Fill the gap backwards.** A historical peer can supply 49 through 51. Block 52 identifies the expected
   hash of 51, which identifies 50, and so on. The node [checks the links][gap] back toward known history.
3. **Apply the ledger rules forwards.** The node [orders staged blocks by timestamp][ordered] and
   [validates them][bootstrap] against the account state it has. A valid dependency already present in the
   batch has an earlier timestamp. Missing dependencies still need to be fetched. This avoids holding
   another live election for every intermediate block.

## How a wallet or AI agent verifies a payment

**Alice's wallet needs to avoid paying twice.**

1. Save the order and the signed Send's block hash before publishing. The [publication API][publication]
   waits up to 40 seconds for local confirmation. A successful response contains the transaction without
   a separate `hash` field. Compute the hash from the returned block and [compare it with the saved hash][match].
2. After a timeout, lost reply, HTTP 429 or HTTP 503, check `GET /transactions/{hash}` on a historical
   node and inspect Alice's [account history](https://atto.cash/docs/whitepaper/technical#payment-failure-recovery)
   before creating another payment. Another node may already have confirmed the Send.
3. To retry the same signed transaction, use `POST /transactions?deduplicate=true`. The node can reuse
   a pending or confirmed result for that hash. A new Send with a different hash is a separate payment.

**Bob's store needs to avoid delivering twice.**

1. Check the confirmed Send's network, destination, amount and connection to the order. The publication
   reply contains no votes. Bob can verify confirmation through his own node. The signed timestamp alone
   cannot establish that a quote was still valid.
2. Record which Send fulfilled the order so a repeated notification cannot trigger a second delivery.
   Bob can verify the Send while the funds are still receivable. His wallet must confirm an Open or
   Receive before it can spend them.

The code links cite Atto Node v1.40 and Commons 8.0.0. For details, follow the
[transaction processing map][flow], read the [Node API](https://atto.cash/api/node) or use the [node setup guide](https://atto.cash/docs/integration/node).
The [protocol comparison](https://atto.cash/docs/integration/node/protocol-comparison) covers benchmark results and research on voting and epochs.

[transaction]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoTransaction.kt#L21-L31
[validators]: https://github.com/attocash/node/tree/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/validation/validator
[validation]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/validation/TransactionValidationManager.kt#L30-L51
[accounts]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/account/AccountRepository.kt
[receivables]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/receivable/ReceivableRepository.kt#L81-L159
[weight-query]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/vote/weight/WeightRepository.kt#L11-L32
[signature]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoTransaction.kt#L73-L99
[previous]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/validation/validator/PreviousValidator.kt#L17-L32
[election]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/election/Election.kt
[weight]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/vote/weight/VoteWeighter.kt
[settings]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/resources/application.yaml
[vote]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoVote.kt
[save]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/account/AccountService.kt#L160-L195
[schema]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/resources/db/migration/V1__init.sql#L41-L56
[voter]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/election/ElectionVoter.kt
[roles]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/NodeConfiguration.kt#L31-L56
[routing]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/network/NetworkMessage.kt#L43-L64
[relay]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/vote/VoteRebroadcaster.kt#L96-L125
[push]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/protocol/AttoVotePush.kt#L13-L20
[live-weight]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/vote/prioritization/VotePrioritizer.kt#L179-L185
[tally]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/election/Election.kt#L359-L420
[record]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/election/FinalVoteRecorder.kt#L13-L25
[receive]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/validation/validator/ReceiveValidator.kt
[consume]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/receivable/ReceivableService.kt
[work]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoWork.kt
[queue]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/prioritization/TransactionPrioritizer.kt
[groups]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/prioritization/TransactionQueue.kt
[processor]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/election/ElectionProcessor.kt
[bulk-insert]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/TransactionBulkRepositoryImpl.kt#L16-L56
[ledger-write]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/TransactionService.kt#L18-L45
[early-votes]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/vote/prioritization/VotePrioritizer.kt#L55-L86
[pre-sign]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/election/ElectionVoter.kt#L163-L178
[reuse]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/election/ElectionVoter.kt#L199-L212
[signed-time]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoBlock.kt#L284-L299
[millis]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoBufferExtensions.kt#L52-L57
[future]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoBlock.kt#L130-L144
[ordering]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/validation/validator/BlockValidator.kt#L49-L63
[lamport]: https://www.microsoft.com/en-us/research/wp-content/uploads/2016/12/Time-Clocks-and-the-Ordering-of-Events-in-a-Distributed-System.pdf#page=3
[network]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoNetwork.kt#L17-L37
[version]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-core/src/commonMain/kotlin/cash/atto/commons/AttoBlock.kt#L20
[security]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/SECURITY.md#accepted-risks
[consensus]: https://arxiv.org/abs/1906.05574
[stream]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/protocol/AttoVoteStreamResponse.kt#L14-L20
[head]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/bootstrap/discovery/LastDiscoverer.kt
[gap]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/bootstrap/discovery/GapSession.kt
[ordered]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/bootstrap/unchecked/UncheckedTransactionRepository.kt#L15-L27
[bootstrap]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/bootstrap/unchecked/UncheckedTransactionProcessor.kt
[publication]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/TransactionPublicationController.kt
[match]: https://github.com/attocash/commons/blob/979b0103a6c8b554848be5fbd271fc88037e7df7/commons-node/src/commonMain/kotlin/cash/atto/commons/node/AttoNodeOperations.kt#L85-L92
[reload]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/convertion/UncheckedTransactionConverter.kt#L44-L50
[received-at]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/src/main/kotlin/cash/atto/node/transaction/Transaction.kt#L23-L36
[flow]: https://github.com/attocash/node/blob/471c73c9eeef911a2d43beaa4c776dd58affae47/TRANSACTION-PROCESSING.md
