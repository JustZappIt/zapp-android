// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package xyz.justzappit.offramp.atomicswap

import io.ktor.http.HttpStatusCode
import xyz.justzappit.evm.util.hexToBytes

/**
 * A forward swap's accept: posted at once where the quote asks no open fee. Where it asks one, the fee is paid first,
 * once, and the accept posted once the fee is mined, again on `402 feeRequired` or no answer, never with a second
 * payment (zecSwap's `docs/open-fee.md`). The maker's answer opens the record with its deadlines and ticket.
 */
internal class AtomicSwapAccepts(
    private val deployment: SwapDeployment,
    private val maker: SwapMaker,
    private val keys: AtomicSwapKeys,
    private val zcash: AtomicSwapZcash,
    private val store: AtomicSwapStore,
    private val ending: AtomicSwapEnding,
    private val nowSeconds: () -> Long,
) {
    // When an accept turned away for now may go again, by swap index.
    private val acceptAfter = mutableMapOf<Int, Long>()

    /** What an accept the maker hasn't answered comes to now. */
    sealed interface Next {
        /** The maker took it: [record] as it opened, or as it ended where the answer names another swap. */
        class Accepted(
            val record: AtomicSwapRecord
        ) : Next

        class Step(
            val step: AtomicSwapStep
        ) : Next

        /** No answer to read the swap's deadlines from: only the chain says whether [record] opened. */
        class Unanswered(
            val record: AtomicSwapRecord
        ) : Next
    }

    /** What [quote] is accepted with, for swap [index]: throws unless the maker's proof of its share verifies. */
    suspend fun acceptance(
        index: Int,
        quote: SwapQuote,
    ): UserAcceptance =
        keys.accept(
            index,
            quote.chainId,
            deployment.contract,
            quote.quoteId.hexToBytes(),
            quote.makerShare,
            quote.makerProof.hexToBytes(),
        )

    /** [record], kept: accepted with [acceptance] now, or its open fee paid for the accept to follow once mined. */
    suspend fun accept(
        record: AtomicSwapRecord,
        acceptance: UserAcceptance,
    ): AtomicSwapRecord = record.quote.openFee?.let { pay(record, it) } ?: acceptNow(record, acceptance)

    /** Where [record]'s quote asks an open fee: the fee paid and resent, then the accept once it's mined. */
    suspend fun next(record: AtomicSwapRecord): Next {
        val fee = record.quote.openFee ?: return Next.Unanswered(record)
        val current = pay(record, fee)
        val mined = current.openFeePayment.transaction?.let { zcash.depositStatus(it) } is ZcashTransactionStatus.Mined
        return when {
            mined -> accepting(current)
            nowSeconds() <= current.quote.expiresAt -> Next.Step(AtomicSwapStep.Waiting(AtomicSwapWait.PAYING_OPEN_FEE))
            else -> Next.Step(ending.finish(current, AtomicSwapOutcome.NothingSent(current.unpaidCause)))
        }
    }

    private suspend fun acceptNow(
        record: AtomicSwapRecord,
        acceptance: UserAcceptance,
    ): AtomicSwapRecord {
        val accepted =
            try {
                maker.accept(record.quote.quoteId, record.swapId, acceptance.wire())
            } catch (e: AtomicSwapHttpException.Refused) {
                return ending.conclude(record, AtomicSwapOutcome.NothingSent(refusal(e) ?: throw e))
            }
        return opened(record, accepted)
    }

    /**
     * Pays [record]'s open fee once: built only while the quote leaves the time for it to be mined first, kept before
     * it's first sent, and sent again while it's unmined and the quote still leaves that time. A payment an
     * interruption cut short is found again in the wallet's history, and one that went and expired is never built
     * again: the swap then ends with the quote. The record as kept.
     */
    private suspend fun pay(
        record: AtomicSwapRecord,
        fee: OpenFee,
    ): AtomicSwapRecord {
        var current = record
        if (current.openFeePayment == SwapDeposit.Started) {
            zcash.findDeposit(fee.address)?.let {
                current = current.copy(openFeePayment = SwapDeposit.Kept(it)).also { kept -> store.save(kept) }
            }
        }
        keepSending(
            kept = current.openFeePayment.transaction,
            status = zcash::depositStatus,
            build = {
                if (current.openFeePayment == SwapDeposit.NotStarted && current.quote.isTimeToPay()) {
                    val prepared = zcash.prepareDeposit(fee.address, fee.zat, maxTotalZat = null)
                    current = current.copy(openFeePayment = SwapDeposit.Started).also { store.save(it) }
                    prepared.create()
                } else {
                    null
                }
            },
            keep = { kept ->
                val payment = kept?.let(SwapDeposit::Kept) ?: SwapDeposit.Started
                current = current.copy(openFeePayment = payment).also { store.save(it) }
            },
            // Building one can take a proof: one the quote no longer leaves the time for is never sent.
            send = { if (nowSeconds() < current.quote.expiresAt - OPEN_FEE_MARGIN_SECONDS) zcash.submit(it) },
        )
        return current
    }

    // A 5xx or no answer may have opened the swap: the same accept goes again, which answers with the same swap, and
    // the fee is never paid again. Past the quote's grace nothing answers it any more.
    private suspend fun accepting(record: AtomicSwapRecord): Next {
        val now = nowSeconds()
        return when {
            now > record.quote.expiresAt + OPEN_GRACE_SECONDS -> Next.Unanswered(record)
            now < (acceptAfter[record.index] ?: 0) -> OPENING
            else -> post(record, now)
        }
    }

    private suspend fun post(
        record: AtomicSwapRecord,
        now: Long,
    ): Next {
        val accepted =
            try {
                maker.accept(record.quote.quoteId, record.swapId, acceptance(record.index, record.quote).wire())
            } catch (e: AtomicSwapHttpException) {
                return turnedAway(record, now, e)
            }
        acceptAfter.remove(record.index)
        // The deposit's window counts from the maker's answer, which the fee kept waiting.
        return Next.Accepted(opened(record.copy(acceptedAt = nowSeconds()), accepted))
    }

    // A 402 feeRequired, a 5xx or no answer goes again after a wait; any other refusal ends the swap.
    private suspend fun turnedAway(
        record: AtomicSwapRecord,
        now: Long,
        e: AtomicSwapHttpException,
    ): Next {
        val refused = e as? AtomicSwapHttpException.Refused
        val asked =
            when {
                refused == null -> {
                    null
                }

                refused.code == SwapErrorCode.FEE_REQUIRED ||
                    refused.status >= HttpStatusCode.InternalServerError.value -> {
                    refused.retryAfter?.inWholeSeconds
                }

                else -> {
                    val cause = refusal(refused) ?: NothingSentCause.MAKER_REFUSED
                    return Next.Step(ending.finish(record, AtomicSwapOutcome.NothingSent(cause)))
                }
            }
        acceptAfter[record.index] = now + maxOf(asked ?: 0, ACCEPT_RETRY_SECONDS)
        return OPENING
    }

    // The maker picks the deadlines, the last of the terms checked on chain before anything is paid. Its ticket, kept
    // before any relayer request, goes with each of them.
    private suspend fun opened(
        record: AtomicSwapRecord,
        accepted: SwapAccepted,
    ): AtomicSwapRecord {
        val opened =
            record
                .copy(t0 = accepted.t0, t1 = accepted.t1, ticket = accepted.ticketFor(record.swapId))
                .also { store.save(it) }
        // A late window other than the contract's, which the deployment pins, is another deployment's word.
        val late = deployment.windows?.late
        return if (accepted.swapId == record.swapId && (accepted.lateWindow ?: late) == late) {
            opened
        } else {
            ending.conclude(opened, AtomicSwapOutcome.NothingSent(NothingSentCause.MISMATCH))
        }
    }

    // The quote leaves the time to mine a payment built now, and the wallet is caught up: one catching up would see
    // the fee mined late, accept late if at all, and deposit late.
    private suspend fun SwapQuote.isTimeToPay() =
        nowSeconds() <= expiresAt - OPEN_FEE_MIN_LIFE_SECONDS && zcash.scanLag() <= OPEN_FEE_MAX_SCAN_LAG_BLOCKS

    private companion object {
        val OPENING = Next.Step(AtomicSwapStep.Waiting(AtomicSwapWait.OPENING))

        // A fee never paid ends the swap as a quote run out; one paid and never mined, as a fee left unconfirmed.
        val AtomicSwapRecord.unpaidCause: NothingSentCause
            get() =
                if (openFeePayment == SwapDeposit.NotStarted) {
                    NothingSentCause.QUOTE_EXPIRED
                } else {
                    NothingSentCause.OPEN_FEE_UNCONFIRMED
                }
    }
}

// These come before the maker opens anything; a 500 or no answer may follow an open.
private fun refusal(refused: AtomicSwapHttpException.Refused): NothingSentCause? =
    when (refused.code) {
        SwapErrorCode.REJECTED,
        SwapErrorCode.INVALID_REQUEST,
        SwapErrorCode.NOT_FOUND,
        SwapErrorCode.METHOD_NOT_ALLOWED -> NothingSentCause.MAKER_REFUSED

        SwapErrorCode.UNKNOWN_QUOTE -> NothingSentCause.QUOTE_EXPIRED

        SwapErrorCode.UNAVAILABLE, SwapErrorCode.WATCHTOWER_UNAVAILABLE -> NothingSentCause.MAKER_UNAVAILABLE

        SwapErrorCode.UNKNOWN_SWAP, SwapErrorCode.INTERNAL -> null

        // A maker asking a fee its quote didn't name: nothing this accept can pay.
        SwapErrorCode.FEE_REQUIRED -> NothingSentCause.MAKER_REFUSED

        // A relayer's answers to a Railgun send or a deposit, which no maker gives: read as a code this build
        // doesn't know.
        SwapErrorCode.ALREADY_SPENT, SwapErrorCode.CONFLICT, null -> refusal(refused.status)
    }

private fun refusal(status: Int): NothingSentCause? =
    when (status) {
        HttpStatusCode.BadRequest.value -> NothingSentCause.MAKER_REFUSED
        HttpStatusCode.NotFound.value -> NothingSentCause.QUOTE_EXPIRED
        HttpStatusCode.ServiceUnavailable.value -> NothingSentCause.MAKER_UNAVAILABLE
        else -> null
    }

/** A kept open fee is sent again only while the quote leaves this long to mine it, as zecSwap's wallets do. */
const val OPEN_FEE_MARGIN_SECONDS = 60L

/** An open fee starts to be paid only with this much of the quote left, as Veylor's: building one takes a proof. */
const val OPEN_FEE_MIN_LIFE_SECONDS = 180L

/** How long a fee quote is offered before its [OPEN_FEE_MIN_LIFE_SECONDS]: the time from a tap to the payment. */
const val OPEN_FEE_OFFER_MARGIN_SECONDS = 20L

/** The most life a fee quote may have: one that lives longer says this device's clock or the maker is wrong. */
const val OPEN_FEE_MAX_LIFE_SECONDS = 30 * 60L

/** How far the wallet's scan may trail the chain's tip for an open fee to be paid. */
const val OPEN_FEE_MAX_SCAN_LAG_BLOCKS = 3L

/** The most open fee the app pays, as zecSwap's command-line wallet allows by default: 0.005 ZEC. */
const val MAX_OPEN_FEE_ZAT = 500_000L

// Between accepts the maker turned away for now, at least: a gateway lets each caller only a few a minute.
private const val ACCEPT_RETRY_SECONDS = 12L
