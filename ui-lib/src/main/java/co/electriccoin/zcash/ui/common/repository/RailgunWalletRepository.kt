// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package co.electriccoin.zcash.ui.common.repository

import co.electriccoin.zcash.spackle.Twig
import co.electriccoin.zcash.ui.common.atomicswap.AtomicSwapDeployments
import co.electriccoin.zcash.ui.common.provider.RailgunKeyProvider
import co.electriccoin.zcash.ui.common.provider.RailgunMnemonicProvider
import co.electriccoin.zcash.ui.common.security.AppLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import xyz.justzappit.railgun.RailgunAddress
import xyz.justzappit.railgun.RailgunBalances
import xyz.justzappit.railgun.RailgunBroadcaster
import xyz.justzappit.railgun.RailgunEvent
import xyz.justzappit.railgun.RailgunFees
import xyz.justzappit.railgun.RailgunMerkletree
import xyz.justzappit.railgun.RailgunNetwork
import xyz.justzappit.railgun.RailgunReceivedSend
import xyz.justzappit.railgun.RailgunRelayedProof
import xyz.justzappit.railgun.RailgunReverseCost
import xyz.justzappit.railgun.RailgunReverseCostRequest
import xyz.justzappit.railgun.RailgunReverseRequest
import xyz.justzappit.railgun.RailgunReverseTransaction
import xyz.justzappit.railgun.RailgunSession
import xyz.justzappit.railgun.RailgunTransfer
import xyz.justzappit.railgun.RailgunWallet
import java.math.BigInteger
import kotlin.time.Clock
import kotlin.time.Instant

/** The Railgun wallet of the Zapp seed's Railgun mnemonic, on the network of the build's swap deployment, if any. */
interface RailgunWalletRepository {
    val state: StateFlow<RailgunWalletState>

    /** Starts and opens what isn't yet, then syncs. */
    suspend fun sync(): RailgunSync

    /** The fees the engine last started with, without waiting on it; else once it starts. */
    suspend fun fees(): RailgunFees

    /** What [broadcaster] charges to send [transfer]. Nothing is proved. */
    suspend fun broadcasterFee(
        transfer: RailgunTransfer,
        broadcaster: RailgunBroadcaster
    ): BigInteger

    /** Proves [transfer] for [broadcaster] to send, paying it [fee]. Nothing is sent. */
    suspend fun prove(
        transfer: RailgunTransfer,
        broadcaster: RailgunBroadcaster,
        fee: BigInteger
    ): RailgunRelayedProof

    suspend fun reverseCost(request: RailgunReverseCostRequest): RailgunReverseCost

    suspend fun prepareReverse(request: RailgunReverseRequest): RailgunReverseTransaction

    /** Stops the engine and deletes what it stored, for a wallet about to be wiped. */
    suspend fun reset()

    /**
     * Zapp's lock changed to [lock]. The page follows it: the authentication gate up closes it at once, and a lock in
     * the background once it has lasted the gate's timeout, which drops the wallet's keys until the unlock.
     */
    fun onAppLock(lock: AppLock)
}

/** Balances as a sync of the wallet at [address] found them, with the private sends it received. */
data class RailgunSync(
    val address: RailgunAddress,
    val balances: RailgunBalances,
    val at: Instant,
    /** Null when the sync couldn't read the wallet's history. */
    val received: List<RailgunReceivedSend>? = null,
)

data class RailgunWalletState(
    val phase: Phase,
    val network: RailgunNetwork?,
    val address: RailgunAddress? = null,
    val fees: RailgunFees? = null,
    val sync: RailgunSync? = null,
    val utxoScan: RailgunEvent.Scan? = null,
    val txidScan: RailgunEvent.Scan? = null,
    val proof: RailgunEvent.Proof? = null,
    val error: String? = null,
    /** The running refresh's progress, from 0 to 1, as the page reports it. */
    val refreshProgress: Float? = null,
    /**
     * Railgun's transaction list is catching up after the last refresh, as on a first sync: until it has, the change
     * of the wallet's own sends stays pending.
     */
    val isListSyncing: Boolean = false,
    /** What the screening work runs now. */
    val screening: RailgunEvent.Screening? = null,
    /** The last rest of a sync that ended, so a refresh that joined it doesn't wait for it again. */
    val syncedRest: Int? = null,
) {
    enum class Phase { UNAVAILABLE, IDLE, STARTING, SYNCING, PROVING, READY, FAILED }
}

class RailgunWalletRepositoryImpl(
    railgunWallet: RailgunWallet,
    keyProvider: RailgunKeyProvider,
    private val mnemonicProvider: RailgunMnemonicProvider,
    deployments: AtomicSwapDeployments,
    scope: CoroutineScope,
) : RailgunWalletRepository {
    private val network = deployments.current?.railgunNetwork
    private val mutableState =
        MutableStateFlow(
            RailgunWalletState(
                phase = if (network == null) RailgunWalletState.Phase.UNAVAILABLE else RailgunWalletState.Phase.IDLE,
                network = network,
            )
        )
    override val state: StateFlow<RailgunWalletState> = mutableState.asStateFlow()
    private val engine =
        network?.let { RailgunEngine(railgunWallet, keyProvider, mnemonicProvider, it, mutableState, scope) }

    init {
        if (engine != null) {
            scope.launch {
                railgunWallet.events.collect { event ->
                    if (event is RailgunEvent.Log) {
                        Twig.debug { "Railgun: ${event.message}" }
                    } else {
                        mutableState.update { it.after(event) }
                    }
                }
            }
            // A wallet deleted and replaced in this process must not stay open in the engine.
            scope.launch { mnemonicProvider.walletChanges.drop(1).collect { engine.forget() } }
        }
    }

    override suspend fun sync(): RailgunSync = withSession { mutableState.syncWith(it) }

    override suspend fun fees(): RailgunFees = state.value.fees ?: withSession { it.fees }

    override suspend fun broadcasterFee(
        transfer: RailgunTransfer,
        broadcaster: RailgunBroadcaster
    ): BigInteger = withSession { it.broadcasterFee(transfer, broadcaster) }

    override suspend fun prove(
        transfer: RailgunTransfer,
        broadcaster: RailgunBroadcaster,
        fee: BigInteger
    ): RailgunRelayedProof =
        withSession { session ->
            mutableState.update { it.copy(phase = RailgunWalletState.Phase.PROVING, proof = null) }
            session.prove(transfer, broadcaster, fee).also {
                mutableState.update { it.copy(phase = RailgunWalletState.Phase.READY) }
            }
        }

    override suspend fun reverseCost(request: RailgunReverseCostRequest): RailgunReverseCost =
        withSession { it.reverseCost(request) }

    override suspend fun prepareReverse(request: RailgunReverseRequest): RailgunReverseTransaction =
        withSession {
            mutableState.syncWith(it)
            it.prepareReverse(request)
        }

    override suspend fun reset() {
        engine?.reset()
    }

    override fun onAppLock(lock: AppLock) {
        engine?.onAppLock(lock)
    }

    private suspend fun <T> withSession(block: suspend (RailgunSession) -> T): T {
        val engine = checkNotNull(engine) { "this build has no Railgun network" }
        return mutableState.reported { engine.withSession(block) }
    }
}

private suspend fun MutableStateFlow<RailgunWalletState>.syncWith(session: RailgunSession): RailgunSync {
    // The scan lines describe this sync only, not whatever scan finished last.
    update {
        it.copy(phase = RailgunWalletState.Phase.SYNCING, utxoScan = null, txidScan = null, refreshProgress = null)
    }
    val refreshed = session.refresh()
    val sync = RailgunSync(session.address, refreshed.balances, Clock.System.now(), refreshed.received)
    update {
        it.copy(
            phase = RailgunWalletState.Phase.READY,
            sync = sync,
            refreshProgress = null,
            // Its rest may have ended, and said so, before the refresh's answer came.
            isListSyncing = refreshed.isListSyncing && (refreshed.rest == null || refreshed.rest != it.syncedRest),
        )
    }
    return sync
}

/** Runs [block], showing its failure, the engine's start included, on the state before passing it on. */
private suspend fun <T> MutableStateFlow<RailgunWalletState>.reported(block: suspend () -> T): T {
    update { it.copy(error = null) }
    return runCatching { block() }
        .onFailure { e ->
            if (e is CancellationException) return@onFailure
            Twig.warn { "Railgun wallet failed: ${e.message}" }
            update { it.copy(phase = RailgunWalletState.Phase.FAILED, error = e.message ?: e::class.simpleName) }
        }.getOrThrow()
}

private fun RailgunWalletState.after(event: RailgunEvent): RailgunWalletState =
    when (event) {
        is RailgunEvent.Scan -> {
            if (event.tree == RailgunMerkletree.UTXO) copy(utxoScan = event) else copy(txidScan = event)
        }

        is RailgunEvent.Proof -> {
            copy(proof = event)
        }

        is RailgunEvent.Refresh -> {
            copy(refreshProgress = event.progress)
        }

        is RailgunEvent.Screening -> {
            copy(screening = event)
        }

        // The rest of a sync ended, and with it the transaction list's catch-up: its balances and sends are the newest.
        is RailgunEvent.Synced -> {
            copy(
                isListSyncing = false,
                syncedRest = event.rest,
                sync =
                    sync?.copy(
                        balances = event.balances,
                        at = Clock.System.now(),
                        received = event.received ?: sync.received,
                    ),
            )
        }

        is RailgunEvent.Log -> {
            this
        }
    }
