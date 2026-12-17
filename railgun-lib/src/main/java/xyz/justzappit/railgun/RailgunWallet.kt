// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package xyz.justzappit.railgun

import android.content.Context
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import xyz.justzappit.evm.util.toHex
import java.math.BigInteger
import kotlin.time.Instant

/** Railgun's wallet SDK in a hidden WebView, one engine and wallet per page; `debug` makes the page inspectable. */
class RailgunWallet(
    context: Context,
    private val debug: Boolean = false,
) {
    private val host = RailgunWebViewHost(context.applicationContext, debug)

    @Volatile
    private var opened: RailgunSession? = null

    val events: SharedFlow<RailgunEvent> get() = host.events

    /** The wallet [open] opened, until its page closes or its renderer dies. */
    val session: RailgunSession? get() = opened?.takeIf { it.isOpen }

    /**
     * Starts the engine on a fresh page and opens [mnemonic]'s wallet; the page closes if any step fails. A wallet
     * the page makes for the first time skips the notes from before [createdAt], when this device made its seed; a
     * restored seed has none. [archive] reads long catch-ups from Anon's archive where the network has one.
     */
    suspend fun open(
        network: RailgunNetwork,
        encryptionKey: ByteArray,
        mnemonic: CharArray,
        createdAt: Instant? = null,
        archive: Boolean = false,
    ): RailgunSession {
        require(encryptionKey.size == ENCRYPTION_KEY_BYTES) { "the key must be $ENCRYPTION_KEY_BYTES bytes" }
        opened = null
        val page = host.load()
        var session: RailgunSession? = null
        try {
            val started =
                page.request(
                    RailgunMethod.START,
                    StartParams(network, network.rpcUrls, listOf(RailgunEndpoints.POI_NODE_URL), debug, archive),
                    StartParams.serializer(),
                    StartResult.serializer(),
                )
            val wallet =
                page.request(
                    RailgunMethod.OPEN_WALLET,
                    OpenWalletParams(encryptionKey.toHex(), mnemonic.concatToString(), createdAt?.epochSeconds),
                    OpenWalletParams.serializer(),
                    OpenWalletResult.serializer(),
                )
            session = RailgunSession(page, network, wallet.address, started.fees)
            opened = session
            return session
        } finally {
            if (session == null) withContext(NonCancellable) { page.close() }
        }
    }

    suspend fun close() {
        opened = null
        // Cancelled halfway, the page would stay open with nothing left to say it's there.
        withContext(NonCancellable) { host.close() }
    }

    /** Closes the page and deletes everything it stored, wallets included. */
    suspend fun wipe() {
        opened = null
        host.wipe()
    }

    private companion object {
        const val ENCRYPTION_KEY_BYTES = 32
    }
}

/** One page's engine and wallet. Every call throws [RailgunException.Disconnected] once the page is gone. */
class RailgunSession internal constructor(
    internal val page: RailgunPage,
    val network: RailgunNetwork,
    val address: RailgunAddress,
    val fees: RailgunFees,
) {
    val isOpen: Boolean get() = page.isOpen

    /**
     * Scans the notes to the chain's tip, asks the screening nodes about new ones, and returns the balances and the
     * private sends the wallet received. The rest of the sync runs on in the page, and ends with [RailgunEvent.Synced].
     */
    suspend fun refresh(): RailgunRefresh {
        val result = page.request(RailgunMethod.REFRESH, EMPTY, RefreshResult.serializer())
        return RailgunRefresh(
            balances = result.balances.toBalances(),
            received = result.received?.let(::receivedSends),
            isListSyncing = result.syncing,
            isScreeningFailed = result.screening == SCREENING_FAILED,
            rest = result.rest,
        )
    }

    /** What [broadcaster] charges to send [transfer], from the SDK's estimate of its gas; nothing is proved. */
    suspend fun broadcasterFee(
        transfer: RailgunTransfer,
        broadcaster: RailgunBroadcaster,
    ): BigInteger =
        page
            .request(
                RailgunMethod.BROADCASTER_FEE,
                BroadcasterFeeParams(transfer.to, transfer.token, transfer.amount, BroadcasterParams(broadcaster)),
                BroadcasterFeeParams.serializer(),
                BroadcasterFeeResult.serializer(),
            ).fee

    /** Proves [transfer] for [broadcaster] to send, with a fee note of [fee] first; nothing is sent. */
    suspend fun prove(
        transfer: RailgunTransfer,
        broadcaster: RailgunBroadcaster,
        fee: BigInteger,
    ): RailgunRelayedProof {
        val params = BroadcasterParams(broadcaster)
        val proved =
            when (val to = transfer.to) {
                is RailgunDestination.Private -> {
                    page.request(
                        RailgunMethod.TRANSFER,
                        TransferParams(to.address, transfer.token, transfer.amount, fee, params),
                        TransferParams.serializer(),
                        RelayedResult.serializer(),
                    )
                }

                is RailgunDestination.Public -> {
                    page.request(
                        RailgunMethod.UNSHIELD,
                        UnshieldParams(to.address, transfer.token, transfer.amount, fee, params),
                        UnshieldParams.serializer(),
                        RelayedResult.serializer(),
                    )
                }
            }
        val isForBroadcaster =
            proved.chainId == broadcaster.chainId && proved.to == broadcaster.railgunProxy && proved.value.signum() == 0
        val spendsNotes = proved.spends.isNotEmpty() && proved.spends.all { it.nullifiers.isNotEmpty() }
        if (!isForBroadcaster || !spendsNotes) {
            throw RailgunException.Protocol("the page's transaction isn't a transact call for the broadcaster")
        }
        val request = RailgunRelayRequest(proved.chainId, proved.to, proved.data, proved.value)
        return RailgunRelayedProof(request, proved.spends)
    }

    suspend fun reverseCost(request: RailgunReverseCostRequest): RailgunReverseCost =
        page.request(
            RailgunMethod.REVERSE_COST,
            request,
            RailgunReverseCostRequest.serializer(),
            RailgunReverseCost.serializer(),
        )

    suspend fun prepareReverse(request: RailgunReverseRequest): RailgunReverseTransaction =
        page
            .request(
                RailgunMethod.PREPARE_REVERSE,
                request,
                RailgunReverseRequest.serializer(),
                RailgunReverseTransaction.serializer(),
            ).also {
                require(it.to == request.relayAdapt && it.value.signum() == 0) { "unexpected funding destination" }
            }

    internal companion object {
        val EMPTY = JsonObject(emptyMap())
    }
}

internal fun SyncedData.toEvent() =
    RailgunEvent.Synced(rest, balances.toBalances(), received?.let(::receivedSends), screening == SCREENING_FAILED)

private const val SCREENING_FAILED = "failed"

// A bucket this build doesn't know is left out.
private fun Map<String, List<WireTokenAmount>>.toBalances() =
    RailgunBalances(
        mapNotNull { (name, amounts) ->
            RailgunBalanceBucket.entries.firstOrNull { it.wireName == name }?.let { bucket ->
                bucket to amounts.map { RailgunTokenAmount(it.token, it.amount) }
            }
        }.toMap()
    )

// A history the page couldn't read is null; an entry this build can't read is left out, never failing the balances.
private fun receivedSends(history: JsonElement): List<RailgunReceivedSend>? =
    (history as? JsonArray)?.mapNotNull { entry ->
        try {
            RailgunProtocol.json.decodeFromJsonElement(WireReceivedSend.serializer(), entry).toReceivedSend()
        } catch (ignored: IllegalArgumentException) {
            null
        }
    }

internal suspend fun <R> RailgunPage.request(
    method: RailgunMethod,
    params: JsonElement,
    result: DeserializationStrategy<R>,
): R =
    call(method, params).let {
        try {
            RailgunProtocol.json.decodeFromJsonElement(result, it)
        } catch (e: IllegalArgumentException) {
            throw RailgunException.Protocol("the page's result is unreadable", e)
        }
    }

internal suspend fun <P, R> RailgunPage.request(
    method: RailgunMethod,
    params: P,
    paramsSerializer: SerializationStrategy<P>,
    result: DeserializationStrategy<R>,
): R = request(method, RailgunProtocol.json.encodeToJsonElement(paramsSerializer, params), result)
