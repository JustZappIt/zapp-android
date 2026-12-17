// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package xyz.justzappit.offramp.atomicswap

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A quote's open fee, paid before the accept, which goes only once the fee is mined (zecSwap's `docs/open-fee.md`). */
class AtomicSwapOpenFeeTest : AtomicSwapDriverFixtures() {
    @Test
    fun theFeeIsKeptBeforeItGoesOnceAndTheAcceptWaitsUntilItIsMined() =
        runTest {
            val h = feeHarness()

            h.driver.accept(h.driver.quote(ONE_UNIT))
            assertEquals(listOf(FEE_ADDRESS to FEE_ZAT), h.zcash.deposits, "the fee, and nothing else, went")
            val kept = checkNotNull(h.store.record)
            assertEquals(txId("deposit1"), kept.openFeePayment.txId, "kept before it went")
            assertTrue(h.paths.none { it == ACCEPT }, "nothing is accepted before the fee is mined")

            assertEquals(AtomicSwapStep.Waiting(AtomicSwapWait.PAYING_OPEN_FEE), h.driver.advance(h.store.record!!))
            assertEquals(listOf(txId("deposit1"), txId("deposit1")), h.zcash.submitted(), "sent again while unmined")
            assertEquals(1, h.zcash.deposits.size)

            h.zcash.status[txId("deposit1")] = ZcashTransactionStatus.Mined(1)
            h.acceptStatus = HttpStatusCode.PaymentRequired
            h.acceptCode = "feeRequired"
            assertEquals(AtomicSwapStep.Waiting(AtomicSwapWait.OPENING), h.driver.advance(h.store.record!!))
            assertEquals(AtomicSwapStep.Waiting(AtomicSwapWait.OPENING), h.driver.advance(h.store.record!!))
            assertEquals(1, h.paths.count { it == ACCEPT }, "a gateway lets each caller only a few accepts a minute")

            h.acceptStatus = HttpStatusCode.OK
            h.acceptCode = null
            h.clock += 12
            assertEquals(confirming(), h.driver.advance(h.store.record!!))
            assertEquals(2, h.paths.count { it == ACCEPT })
            assertEquals(listOf(FEE_ADDRESS to FEE_ZAT, "utest1deposit" to DEPOSIT_ZAT), h.zcash.deposits)
            assertEquals(h.clock, h.store.record?.acceptedAt, "the deposit's window counts from the maker's answer")
        }

    @Test
    fun anAcceptLeftUnansweredGoesAgainAndTheFeeIsNeverPaidAgain() =
        runTest {
            val h = feeHarness()
            h.driver.accept(h.driver.quote(ONE_UNIT))
            h.zcash.status[txId("deposit1")] = ZcashTransactionStatus.Mined(1)

            for (failure in listOf(HttpStatusCode.InternalServerError, HttpStatusCode.ServiceUnavailable)) {
                h.acceptStatus = failure
                assertEquals(AtomicSwapStep.Waiting(AtomicSwapWait.OPENING), h.driver.advance(h.store.record!!))
                h.clock += 12
            }
            h.acceptStatus = HttpStatusCode.OK
            h.unreachable = ACCEPT
            assertEquals(AtomicSwapStep.Waiting(AtomicSwapWait.OPENING), h.driver.advance(h.store.record!!))
            h.clock += 12
            h.unreachable = null

            assertEquals(confirming(), h.driver.advance(h.store.record!!))
            assertEquals(4, h.paths.count { it == ACCEPT })
            assertEquals(1, h.zcash.deposits.count { it.first == FEE_ADDRESS }, "the fee went once")
        }

    @Test
    fun aFeeCutShortIsFoundAgainNotRebuiltAndOneUnminedWhenTheQuoteEndsEndsTheSwap() =
        runTest {
            val h = feeHarness()
            h.driver.accept(h.driver.quote(ONE_UNIT))
            // As a device that died after building the payment and before keeping it.
            h.store.record = h.store.record?.copy(openFeePayment = SwapDeposit.Started)

            assertEquals(AtomicSwapStep.Waiting(AtomicSwapWait.PAYING_OPEN_FEE), h.driver.advance(h.store.record!!))
            val found = checkNotNull(h.store.record)
            assertEquals(txId("deposit1"), found.openFeePayment.txId, "found in the wallet's history")
            assertEquals(1, h.zcash.deposits.size)

            h.at(NOW + 301)
            val sent = h.zcash.submitted().size
            assertEquals(
                AtomicSwapStep.Finished(AtomicSwapOutcome.NothingSent(NothingSentCause.OPEN_FEE_UNCONFIRMED)),
                h.driver.advance(h.store.record!!),
            )
            assertEquals(sent, h.zcash.submitted().size, "nothing goes out with the quote over")
            assertTrue(h.paths.none { it == ACCEPT })
        }

    @Test
    fun aPaidFeeIsNeverCalledOffAndAWalletBehindPaysNone() =
        runTest {
            val paid = feeHarness()
            paid.driver.accept(paid.driver.quote(ONE_UNIT))
            val refused = assertFailsWith<AtomicSwapBlockedException> { paid.driver.abandon(paid.store.record!!) }
            assertEquals(AtomicSwapBlock.UNDER_WAY_ON_CHAIN, refused.reason)
            assertEquals(null, paid.store.record?.end, "the swap goes on: the fee is the maker's either way")

            val behind = feeHarness()
            val offer = behind.driver.quote(ONE_UNIT)
            behind.zcash.scanLag = OPEN_FEE_MAX_SCAN_LAG_BLOCKS + 1
            val syncing = assertFailsWith<AtomicSwapBlockedException> { behind.driver.accept(offer) }
            assertEquals(AtomicSwapBlock.ZCASH_UNAVAILABLE, syncing.reason)
            assertTrue(behind.zcash.deposits.isEmpty())
            assertEquals(null, behind.store.record, "nothing kept, nothing to wait on")
        }

    @Test
    fun noFeeIsPaidWithLessThanThreeMinutesOfTheQuoteLeftNorOneOverTheCap() =
        runTest {
            val late = feeHarness()
            val offer = late.driver.quote(ONE_UNIT)
            late.clock = NOW + 300 - OPEN_FEE_MIN_LIFE_SECONDS + 1
            val tooLate = assertFailsWith<AtomicSwapBlockedException> { late.driver.accept(offer) }
            assertEquals(AtomicSwapBlock.QUOTE_EXPIRED, tooLate.reason)
            assertTrue(late.zcash.deposits.isEmpty())

            val dear = feeHarness(zat = MAX_OPEN_FEE_ZAT + 1)
            val refused = assertFailsWith<AtomicSwapBlockedException> { dear.driver.quote(ONE_UNIT) }
            assertEquals(AtomicSwapBlock.OPEN_FEE_REFUSED, refused.reason)
        }

    private fun feeHarness(zat: Long = FEE_ZAT) =
        Harness().also {
            it.quoteJson =
                QUOTE_JSON.removeSuffix("}") + ""","openFee":{"zat":$zat,"address":"$FEE_ADDRESS"}}"""
        }

    private companion object {
        const val FEE_ZAT = 20_000L
        const val FEE_ADDRESS = "utest1fee"
        const val ACCEPT = "/v1/quote/$QUOTE_ID/accept"
    }
}
