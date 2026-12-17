// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package xyz.justzappit.offramp.onramp

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import xyz.justzappit.evm.abi.keccak256
import xyz.justzappit.evm.hd.EvmKey
import xyz.justzappit.evm.math.BigInteger
import xyz.justzappit.evm.types.Address
import xyz.justzappit.evm.util.hexToBytes
import xyz.justzappit.evm.util.padLeftToWord
import xyz.justzappit.evm.util.toHex
import xyz.justzappit.offramp.p2p.CurrencyCode
import xyz.justzappit.offramp.p2p.Usdc6
import kotlin.io.encoding.Base64

/**
 * Endpoint and symmetric key for the screening service. The key is AES-256 and the same one both
 * sides hold — p2p's design ships it in the client, which is why the payload it protects carries
 * device signals rather than anything that would let a holder of the key act as the user.
 */
data class OnrampScreeningConfig(
    val apiUrl: String,
    val encryptionKeyHex: String,
    /** Which app filed the record. The service reads it per product, so each platform names itself. */
    val orderSource: String = DEFAULT_ORDER_SOURCE,
) {
    val isConfigured: Boolean
        get() = apiUrl.isNotBlank() && encryptionKeyHex.isNotBlank()

    companion object {
        const val DEFAULT_ORDER_SOURCE = "zapp-android"
    }
}

/**
 * Who the record is about, and who signs for them.
 *
 * A smart account cannot produce an EIP-191 signature, so the request carries both addresses: the
 * EOA that actually signs, and the smart account that is the tracked subject and the address the
 * chain will show as the order's placer. Both are inside the signed message, which is how the EOA
 * proves it speaks for the smart account.
 */
data class OnrampScreeningSigner(
    val signingKey: EvmKey,
    val subject: Address,
)

data class OnrampScreeningOrder(
    val cryptoAmount: Usdc6,
    val fiatAmount: Usdc6,
    val currency: CurrencyCode,
    val recipientAddress: Address,
    val fee: Usdc6,
    val amountAfterFee: Usdc6,
    val paymentMethod: String?,
    val estimatedProcessingTime: String?,
)

sealed interface OnrampScreeningOutcome {
    /** Cleared. [activityLogId] must be linked to the order id once placement lands. */
    data class Approved(
        val activityLogId: JsonElement
    ) : OnrampScreeningOutcome

    /**
     * The only outcome that stops a placement. [message] is the service's own sentence and is
     * shown as written — it is routinely more specific than anything we can say from a code, and
     * a live refusal proved the point: "new accounts cannot place buy orders at this time" against
     * our own "this order could not be screened", which was not even what happened.
     */
    data class Rejected(
        val message: String
    ) : OnrampScreeningOutcome

    /**
     * The service could not be reached or answered badly. Fail-open: the order still places, and
     * there is no `activity_log_id`, so the link call is skipped.
     */
    data object Unavailable : OnrampScreeningOutcome
}

/** The Origin every call to P2P's fraud engine carries, which it requires from 2026-12-18: the app's own, fixed. */
internal const val SCREENING_ORIGIN = "https://justzappit.xyz"

/**
 * Files the device-screening record that merchants gate on.
 *
 * This is not optional and not a nicety: an order with no screening record that matches its placer
 * routes and prices normally and is then simply never accepted — about 1 in 20 fill, against 91%
 * network-wide. On the operator route the service filed this itself, signed as the operator, which
 * is what made the record match the address the chain showed as the placer. On the direct route
 * the placer is the user's own smart account, so the app has to file it and the user has to sign
 * it, or it matches nothing.
 */
@Suppress("TooManyFunctions")
class OnrampScreeningClient(
    private val httpClient: HttpClient,
    private val config: OnrampScreeningConfig,
    private val deviceSignals: OnrampDeviceSignalsProvider,
    private val screeningSession: OnrampScreeningSessionProvider = OnrampScreeningSessionProvider.ABSENT,
    private val nowMillis: () -> Long,
    /**
     * Where a failed link goes. The order stands either way, so this is never surfaced — but an
     * unlinked record is the ~1-in-20-fill failure this whole class exists to avoid, and a 4xx
     * here is otherwise indistinguishable from success.
     */
    private val onLinkFailed: (String) -> Unit = {},
    /**
     * Where every intake that filed nothing goes — a refusal, a body that could not be read, a
     * service that could not be reached. Fail-open like the link: the order still places — but a
     * record that was never filed is the same never-accepted order, and from the screen each of
     * these is indistinguishable from an approval.
     */
    private val onScreeningUnavailable: (String) -> Unit = {},
) {
    suspend fun screenBuyOrder(
        signer: OnrampScreeningSigner,
        order: OnrampScreeningOrder,
        country: String?,
    ): OnrampScreeningOutcome {
        require(config.isConfigured) { "screening is not configured" }
        return try {
            file(signer, order, country)
        } catch (e: CancellationException) {
            throw e
        } catch (
            // Fail-open, and never silently: a service we cannot reach or read must not stop an
            // order, but the record it never filed is the order that is never accepted.
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            unavailable("$PATH_ACTIVITY_LOGS failed: ${e::class.simpleName}")
        }
    }

    private suspend fun file(
        signer: OnrampScreeningSigner,
        order: OnrampScreeningOrder,
        country: String?,
    ): OnrampScreeningOutcome {
        // The encrypted payload, AAD, and outer envelope share this exact millisecond timestamp.
        val bodyMillis = nowMillis()
        val userAddress = signer.subject.lowercaseHex
        val payload = payloadJson(order, country, bodyMillis)
        val encrypted =
            encrypt(
                plaintext = payload,
                aad = "$SCREENING_TYPE|$userAddress|$bodyMillis",
            )

        val response =
            httpClient.post("${config.apiUrl.trimEnd('/')}$PATH_ACTIVITY_LOGS") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Origin, SCREENING_ORIGIN)
                signedHeaders(signer, ACTION_ACTIVITY_LOG).forEach { (name, value) -> header(name, value) }
                setBody(
                    Json.encodeToString(
                        JsonObject.serializer(),
                        buildJsonObject {
                            put("type", SCREENING_TYPE)
                            put("user_address", userAddress)
                            put("timestamp", bodyMillis)
                            put("encrypted_payload", encrypted)
                        },
                    ),
                )
            }
        if (!response.status.isSuccess()) return unavailable("$PATH_ACTIVITY_LOGS answered " + response.status)
        return outcomeOf(Json.parseToJsonElement(response.bodyAsText()).jsonObject)
    }

    /**
     * ☠ Only an explicit `approved: false` rejects. A 200 whose body simply lacks the field —
     * an envelope change, a proxy answering for the service — is "answered badly", not a
     * rejection, and gets the same Unavailable treatment as a missing `activity_log_id` and a
     * body that does not parse at all. Defaulting the absent field to `false` would stop every
     * order on the corridor the first time the schema drifted, worded to the user as though they
     * had been turned down.
     */
    private fun outcomeOf(body: JsonObject): OnrampScreeningOutcome {
        val approved = body["approved"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
        if (approved == false) {
            val message = body["message"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
            return OnrampScreeningOutcome.Rejected(message.orEmpty())
        }
        val logId = body["activity_log_id"]?.takeUnless { it is JsonNull }
        return when {
            approved != true -> unavailable("$PATH_ACTIVITY_LOGS answered 200 without an approval")
            logId == null -> unavailable("$PATH_ACTIVITY_LOGS approved without an activity_log_id")
            else -> OnrampScreeningOutcome.Approved(logId)
        }
    }

    private fun unavailable(reason: String): OnrampScreeningOutcome {
        onScreeningUnavailable(reason)
        return OnrampScreeningOutcome.Unavailable
    }

    /**
     * Ties the screening record to the order id. This is the call that makes the record findable
     * from the order, so a merchant looking at the order can see it was screened.
     *
     * Fire-and-forget as far as the user is concerned — the order stands either way — but the
     * outcome reaches [onLinkFailed], because an order whose record never linked is one that
     * routes and prices normally and is then never accepted.
     */
    suspend fun linkOrder(
        signer: OnrampScreeningSigner,
        activityLogId: JsonElement,
        orderId: BigInteger,
    ) {
        require(config.isConfigured) { "screening is not configured" }
        val response =
            httpClient.patch("${config.apiUrl.trimEnd('/')}$PATH_LINK_ORDER") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Origin, SCREENING_ORIGIN)
                signedHeaders(signer, ACTION_LINK_ORDER).forEach { (name, value) -> header(name, value) }
                setBody(
                    Json.encodeToString(
                        JsonObject.serializer(),
                        buildJsonObject {
                            put("activity_log_id", activityLogId)
                            put("order_id", orderId.toString())
                            put("user_address", signer.subject.lowercaseHex)
                        },
                    ),
                )
            }
        if (!response.status.isSuccess()) onLinkFailed("link-order answered " + response.status)
    }

    /**
     * `{action}:{signingAddress}:{subjectAddress}:{timestamp}` over EIP-191, with the timestamp in
     * **seconds** — the variable-length form (the header carries the message's byte length), not the fixed-length
     * `:\n32` form the Reclaim init and UserOp hashes use. The two recover different addresses.
     */
    internal fun signedHeaders(signer: OnrampScreeningSigner, action: String): Map<String, String> {
        val signingAddress = signer.signingKey.address.lowercaseHex
        val subjectAddress = signer.subject.lowercaseHex
        val timestampSeconds = (nowMillis() / MILLIS_PER_SECOND).toString()
        val message = "$action:$signingAddress:$subjectAddress:$timestampSeconds"
        return mapOf(
            "X-Signer-Address" to signingAddress,
            "X-Timestamp" to timestampSeconds,
            "X-Signature" to personalSign(signer.signingKey, message),
        )
    }

    internal suspend fun payloadJson(
        order: OnrampScreeningOrder,
        country: String?,
        timestampMillis: Long,
    ): String {
        val body =
            buildJsonObject {
                putJsonObject("user_details") {
                    put("currency", order.currency.code)
                    put("country", country)
                    put("language", null as String?)
                    // Zapp has no accounts: nothing was logged into, so nothing is claimed here.
                    put("login_method", JsonNull)
                    put("login_email", JsonNull)
                    put("login_phone", JsonNull)
                }
                putJsonObject("transaction_details") {
                    put("crypto_amount", order.cryptoAmount.asJsonNumber())
                    put("fiat_amount", order.fiatAmount.asJsonNumber())
                    put("currency", order.currency.code)
                    put("recipient_address", order.recipientAddress.lowercaseHex)
                    put("fee", order.fee.asJsonNumber())
                    put("amount_after_fee", order.amountAfterFee.asJsonNumber())
                    put("payment_method", order.paymentMethod)
                    put("estimated_processing_time", order.estimatedProcessingTime)
                    put("order_timestamp", timestampMillis)
                    put("order_source", config.orderSource)
                }
                put("device_details", deviceJson())
            }
        return Json.encodeToString(JsonObject.serializer(), body)
    }

    /**
     * AES-256-GCM, base64 of `iv ‖ ciphertext ‖ tag` — the layout the service reads, and the one
     * an IV-prefixing cipher produces for a 12-byte GCM nonce and a 16-byte tag. The IV comes from
     * the provider's CSPRNG per call rather than being passed in: supplying one is a delicate API
     * precisely because reusing a GCM nonce under a fixed key is catastrophic, and there is
     * nothing here that needs a chosen IV. [OnrampScreeningTest] pins the layout.
     *
     * The AAD binds the record's type, its subject and its millisecond timestamp, so a payload
     * cannot be replayed under a different header.
     */
    internal fun encrypt(plaintext: String, aad: String): String {
        val key =
            CryptographyProvider.Default
                .get(AES.GCM)
                .keyDecoder()
                .decodeFromByteArrayBlocking(AES.Key.Format.RAW, config.encryptionKeyHex.decodeKeyHex())
        return Base64.encode(
            key.cipher().encryptBlocking(plaintext.encodeToByteArray(), aad.encodeToByteArray()),
        )
    }

    private suspend fun deviceJson(): JsonObject {
        val signals = deviceSignals.collect().copy(seonSession = screeningSession.session())
        return SCREENING_JSON.encodeToJsonElement(OnrampDeviceSignals.serializer(), signals).jsonObject
    }

    /**
     * Amounts cross the wire as JSON numbers in whole units, which is what the service's schema
     * declares. Emitted as an unquoted literal so a six-decimal amount survives exactly rather
     * than round-tripping through a double.
     */
    private fun Usdc6.asJsonNumber(): JsonElement =
        Json.parseToJsonElement(toDisplayString(stripTrailingZeros = true))

    private fun personalSign(key: EvmKey, message: String): String {
        val bytes = message.encodeToByteArray()
        val prefixed = byteArrayOf(EIP191_BYTE) + "$EIP191_HEADER${bytes.size}".encodeToByteArray() + bytes
        val signature = key.signRecoverable(keccak256(prefixed))
        return HEX_PREFIX +
            (
                signature.r.toByteArray().padLeftToWord() +
                    signature.s.toByteArray().padLeftToWord() +
                    byteArrayOf((signature.yParity + V_OFFSET).toByte())
            ).toHex()
    }

    /**
     * The length check stays here — AES-256 is the only key this endpoint accepts, and a shorter
     * one would otherwise fail much later inside the cipher. The decode itself is [hexToBytes],
     * which deliberately keeps the input out of its error messages: this one is a symmetric key.
     */
    private fun String.decodeKeyHex(): ByteArray {
        val raw = removePrefix("0x")
        require(raw.length == AES_256_KEY_HEX_LEN) {
            "screening key must be a 32-byte hex AES-256 key"
        }
        return raw.hexToBytes()
    }

    private companion object {
        const val SCREENING_TYPE = "buy_order"
        const val ACTION_ACTIVITY_LOG = "activity-log"
        const val ACTION_LINK_ORDER = "link-order"
        const val PATH_ACTIVITY_LOGS = "/activity-logs"
        const val PATH_LINK_ORDER = "/activity-logs/link-order"
        const val MILLIS_PER_SECOND = 1_000L
        const val AES_256_KEY_HEX_LEN = 64
        const val V_OFFSET = 27
        const val HEX_PREFIX = "0x"
        const val EIP191_HEADER = "Ethereum Signed Message:\n"
        const val EIP191_BYTE: Byte = 0x19

        /**
         * `seonSession` is sent explicitly as null rather than omitted. Zapp ships without SEON,
         * and saying so is more useful to the service than a field that simply is not there.
         */
        val SCREENING_JSON =
            Json {
                encodeDefaults = true
                explicitNulls = true
            }
    }
}
