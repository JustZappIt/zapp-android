// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package co.electriccoin.zcash.ui.screen.privateusd

import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.common.atomicswap.AtomicSwapProblem
import co.electriccoin.zcash.ui.common.atomicswap.AtomicSwapStage
import co.electriccoin.zcash.ui.common.atomicswap.AtomicSwapState
import co.electriccoin.zcash.ui.common.privateusd.LocalCurrency
import co.electriccoin.zcash.ui.common.privateusd.PrivateUsdBalanceState
import co.electriccoin.zcash.ui.common.privateusd.PrivateUsdBalances
import co.electriccoin.zcash.ui.common.privateusd.PrivateUsdListSync
import co.electriccoin.zcash.ui.common.privateusd.PrivateUsdToken
import co.electriccoin.zcash.ui.common.privateusd.toDecimal
import co.electriccoin.zcash.ui.design.util.StringResource
import co.electriccoin.zcash.ui.design.util.asPrivacySensitive
import co.electriccoin.zcash.ui.design.util.stringRes
import co.electriccoin.zcash.ui.design.util.stringResByDateTime
import xyz.justzappit.offramp.atomicswap.SwapDirection
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.toJavaInstant

private const val MINUTES_PER_HOUR = 60

/** "about 5 min", "about 1 h" or "about 1 h 30 min". */
internal fun Duration.about(): StringResource {
    val minutes = inWholeMinutes.coerceAtLeast(1)
    val hours = (minutes / MINUTES_PER_HOUR).toInt()
    val past = (minutes % MINUTES_PER_HOUR).toInt()
    return when {
        hours == 0 -> stringRes(R.string.private_usd_about_minutes, past)
        past == 0 -> stringRes(R.string.private_usd_about_hours, hours)
        else -> stringRes(R.string.private_usd_about_hours_minutes, hours, past)
    }
}

internal fun AtomicSwapProblem.message(direction: SwapDirection): StringResource =
    stringRes(
        when (this) {
            AtomicSwapProblem.RELAYER_UNREACHABLE -> direction.unreachableRelayer
            AtomicSwapProblem.RELAYER_REFUSED -> R.string.convert_problem_relayer_refused
            AtomicSwapProblem.RELAYER_FEE -> R.string.convert_problem_relayer_fee
            AtomicSwapProblem.ETHEREUM_UNREACHABLE -> R.string.convert_problem_ethereum
            AtomicSwapProblem.RAILGUN_CLOSED -> R.string.convert_problem_railgun
            AtomicSwapProblem.CLAIM_WINDOW -> R.string.convert_problem_turn
            AtomicSwapProblem.RETIRED -> R.string.convert_problem_retired
            AtomicSwapProblem.ZCASH_WALLET -> R.string.convert_problem_wallet
            AtomicSwapProblem.DEPOSIT_UNPAYABLE -> R.string.convert_problem_unpayable
            AtomicSwapProblem.ZCASH_REJECTED -> R.string.convert_problem_rejected
            AtomicSwapProblem.MISMATCH -> R.string.convert_problem_mismatch
            AtomicSwapProblem.UNEXPECTED -> R.string.convert_problem_unexpected
        }
    )

// A reverse conversion's relayer sends the user's payment and any refund, never a claim.
private val SwapDirection.unreachableRelayer: Int
    get() =
        when (this) {
            SwapDirection.FORWARD -> R.string.convert_problem_relayer
            SwapDirection.REVERSE -> R.string.reverse_problem_relayer
        }

/** The stage under way, with the confirmation count while there is one. */
internal fun AtomicSwapState.stageDetail(confirmationsNeeded: Int?): StringResource {
    val stage = AtomicSwapStage.of(this)
    val seen = confirmations
    return if (stage == AtomicSwapStage.CONFIRMING && seen != null && confirmationsNeeded != null) {
        joinDetail(
            stringRes(stage.label),
            stringRes(R.string.convert_step_confirm_count, seen.coerceAtMost(confirmationsNeeded), confirmationsNeeded),
        )
    } else {
        stringRes(stage.label)
    }
}

/** Two parts of one line, the way every Private USD detail joins them. */
internal fun joinDetail(
    first: StringResource,
    second: StringResource
): StringResource = stringRes(R.string.private_usd_activity_detail, first, second)

/** When something happened, written the way the wallet's activity writes it. */
internal fun dateTime(at: Instant): StringResource =
    stringResByDateTime(ZonedDateTime.ofInstant(at.toJavaInstant(), ZoneId.systemDefault()), useFullFormat = false)

/** The balance at a glance, in [currency]. */
internal fun PrivateUsdBalances.headline(currency: LocalCurrency): StringResource = currency.format(spendable)

/** What shows in the balance's place before one is known: loading only while a refresh runs. */
internal fun PrivateUsdBalanceState.placeholder(): StringResource =
    stringRes(if (isRefreshing) R.string.private_usd_home_loading else R.string.private_usd_home_unknown)

internal val PrivateUsdBalanceState.isLoading: Boolean
    get() = balances == null && (!refreshFailed || isRefreshing)

/** What a first load says, with how far it has come once the engine reports it. */
internal val PrivateUsdBalanceState.firstLoad: StringResource
    get() =
        firstSyncPercent?.let { stringRes(R.string.private_usd_first_load_progress, it) }
            ?: stringRes(R.string.private_usd_first_load)

/** Railgun's transaction list catching up, with how far it has come once the page reports it. */
internal val PrivateUsdListSync.text: StringResource
    get() =
        percent?.let { stringRes(R.string.private_usd_list_sync_progress, it) }
            ?: stringRes(R.string.private_usd_list_sync)

/** What of [token] can be spent, in [currency], or what stands in for it until that's known. */
internal fun PrivateUsdBalanceState.availableText(
    token: PrivateUsdToken,
    currency: LocalCurrency
): StringResource =
    available(token)?.let { currency.format(it.toDecimal(token.decimals)).asPrivacySensitive() } ?: placeholder()

internal fun PrivateUsdBalances.arrivingTag(currency: LocalCurrency): StringResource? =
    arriving.takeIf { it.signum() > 0 }?.let { stringRes(R.string.private_usd_activity_in, currency.format(it)) }

/** The one line under a balance that needs saying, refused funds first. */
internal fun PrivateUsdBalances.detail(currency: LocalCurrency): StringResource? =
    when {
        isBlocked -> {
            stringRes(R.string.private_usd_home_blocked, currency.format(blocked).asPrivacySensitive())
        }

        arriving.signum() > 0 -> {
            stringRes(R.string.private_usd_home_arriving, currency.format(arriving).asPrivacySensitive())
        }

        else -> {
            null
        }
    }
