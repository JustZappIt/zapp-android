// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package xyz.justzappit.offramp.atomicswap

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay
import kotlinx.io.IOException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import xyz.justzappit.evm.types.Address
import xyz.justzappit.evm.types.TxHash
import xyz.justzappit.offramp.p2p.Usdc6
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A maker's quote API, for swaps either way. */
interface SwapMaker {
    suspend fun info(): MakerInfo

    /** A quote paying [amount] to [payout], into the Railgun note [payoutNote] commits to. */
    suspend fun quote(
        amount: Usdc6,
        payout: Address,
        payoutNote: NoteCommitment
    ): SwapQuote

    /** The swap the maker opened for [quoteId], [swapId] if it took our share, and the deadlines it picked. */
    suspend fun accept(
        quoteId: String,
        swapId: SwapId,
        acceptance: SwapAcceptance
    ): SwapAccepted

    /** A quote for [amount] of [user]'s private dollars, refunded into the note [refundNote] commits to. */
    suspend fun quoteReverse(
        amount: Usdc6,
        user: Address,
        refundNote: NoteCommitment
    ): ReverseQuote

    suspend fun acceptReverse(
        quoteId: String,
        swapId: SwapId,
        acceptance: SwapAcceptance
    ): SwapAccepted
}

/**
 * A relayer, which sends the transactions of a user with no account on the chain, each with its swap's terms. Each
 * request for a swap carries the [ticket][SwapAccepted.ticket] its accept answered with, where its record keeps one:
 * the gateway gives the swap an allowance of its own then, which other traffic can't use up.
 */
interface SwapRelayer {
    suspend fun terms(): RelayerTerms

    suspend fun fundReverse(
        request: ReverseFundingRequest,
        ticket: String?
    ): Sent

    suspend fun claim(
        reveal: SwapReveal,
        terms: SwapTerms,
        ticket: String?
    ): Sent

    /**
     * Hands over the claim [claim] takes before its window opens, for the relayer to keep and send the moment it does:
     * returns once held, or for a swap claimed already. A refusal holds nothing; a relayer without the route answers
     * `404`.
     */
    suspend fun holdClaim(
        reveal: SwapReveal,
        terms: SwapTerms,
        ticket: String?
    )

    suspend fun payout(
        payout: SwapPayout,
        terms: SwapTerms,
        ticket: String?
    ): Sent

    suspend fun ready(
        authorization: SwapAuthorization,
        terms: SwapTerms,
        ticket: String?
    ): Sent

    suspend fun refund(
        reveal: SwapReveal,
        terms: SwapTerms,
        ticket: String?
    ): Sent

    suspend fun refundPayout(
        payout: SwapPayout,
        terms: SwapTerms,
        ticket: String?
    ): Sent

    suspend fun rescue(
        rescue: SwapRescue,
        terms: SwapTerms,
        ticket: String?
    ): Sent
}

/** The maker over HTTP, on a client that never retries: quotes are single-use, and a timed-out accept may open. */
class MakerClient(
    http: HttpClient,
    baseUrl: Url,
) : SwapMaker {
    private val service = SwapService(http, baseUrl, AtomicSwapService.MAKER)

    override suspend fun info(): MakerInfo = service.get("/v1/info", MakerInfo.serializer())

    override suspend fun quote(
        amount: Usdc6,
        payout: Address,
        payoutNote: NoteCommitment
    ): SwapQuote =
        service.post(
            "/v1/quote",
            QuoteRequest(amount.units(), payout, payoutNote),
            QuoteRequest.serializer(),
            SwapQuote.serializer(),
            isQuick = true,
        ) { it.requireWellFormed() }

    override suspend fun accept(
        quoteId: String,
        swapId: SwapId,
        acceptance: SwapAcceptance
    ): SwapAccepted = service.accept("/v1/quote/$quoteId/accept", acceptance)

    override suspend fun quoteReverse(
        amount: Usdc6,
        user: Address,
        refundNote: NoteCommitment
    ): ReverseQuote =
        service.post(
            "/v1/reverse/quote",
            ReverseQuoteRequest(amount.units(), user, refundNote),
            ReverseQuoteRequest.serializer(),
            ReverseQuote.serializer(),
            isQuick = true,
        ) { it.requireWellFormed() }

    override suspend fun acceptReverse(
        quoteId: String,
        swapId: SwapId,
        acceptance: SwapAcceptance
    ): SwapAccepted = service.accept("/v1/reverse/quote/$quoteId/accept", acceptance)

    // The maker counts a quote's amount in `u32` token base units.
    private fun Usdc6.units(): Long {
        require(micros.signum() > 0) { "an amount the maker can't quote" }
        if (micros.bitLength() > Int.SIZE_BITS) {
            throw AtomicSwapBlockedException(AtomicSwapBlock.AMOUNT_UNQUOTABLE, "more than a quote can name")
        }
        return micros.toLong()
    }
}

/**
 * A relayer over HTTP. Must not retry a request that got no answer: one that timed out may have sent its transaction.
 * A swap's requests answered `503` with a short `Retry-After` go again after it: the relayer sends nothing twice.
 */
class RelayerClient(
    http: HttpClient,
    baseUrl: Url,
) : SwapRelayer {
    private val service = SwapService(http, baseUrl, AtomicSwapService.RELAYER)

    override suspend fun terms(): RelayerTerms =
        service.get("/v1/terms", RelayerTerms.serializer()) { it.requireWellFormed() }

    override suspend fun fundReverse(
        request: ReverseFundingRequest,
        ticket: String?
    ): Sent =
        service.post(
            "/v1/reverse/fund",
            request,
            ReverseFundingRequest.serializer(),
            Sent.serializer(),
            ticket = ticket,
        ) {
            require(it.transactions.size <= 1) { "funding returned multiple transactions" }
        }

    override suspend fun claim(
        reveal: SwapReveal,
        terms: SwapTerms,
        ticket: String?
    ) = service.send("/v1/claim", reveal.request(terms), RevealRequest.serializer(), ticket)

    // Not patient: a 503 leaves it to the next step, so a busy relayer never holds up the claim.
    override suspend fun holdClaim(
        reveal: SwapReveal,
        terms: SwapTerms,
        ticket: String?
    ) {
        service.post(
            "/v1/claim/hold",
            reveal.request(terms),
            RevealRequest.serializer(),
            ClaimHeld.serializer(),
            ticket = ticket,
        ) { require(it.held || it.transactions != null) { "the relayer neither held nor claimed" } }
    }

    override suspend fun payout(
        payout: SwapPayout,
        terms: SwapTerms,
        ticket: String?
    ) = service.send("/v1/payout", payout.request(terms), PayoutRequest.serializer(), ticket)

    override suspend fun ready(
        authorization: SwapAuthorization,
        terms: SwapTerms,
        ticket: String?
    ) = service.send("/v1/reverse/ready", authorization.request(terms), AuthorizationRequest.serializer(), ticket)

    override suspend fun refund(
        reveal: SwapReveal,
        terms: SwapTerms,
        ticket: String?
    ) = service.send("/v1/reverse/refund", reveal.request(terms), RevealRequest.serializer(), ticket)

    override suspend fun refundPayout(
        payout: SwapPayout,
        terms: SwapTerms,
        ticket: String?
    ) = service.send("/v1/reverse/refund-payout", payout.request(terms), PayoutRequest.serializer(), ticket)

    override suspend fun rescue(
        rescue: SwapRescue,
        terms: SwapTerms,
        ticket: String?
    ) = service.send("/v1/reverse/rescue", rescue.request(terms), RescueRequest.serializer(), ticket)
}

private suspend fun <T> SwapService.send(
    path: String,
    request: T,
    serializer: KSerializer<T>,
    ticket: String?,
): Sent = post(path, request, serializer, Sent.serializer(), ticket = ticket, isPatient = true)

/** One swap service over HTTP, whose failures are all [AtomicSwapHttpException]s naming it. */
internal class SwapService(
    private val http: HttpClient,
    private val baseUrl: Url,
    private val service: AtomicSwapService,
) {
    /** A read, which gives up sooner than a request that may be sending a transaction. */
    suspend fun <T> get(
        path: String,
        answer: KSerializer<T>,
        check: (T) -> Unit = {},
    ): T = read(exchange { http.get(url(path)) { quick() } }, answer, check)

    /**
     * A post; one for a swap carries the swap's [ticket], where it has one. A [isPatient] one answered `503` with a
     * short `Retry-After` goes again after it, for as long as [BUSY_PATIENCE] in all; a longer wait is the caller's.
     */
    suspend fun <B, T> post(
        path: String,
        body: B,
        request: KSerializer<B>,
        answer: KSerializer<T>,
        isQuick: Boolean = false,
        ticket: String? = null,
        isPatient: Boolean = false,
        check: (T) -> Unit = {},
    ): T {
        val payload = json.encodeToString(request, body)
        var waited = Duration.ZERO
        var delivered = deliver(path, payload, isQuick, ticket)
        while (isPatient && delivered.status == HttpStatusCode.ServiceUnavailable) {
            val wait = delivered.retryAfter?.takeIf { it <= BUSY_WAIT && waited + it <= BUSY_PATIENCE } ?: break
            waited += wait
            delay(wait)
            delivered = deliver(path, payload, isQuick, ticket)
        }
        return read(delivered, answer, check)
    }

    /** An accept, sent once: a timed-out one may have opened the swap. */
    suspend fun accept(
        path: String,
        acceptance: SwapAcceptance,
    ): SwapAccepted {
        val payload = json.encodeToString(SwapAcceptance.serializer(), acceptance)
        return read(deliver(path, payload, isQuick = false), SwapAccepted.serializer()) {}
    }

    private suspend fun deliver(
        path: String,
        payload: String,
        isQuick: Boolean,
        ticket: String? = null,
    ): Answer =
        exchange {
            http.post(url(path)) {
                if (isQuick) quick()
                ticket?.let { header(TICKET_HEADER, it) }
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
        }

    private fun url(path: String) = baseUrl.toString().trimEnd('/') + path

    private fun HttpRequestBuilder.quick() =
        timeout {
            requestTimeoutMillis = QUICK_TIMEOUT.inWholeMilliseconds
            socketTimeoutMillis = QUICK_TIMEOUT.inWholeMilliseconds
        }

    private suspend fun exchange(request: suspend () -> HttpResponse): Answer =
        try {
            request().let {
                Answer(
                    it.status,
                    it.bodyAsText(),
                    it.headers[HttpHeaders.RetryAfter]?.let(::delaySeconds),
                )
            }
        } catch (e: IOException) {
            throw AtomicSwapHttpException.Unreachable(service, e)
        }

    // A body that doesn't read, or that [check] turns down, is the service's unreadable answer.
    private fun <T> read(
        answer: Answer,
        serializer: KSerializer<T>,
        check: (T) -> Unit,
    ): T {
        if (!answer.status.isSuccess()) throw refusal(answer)
        return try {
            json.decodeFromString(serializer, answer.body).also(check)
        } catch (e: IllegalArgumentException) {
            throw AtomicSwapHttpException.Unreadable(service, e)
        }
    }

    private fun refusal(answer: Answer): AtomicSwapHttpException.Refused {
        val error =
            try {
                json.decodeFromString(ServiceError.serializer(), answer.body)
            } catch (_: IllegalArgumentException) {
                null
            }
        val reason = error?.error ?: answer.body.take(ERROR_EXCERPT)
        val code = error?.code?.let(SwapErrorCode::named)
        val transactions = error?.transactions.orEmpty().mapNotNull { runCatching { TxHash.fromHex(it) }.getOrNull() }
        return AtomicSwapHttpException.Refused(
            service,
            answer.status.value,
            code,
            reason,
            transactions,
            answer.retryAfter,
        )
    }

    private class Answer(
        val status: HttpStatusCode,
        val body: String,
        val retryAfter: Duration?,
    )

    private companion object {
        const val ERROR_EXCERPT = 200

        /** zecswap-api's `TICKET_HEADER`, which every relayer request for a swap carries its ticket in. */
        const val TICKET_HEADER = "ZecSwap-Ticket"
        val QUICK_TIMEOUT = 20.seconds

        /** The longest `Retry-After` waited out in a post: one asking longer is an outage, not a queue. */
        val BUSY_WAIT = 30.seconds

        /** The most a post waits in all on `503`s asking it to come back, as zecswap-client's `send` does. */
        val BUSY_PATIENCE = 90.seconds
        val json =
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            }
    }
}

// RFC 9110's delay-seconds, as the swap services send `Retry-After`; an HTTP-date reads as no wait asked for.
private fun delaySeconds(value: String): Duration? =
    value
        .trim()
        .toLongOrNull()
        ?.takeIf { it >= 0 }
        ?.seconds

// The code stays a string here, so one this build doesn't know still leaves the message readable.
@Serializable
internal class ServiceError(
    val code: String? = null,
    val error: String? = null,
    val transactions: List<String>? = null,
)
