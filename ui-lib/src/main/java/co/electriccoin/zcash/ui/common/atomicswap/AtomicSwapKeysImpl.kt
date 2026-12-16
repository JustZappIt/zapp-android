// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package co.electriccoin.zcash.ui.common.atomicswap

import co.electriccoin.zcash.ui.common.provider.PersistableWalletProvider
import co.electriccoin.zcash.ui.common.provider.fingerprint
import co.electriccoin.zcash.ui.common.provider.railgunSeed
import co.electriccoin.zcash.ui.common.usecase.GetWalletSeedBytesUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.justzappit.atomicswap.AtomicSwap
import xyz.justzappit.atomicswap.AtomicSwapException
import xyz.justzappit.atomicswap.Deployment
import xyz.justzappit.atomicswap.RailgunSeed
import xyz.justzappit.atomicswap.SwapKey
import xyz.justzappit.evm.types.Address
import xyz.justzappit.evm.types.ChainId
import xyz.justzappit.offramp.atomicswap.AtomicSwapBlock
import xyz.justzappit.offramp.atomicswap.AtomicSwapBlockedException
import xyz.justzappit.offramp.atomicswap.AtomicSwapKeys
import xyz.justzappit.offramp.atomicswap.NoteCommitment
import xyz.justzappit.offramp.atomicswap.OpenFee
import xyz.justzappit.offramp.atomicswap.PayoutNote
import xyz.justzappit.offramp.atomicswap.SwapId
import xyz.justzappit.offramp.atomicswap.SwapShare
import xyz.justzappit.offramp.atomicswap.SwapZcashNetwork
import xyz.justzappit.offramp.atomicswap.UserAcceptance
import xyz.justzappit.offramp.p2p.Usdc6
import java.util.concurrent.ConcurrentHashMap
import xyz.justzappit.atomicswap.OpenFee as NativeOpenFee

/** A swap index's key, lent to a block and wiped after: all that signing and the joint accounts need of the seed. */
interface SwapKeyring {
    suspend fun <T> withKey(
        index: Int,
        block: (SwapKey) -> T
    ): T

    /** [block] with swap [index]'s key and the Railgun wallet's seed, BIP-85's child of the Zcash seed. */
    suspend fun <T> withRailgunKey(
        index: Int,
        block: (SwapKey, RailgunSeed) -> T
    ): T =
        withKey(index) { key ->
            val railgun = railgunSeed(key.seed)
            try {
                block(key, RailgunSeed(railgun))
            } finally {
                railgun.fill(0)
            }
        }
}

/**
 * The seed is read for each call and wiped after; only what a key shows anyone is kept, per wallet and index. Keys are
 * derived on the Zcash network of the pinned deployment, the one its maker takes deposits on, and a build that pins
 * none derives none.
 */
class AtomicSwapKeysImpl(
    private val getWalletSeedBytes: GetWalletSeedBytesUseCase,
    persistableWalletProvider: PersistableWalletProvider,
    private val deployments: AtomicSwapDeployments,
) : AtomicSwapKeys,
    SwapKeyring {
    private val shown = ShownKeysHolder(persistableWalletProvider)

    override suspend fun userShare(index: Int): SwapShare = public(index).share

    override suspend fun authAddress(index: Int): Address = public(index).address

    override suspend fun payoutNote(index: Int): PayoutNote =
        shown().notes.cached(index) {
            withRailgunKey(index) { key, railgun ->
                val note = AtomicSwap.payoutNote(key, railgun)
                PayoutNote(note.npk, note.encryptedBundle, note.shieldKey, NoteCommitment.of(note.commitment))
            }
        }

    override suspend fun accept(
        index: Int,
        chainId: ChainId,
        contract: Address,
        quoteId: ByteArray,
        makerShare: SwapShare,
        makerProof: ByteArray,
    ) = withRailgunKey(index) { key, railgun ->
        val acceptance =
            AtomicSwap.accept(key, railgun, domain(chainId, contract), quoteId, makerShare.bytes, makerProof)
        UserAcceptance(SwapShare.of(acceptance.userShare), acceptance.userProof, acceptance.viewingKeys)
    }

    override suspend fun depositAddress(
        index: Int,
        makerShare: SwapShare
    ): String =
        shown().depositAddresses.cached(index to makerShare) {
            withKey(index) { AtomicSwap.depositAccount(it, makerShare.bytes).address }
        }

    override suspend fun claimSecret(index: Int) = withKey(index) { AtomicSwap.claimSecret(it) }

    override suspend fun checkOpenFee(
        fee: OpenFee,
        maxZat: Long,
    ) {
        val network = checkNotNull(deployments.current) { "no swap deployment on this network" }.swap.zcashNetwork
        val mainnet = network == SwapZcashNetwork.MAINNET
        val native = NativeOpenFee(fee.zat, fee.address)
        try {
            withContext(Dispatchers.Default) { AtomicSwap.checkOpenFee(mainnet, native, maxZat) }
        } catch (e: AtomicSwapException) {
            throw AtomicSwapBlockedException(AtomicSwapBlock.OPEN_FEE_REFUSED, e.message.orEmpty(), e)
        }
    }

    override suspend fun signPayout(
        index: Int,
        chainId: ChainId,
        contract: Address,
        swapId: SwapId,
        relayer: Address,
        fee: Usdc6,
    ) = withKey(index) {
        AtomicSwap.signPayout(it, domain(chainId, contract), swapId.bytes, relayer.bytes, fee.micros)
    }

    override suspend fun <T> withKey(
        index: Int,
        block: (SwapKey) -> T
    ): T =
        withContext(Dispatchers.Default) {
            val network = checkNotNull(deployments.current) { "no swap deployment on this network" }.swap.zcashNetwork
            val seed = getWalletSeedBytes()
            try {
                block(SwapKey(seed, network == SwapZcashNetwork.MAINNET, index))
            } finally {
                seed.fill(0)
            }
        }

    private suspend fun public(index: Int): PublicKey =
        shown().keys.cached(index) {
            withKey(index) {
                PublicKey(SwapShare.of(AtomicSwap.userShare(it)), Address.fromBytes(AtomicSwap.authAddress(it)))
            }
        }

    private class PublicKey(
        val share: SwapShare,
        val address: Address,
    )

    // Kept for one wallet at a time: another wallet's indices are other keys.
    private class ShownKeysHolder(
        private val persistableWalletProvider: PersistableWalletProvider,
    ) {
        @Volatile
        private var shown: ShownKeys? = null

        suspend operator fun invoke(): ShownKeys {
            val wallet = persistableWalletProvider.requirePersistableWallet().fingerprint()
            return shown?.takeIf { it.wallet == wallet } ?: ShownKeys(wallet).also { shown = it }
        }
    }

    private class ShownKeys(
        val wallet: String
    ) {
        val keys = ConcurrentHashMap<Int, PublicKey>()
        val notes = ConcurrentHashMap<Int, PayoutNote>()
        val depositAddresses = ConcurrentHashMap<Pair<Int, SwapShare>, String>()
    }

    private companion object {
        suspend fun <K : Any, V : Any> ConcurrentHashMap<K, V>.cached(
            key: K,
            derive: suspend () -> V
        ): V = get(key) ?: derive().also { putIfAbsent(key, it) }
    }
}

/** The contract a signature is good for, as libzecswap names it. */
internal fun domain(
    chainId: ChainId,
    contract: Address
) = Deployment(chainId.value, contract.bytes)
