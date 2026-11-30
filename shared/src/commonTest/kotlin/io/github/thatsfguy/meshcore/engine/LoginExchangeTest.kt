package io.github.thatsfguy.meshcore.engine

import io.github.thatsfguy.meshcore.protocol.DeviceEvent
import io.github.thatsfguy.meshcore.util.toHex
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoginExchangeTest {
    private val key = ByteArray(32) { it.toByte() }
    private val fingerprint = byteArrayOf(1, 2, 3)

    @Test
    fun aKnownPrefixCollisionCannotGrantAStoredSession() {
        val exchange = LoginExchange()
        val attempt = LoginExchange.Attempt(key.toHex(), fingerprint)
        exchange.sent(attempt)
        val collision = key.copyOf().apply { this[31] = 99 }
        exchange.receive(success(key.copyOfRange(0, 6)), listOf(key.toHex(), collision.toHex()))
        assertFalse(attempt.outcome.isCompleted)
        assertFalse(exchange.canStart(key.toHex(), byteArrayOf(4)))
    }

    @Test
    fun anEmptyOrShortenedSuccessIdentityCannotGrantASession() {
        val exchange = LoginExchange()
        val attempt = LoginExchange.Attempt(key.toHex(), fingerprint)
        exchange.sent(attempt)
        exchange.receive(success(ByteArray(0)), emptyList())
        exchange.receive(success(key.copyOfRange(0, 4)), emptyList())
        assertFalse(attempt.outcome.isCompleted)
    }

    @Test
    fun aSingleDefinitiveOutcomeReleasesTheCredentialBinding() {
        for (event in listOf(success(key.copyOfRange(0, 6)), DeviceEvent.LoginFail)) {
            val exchange = LoginExchange()
            val attempt = LoginExchange.Attempt(key.toHex(), fingerprint)
            exchange.sent(attempt)
            exchange.receive(event, listOf(key.toHex()))
            assertTrue(attempt.outcome.isCompleted)
            exchange.finished(attempt)
            assertTrue(exchange.canStart(key.toHex(), byteArrayOf(4)))
        }
    }

    @Test
    fun restoredDebtCannotClaimToRecognizeAnyCredential() {
        val exchange = LoginExchange(restoredPending = mapOf(key.toHex() to 2))
        assertFalse(exchange.canStart(key.toHex(), fingerprint))
        exchange.receive(success(key.copyOfRange(0, 6)), listOf(key.toHex()))
        assertFalse(exchange.canStart(key.toHex(), fingerprint), "one send remains unresolved")
        exchange.receive(DeviceEvent.LoginFail, listOf(key.toHex()))
        assertTrue(exchange.canStart(key.toHex(), fingerprint))
    }

    @Test
    fun preparingASettlementCannotPublishASuccessOrReleaseTheBinding() {
        val exchange = LoginExchange()
        val attempt = LoginExchange.Attempt(key.toHex(), fingerprint)
        exchange.sent(attempt)
        val prepared = exchange.settlement(success(key.copyOfRange(0, 6)), listOf(key.toHex()))
        assertTrue(prepared != null)
        assertFalse(attempt.outcome.isCompleted)
        assertFalse(exchange.canStart(key.toHex(), byteArrayOf(4)))
    }

    private fun success(prefix: ByteArray) = DeviceEvent.LoginSuccess(1, prefix, null)
}
