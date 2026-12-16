// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package co.electriccoin.zcash.ui.common.atomicswap

import co.electriccoin.zcash.ui.common.privateusd.RailgunSendsPin
import co.electriccoin.zcash.ui.common.privateusd.Sepolia
import io.ktor.http.Url
import xyz.justzappit.evm.types.Address
import xyz.justzappit.offramp.atomicswap.SwapDeployment
import xyz.justzappit.offramp.atomicswap.SwapWindows
import xyz.justzappit.offramp.atomicswap.SwapZcashNetwork
import xyz.justzappit.offramp.atomicswap.ZcashDepositTerms
import xyz.justzappit.offramp.deposits.DepositsPin
import xyz.justzappit.railgun.RailgunAddress
import xyz.justzappit.railgun.RailgunNetwork
import kotlin.time.Duration.Companion.minutes

object AtomicSwapTestnet {
    // The testnet maker counts a deposit after 2 confirmations: under 3 minutes on Zcash, with t0 45 minutes out and t1
    // an hour after it. It cancels a deposit not confirmed in full 5 minutes before t0. Records kept with the defaults
    // keep theirs. Opens, escrows and payouts count as mainnet's do, 2 blocks deep; the contracts before took them at
    // 2 confirmations, as their reverse records keep.
    private const val CONFIRMATIONS = 2

    // A deposit starts only with t0 at least 10 minutes away: the maker's 5 minutes before t0, and 5 to confirm.
    private const val MIN_SECONDS_TO_T0 = 10 * 60L

    // The relayer's own 0zk address, which a private send's fee note pays.
    private const val RELAYER_RAILGUN_ADDRESS =
        "0zk1qy25r4x4qjhtlfe0k9z22jy9psfm83j4k4fgvqs3pmv4he4ytefm8rv7j6fe3z53lltumh8amd66g2axaej92dmjk6mvnuveqtmm" +
            "wccdm593pft827p4xpwljug"

    /** The hosted testnet, on the windows contract that also pays out to accounts, which new conversions go to. */
    val deployment =
        AtomicSwapDeployment(
            swap =
                SwapDeployment(
                    makerUrl = Url("https://zecswap-testnet.pepeman931.workers.dev/maker"),
                    relayerUrl = Url("https://zecswap-testnet.pepeman931.workers.dev/relayer"),
                    rpcUrl = Sepolia.RPC_URL,
                    chainId = Sepolia.CHAIN_ID,
                    contract = Address.parse("0x62ce626c5a30528b8ee33145d491785082a6cf8a"),
                    token = Sepolia.TEST_USD,
                    railgunProxy = Sepolia.RAILGUN_PROXY,
                    maker = Address.parse("0x2bac02b5032e9092493814c705f156b49e288922"),
                    relayer = Address.parse("0xd9633572041886fa7584a2e12f36c8c7f1126412"),
                    zcashNetwork = SwapZcashNetwork.TESTNET,
                    zcashConfirmations = CONFIRMATIONS,
                    windows = SwapWindows(min = 30 * 60, late = 60 * 60),
                ),
            deposits = ZcashDepositTerms(MIN_SECONDS_TO_T0),
            railgunNetwork = RailgunNetwork.SEPOLIA,
            explorerTxUrl = Sepolia.EXPLORER_TX_URL,
            railscanTxUrl = Sepolia.RAILSCAN_TX_URL,
            screeningTime = 1.minutes,
            railgunSends =
                RailgunSendsPin(
                    chainId = Sepolia.CHAIN_ID,
                    railgunProxy = Sepolia.RAILGUN_PROXY,
                    railgunAddress = RailgunAddress(RELAYER_RAILGUN_ADDRESS),
                    feeToken = Sepolia.TEST_USD,
                ),
            makerDeadlines = MakerDeadlines(t0 = 45.minutes, t1 = 105.minutes),
            // Live since 2026-10-18 (zecSwap's deployments/sepolia-deposits.json), in the test dollar, which anyone may
            // mint; its fees go to the relayer's deposits account, not its payout one.
            usdcDeposits =
                DepositsPin(
                    chainId = Sepolia.CHAIN_ID,
                    contract = Address.parse("0x58324e9a866c9690aca08169d3c67630e84c9019"),
                    token = Sepolia.TEST_USD,
                    relayer = Address.parse("0xedc4c88a3f6ae8130a2c18babbabd8100cc1a446"),
                ),
        )

    /** The windows contract before it: what was begun on it is still taken to its end, and nothing new starts there. */
    val previous =
        deployment.copy(
            swap =
                deployment.swap.copy(
                    contract = Address.parse("0x459b0a69e0f736666b66a3ffe0fc17c11f05980d"),
                    escrowConfirmations = CONFIRMATIONS.toLong(),
                ),
        )

    /** The lock contract until 2026-10-21, and its test dollar: its conversions are history, never driven. */
    val retired =
        deployment.copy(
            swap =
                deployment.swap.copy(
                    contract = Address.parse("0xD75Efc6a157CC0A95f66962DA86DDf35d9F2617c"),
                    token = Sepolia.RETIRED_TEST_USD,
                    escrowConfirmations = CONFIRMATIONS.toLong(),
                    windows = null,
                ),
        )
}
