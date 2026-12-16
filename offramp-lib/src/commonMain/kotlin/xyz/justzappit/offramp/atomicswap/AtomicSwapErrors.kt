// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package xyz.justzappit.offramp.atomicswap

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import xyz.justzappit.evm.types.TxHash
import kotlin.time.Duration

enum class AtomicSwapService { MAKER, RELAYER }

/** A maker's or relayer's failure: no answer, an answer that doesn't read, or a refusal. */
sealed class AtomicSwapHttpException(
    val service: AtomicSwapService,
    message: String,
    cause: Throwable?,
) : Exception(message, cause) {
    class Unreachable(
        service: AtomicSwapService,
        cause: Throwable,
    ) : AtomicSwapHttpException(service, "${service.label} is unreachable: ${cause.message}", cause)

    class Unreadable(
        service: AtomicSwapService,
        cause: Throwable,
    ) : AtomicSwapHttpException(service, "${service.label} sent an unreadable answer: ${cause.message}", cause)

    /** [code] is null when the service didn't send one this build knows. */
    class Refused(
        service: AtomicSwapService,
        val status: Int,
        val code: SwapErrorCode?,
        reason: String,
        /** Transactions the refusal names, such as the relayer's own that already spend a send's notes. */
        val transactions: List<TxHash> = emptyList(),
        /** How long the service asked to wait before the same request goes again, where its `Retry-After` said. */
        val retryAfter: Duration? = null,
    ) : AtomicSwapHttpException(service, "${service.label} answered $status: $reason", null)
}

@Serializable
enum class SwapErrorCode {
    @SerialName("invalidRequest")
    INVALID_REQUEST,

    @SerialName("rejected")
    REJECTED,

    @SerialName("unknownQuote")
    UNKNOWN_QUOTE,

    @SerialName("unknownSwap")
    UNKNOWN_SWAP,

    @SerialName("unavailable")
    UNAVAILABLE,

    @SerialName("watchtowerUnavailable")
    WATCHTOWER_UNAVAILABLE,

    @SerialName("internal")
    INTERNAL,

    @SerialName("notFound")
    NOT_FOUND,

    @SerialName("methodNotAllowed")
    METHOD_NOT_ALLOWED,

    /** A note the transaction spends is spent on chain, or a transaction the relayer already sent spends it. */
    @SerialName("alreadySpent")
    ALREADY_SPENT,

    /** The maker hasn't seen the quote's open fee in a mined transaction yet: the accept goes again later. */
    @SerialName("feeRequired")
    FEE_REQUIRED,

    /**
     * A deposit's authorization is used, or another deposit of the same address is on its way: the answer names the
     * relayer's own transactions that do it, or none where it doesn't know one.
     */
    @SerialName("conflict")
    CONFLICT;

    companion object {
        /** The code a service named, or null for one this build doesn't know. */
        fun named(name: String): SwapErrorCode? =
            entries.getOrNull(serializer().descriptor.getElementIndex(name))
    }
}

/** A step that can't go ahead now; running it again later may. */
class AtomicSwapBlockedException(
    val reason: AtomicSwapBlock,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

enum class AtomicSwapBlock {
    SWAP_UNDER_WAY,
    QUOTE_EXPIRED,
    WRONG_DEPLOYMENT,
    RELAYER_FEE,
    RAILGUN_CLOSED,

    /**
     * The claim's window, judged again on a fresh read just before the share would go, no longer lets it: nothing is
     * revealed, and the next step reads the swap again.
     */
    CLAIM_WINDOW_SHUT,

    /** A conversion on a retired lock contract, whose rules this build doesn't follow: it is history, never driven. */
    RETIRED_CONTRACT,
    CHAIN_LAGGING,
    UNDER_WAY_ON_CHAIN,

    /** The chain's node sent an answer too short to read. */
    CHAIN_UNREADABLE,

    /** What the maker or the chain shows isn't what this swap agreed to. */
    MISMATCH,

    /** A deadline this step needs has passed, or leaves too little time. */
    DEADLINE_PASSED,

    /** The maker's ZEC isn't all spendable in the joint account yet. */
    DEPOSIT_UNCONFIRMED,

    /** Funding would now take more from the private balance than the review showed. */
    FUNDING_COST_CHANGED,

    /** This deployment has no supported gas sponsorship for new reverse funding. */
    FUNDING_UNAVAILABLE,

    /** The wallet can't pay the deposit in one transaction within what the user authorized. */
    DEPOSIT_UNPAYABLE,

    /** The Zcash wallet doesn't know the chain's height or can't sync now. */
    ZCASH_UNAVAILABLE,

    /** The Zcash network refused a kept transaction: it's sent again until it's mined or expires. */
    ZCASH_REJECTED,

    /** Every index looked at in one go was already used on a known contract; the next look goes on from there. */
    INDICES_IN_USE,

    /** The maker takes no more conversions for now: one started later may go ahead. */
    MAKER_BUSY,

    /** More than a quote can name: a maker counts the amount in `u32` token base units. */
    AMOUNT_UNQUOTABLE,

    /** The maker asks an open fee over what the app pays, or to an address it doesn't pay one to. */
    OPEN_FEE_REFUSED,

    /** Less or more than the makers convert in one swap, [SWAP_SIZES]. */
    AMOUNT_OUT_OF_RANGE,
}

internal val AtomicSwapService.label get() = name.lowercase()
