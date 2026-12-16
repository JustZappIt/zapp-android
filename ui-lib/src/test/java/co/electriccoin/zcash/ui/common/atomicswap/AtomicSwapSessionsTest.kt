// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package co.electriccoin.zcash.ui.common.atomicswap

import co.electriccoin.zcash.ui.common.privateusd.PrivateUsdTokens
import co.electriccoin.zcash.ui.common.privateusd.Sepolia
import co.electriccoin.zcash.ui.common.privateusd.privateUsdToken
import co.electriccoin.zcash.ui.screen.privateusd.toUsd
import io.ktor.http.Url
import kotlinx.serialization.json.Json
import org.junit.Test
import xyz.justzappit.evm.types.Address
import xyz.justzappit.offramp.atomicswap.AtomicSwapRecord
import xyz.justzappit.offramp.atomicswap.SwapDeployment
import xyz.justzappit.offramp.atomicswap.SwapTokenIssuer
import xyz.justzappit.offramp.atomicswap.SwapWindows
import xyz.justzappit.offramp.atomicswap.SwapZcashNetwork
import xyz.justzappit.offramp.atomicswap.retired
import xyz.justzappit.railgun.RailgunNetwork
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AtomicSwapSessionsTest {
    @Test
    fun pendingSwapsKeepTheirContractAndServices() {
        for (deployment in DEPLOYMENTS) {
            assertEquals(deployment, AtomicSwapSessions.deploymentFor(record(deployment)))
        }
    }

    @Test
    fun `each deployment takes quotes from its own maker and pays through its own relayer only`() {
        val testnet = AtomicSwapTestnet.deployment.swap
        assertEquals(Address.parse("0x2bac02b5032e9092493814c705f156b49e288922"), testnet.maker)
        assertEquals(Address.parse("0xd9633572041886fa7584a2e12f36c8c7f1126412"), testnet.relayer)
        val mainnet = AtomicSwapMainnet.deployment.swap
        assertEquals(Address.parse("0x4370eeaa6becf1daef21deeb0379eb7f6caef7ef"), mainnet.maker)
        assertEquals(Address.parse("0xcbcb5f57c79c88a0e4bb450289de2088958a017f"), mainnet.relayer)
    }

    @Test
    fun `new conversions go to the windows contracts and their windows as zecswap deployed them`() {
        val testnet = AtomicSwapTestnet.deployment.swap
        assertEquals(Address.parse("0x62ce626c5a30528b8ee33145d491785082a6cf8a"), testnet.contract)
        assertEquals(SwapWindows(min = 1_800, late = 3_600), testnet.windows)
        assertEquals(Address.parse("0x64c4a5cb09fe0b706d4cf24dc0a45fff275d727c"), testnet.token)
        val mainnet = AtomicSwapMainnet.deployment.swap
        assertEquals(Address.parse("0x5c02d1b77993ff53d65fe55e181957f2f9aa2a55"), mainnet.contract)
        assertEquals(SwapWindows(min = 3_600, late = 86_400), mainnet.windows)
        for (deployment in DEPLOYMENTS.filterNot { it.swap.retired }) {
            assertFalse(deployment.swap.retired)
            assertEquals(deployment.swap.token, deployment.privateUsdToken.address)
        }
    }

    @Test
    fun `the windows contracts the makers left stay known, and what began on them is still driven`() {
        assertEquals(
            Address.parse("0x459b0a69e0f736666b66a3ffe0fc17c11f05980d"),
            AtomicSwapTestnet.previous.swap.contract,
        )
        assertEquals(
            Address.parse("0xeB3A00bcB6c9fF626fE57a5dBbDCf01730e7898f"),
            AtomicSwapMainnet.previous.swap.contract,
        )
        for (previous in listOf(AtomicSwapTestnet.previous, AtomicSwapMainnet.previous)) {
            assertEquals(previous, AtomicSwapSessions.deploymentFor(record(previous)))
        }
    }

    @Test
    fun `the lock contracts users swapped on stay known, retired, with the token they settled in`() {
        val testnet = AtomicSwapTestnet.retired.swap
        assertEquals(Address.parse("0xD75Efc6a157CC0A95f66962DA86DDf35d9F2617c"), testnet.contract)
        assertEquals(Sepolia.RETIRED_TEST_USD, testnet.token)
        val mainnet = AtomicSwapMainnet.retired.swap
        assertEquals(Address.parse("0x4708D7d36992b7e33Ad97a1ab0A31c3ac6C4fe6D"), mainnet.contract)
        assertTrue(testnet.retired && mainnet.retired)
        // The old test dollar still shows by name, but no longer counts as a dollar.
        assertFalse(checkNotNull(PrivateUsdTokens.find(RailgunNetwork.SEPOLIA, Sepolia.RETIRED_TEST_USD)).isDollar)
    }

    @Test
    fun `a build checks swap indices against the contracts on its own zcash network, retired ones included`() {
        assertEquals(
            listOf(AtomicSwapTestnet.deployment, AtomicSwapTestnet.previous, AtomicSwapTestnet.retired),
            AtomicSwapSessions.indexedOn(SwapZcashNetwork.TESTNET),
        )
        assertEquals(
            listOf(AtomicSwapMainnet.deployment, AtomicSwapMainnet.previous, AtomicSwapMainnet.retired),
            AtomicSwapSessions.indexedOn(SwapZcashNetwork.MAINNET),
        )
        assertEquals(emptyList(), AtomicSwapSessions.indexedOn(null))
    }

    @Test
    fun unknownDeploymentsAreNeverMappedToTheCurrentContract() {
        val old = record(AtomicSwapTestnet.deployment)
        val elsewhere = old.copy(quote = old.quote.copy(contract = Address.parse("0x" + "01".repeat(20))))
        assertFailsWith<IllegalStateException> { AtomicSwapSessions.deploymentFor(elsewhere) }
        // The retired contract with the new token, or the new one with the old token, is neither.
        val mixed = old.copy(quote = old.quote.copy(token = Sepolia.RETIRED_TEST_USD))
        assertFailsWith<IllegalStateException> { AtomicSwapSessions.deploymentFor(mixed) }
    }

    @Test
    fun `the hosted testnet is written with its windows, and records kept before read as they were`() {
        val current = AtomicSwapTestnet.deployment.swap
        assertEquals(current(), storeJson.encodeToString(SwapDeployment.serializer(), current))
        assertEquals(
            current.copy(tokenIssuer = TESTNET_ISSUER),
            storeJson.decodeFromString(SwapDeployment.serializer(), current(TESTNET_ISSUER)),
        )
        assertEquals(
            current.copy(
                contract = Address.parse("0xbd9a37f47a988aefc4d80395727f41feb698e225"),
                token = Sepolia.RETIRED_TEST_USD,
                escrowConfirmations = 3,
                zcashConfirmations = 3,
                windows = null,
            ),
            storeJson.decodeFromString(SwapDeployment.serializer(), KEPT),
        )
    }

    @Test
    fun `the retired testnet reads as its records kept it`() {
        val retired = AtomicSwapTestnet.retired.swap
        assertEquals(retiredJson(), storeJson.encodeToString(SwapDeployment.serializer(), retired))
        assertEquals(
            retired.copy(tokenIssuer = TESTNET_ISSUER),
            storeJson.decodeFromString(SwapDeployment.serializer(), retiredJson(TESTNET_ISSUER)),
        )
    }

    @Test
    fun `the hosted mainnet is written with its network, confirmations and windows`() {
        val mainnet = AtomicSwapMainnet.deployment.swap
        assertEquals(mainnet(), storeJson.encodeToString(SwapDeployment.serializer(), mainnet))
        assertEquals(
            mainnet.copy(tokenIssuer = MAINNET_ISSUER),
            storeJson.decodeFromString(SwapDeployment.serializer(), mainnet(MAINNET_ISSUER)),
        )
    }

    @Test
    fun `a record the mainnet beta kept reads as the retired mainnet deployment`() {
        val retired = AtomicSwapMainnet.retired.swap
        assertEquals(
            retired.copy(tokenIssuer = MAINNET_ISSUER),
            storeJson.decodeFromString(SwapDeployment.serializer(), beta(MAINNET_ISSUER)),
        )
        assertEquals(beta(), storeJson.encodeToString(SwapDeployment.serializer(), retired))
    }

    private fun record(deployment: AtomicSwapDeployment): AtomicSwapRecord {
        val swap = deployment.swap
        val record = toUsd(index = 0, at = 1, outcome = null)
        val quote = record.quote.copy(chainId = swap.chainId, contract = swap.contract, token = swap.token)
        return record.copy(quote = quote)
    }

    private companion object {
        val DEPLOYMENTS =
            listOf(
                AtomicSwapTestnet.deployment,
                AtomicSwapTestnet.previous,
                AtomicSwapTestnet.retired,
                AtomicSwapMainnet.deployment,
                AtomicSwapMainnet.previous,
                AtomicSwapMainnet.retired,
            )
        val storeJson = Json { explicitNulls = false }
        const val KEPT =
            """{"makerUrl":"https://zecswap-testnet.pepeman931.workers.dev/maker",""" +
                """"relayerUrl":"https://zecswap-testnet.pepeman931.workers.dev/relayer",""" +
                """"rpcUrl":"https://ethereum-sepolia-rpc.publicnode.com","chainId":11155111,""" +
                """"contract":"0xbd9a37f47a988aefc4d80395727f41feb698e225",""" +
                """"token":"0x5764d0044bef5aa839e0ddafe2073421101b9ed8",""" +
                """"railgun":"0xecfcf3b4ec647c4ca6d49108b311b7a7c9543fea",""" +
                """"maker":"0x2bac02b5032e9092493814c705f156b49e288922",""" +
                """"relayer":"0xd9633572041886fa7584a2e12f36c8c7f1126412"}"""

        // Reverse records kept while the makers took tokens name their issuer; nothing written since does.
        val TESTNET_ISSUER =
            SwapTokenIssuer(
                Url("https://zecswap-testnet.pepeman931.workers.dev/issuer"),
                "zecswap-testnet-issuer",
                "token-key",
                "return-key",
            )
        val MAINNET_ISSUER =
            SwapTokenIssuer(
                Url("https://zecswap-mainnet.pepeman931.workers.dev/issuer"),
                "zecswap-mainnet-issuer",
                "token-key",
                "return-key",
            )

        fun issuerJson(issuer: SwapTokenIssuer?) =
            issuer
                ?.let {
                    ""","tokenIssuer":{"url":"${it.url}","name":"${it.name}",""" +
                        """"tokenKey":"${it.tokenKey}","returnKey":"${it.returnKey}"}"""
                }.orEmpty()

        // The testnet lock contract's deployment as reverse records kept it.
        fun retiredJson(issuer: SwapTokenIssuer? = null) =
            KEPT
                .replace("0xbd9a37f47a988aefc4d80395727f41feb698e225", "0xd75efc6a157cc0a95f66962da86ddf35d9f2617c")
                .removeSuffix("}") + ""","confirmations":2,"zcashConfirmations":2""" + issuerJson(issuer) + "}"

        fun current(issuer: SwapTokenIssuer? = null) =
            retiredJson(issuer)
                .replace("0xd75efc6a157cc0a95f66962da86ddf35d9f2617c", "0x62ce626c5a30528b8ee33145d491785082a6cf8a")
                .replace(""""confirmations":2,""", "")
                .replace("0x5764d0044bef5aa839e0ddafe2073421101b9ed8", "0x64c4a5cb09fe0b706d4cf24dc0a45fff275d727c")
                .removeSuffix("}") + ""","windows":{"min":1800,"late":3600}}"""

        // Its escrows take the default 3 confirmations, so none are written.
        fun beta(issuer: SwapTokenIssuer? = null) =
            """{"makerUrl":"https://zecswap-mainnet.pepeman931.workers.dev/maker",""" +
                """"relayerUrl":"https://zecswap-mainnet.pepeman931.workers.dev/relayer",""" +
                """"rpcUrl":"https://ethereum-rpc.publicnode.com","chainId":1,""" +
                """"contract":"0x4708d7d36992b7e33ad97a1ab0a31c3ac6c4fe6d",""" +
                """"token":"0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48",""" +
                """"railgun":"0xfa7093cdd9ee6932b4eb2c9e1cde7ce00b1fa4b9",""" +
                """"maker":"0x4370eeaa6becf1daef21deeb0379eb7f6caef7ef",""" +
                """"relayer":"0xcbcb5f57c79c88a0e4bb450289de2088958a017f",""" +
                """"zcashNetwork":"mainnet","zcashConfirmations":2""" + issuerJson(issuer) + "}"

        fun mainnet(issuer: SwapTokenIssuer? = null) =
            beta(issuer)
                .replace("0x4708d7d36992b7e33ad97a1ab0a31c3ac6c4fe6d", "0x5c02d1b77993ff53d65fe55e181957f2f9aa2a55")
                .removeSuffix("}") + ""","windows":{"min":3600,"late":86400}}"""
    }
}
