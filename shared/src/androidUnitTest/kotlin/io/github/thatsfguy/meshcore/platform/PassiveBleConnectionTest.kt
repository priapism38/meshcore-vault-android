package io.github.thatsfguy.meshcore.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PassiveBleConnectionTest {
    @Test fun capacityUsesNegotiatedMtuAndAttOverhead() {
        for ((mtu, capacity) in listOf(23 to 20, 27 to 24, 171 to 168, 175 to 172, 247 to 244, 517 to 514)) {
            assertEquals(capacity, PassiveBleConnection(mtu).maxWriteBytes)
        }
        assertFailsWith<IllegalArgumentException> { PassiveBleConnection(22) }
        assertFailsWith<IllegalArgumentException> { PassiveBleConnection(518) }
    }

    @Test fun endRevokesSynchronouslyOnceAndLateRegistrationsAreImmediate() {
        val connection = PassiveBleConnection(247)
        var calls = 0
        connection.onEnd { calls++; assertFalse(connection.active) }
        assertTrue(connection.active)
        connection.end()
        assertEquals(1, calls)
        connection.end()
        assertEquals(1, calls)
        connection.onEnd { calls++ }
        assertEquals(2, calls)
    }

    @Test fun closingRegistrationAndFailingListenersDoNotBlockOthers() {
        val connection = PassiveBleConnection(247)
        var calls = 0
        connection.onEnd { error("listener failure") }
        connection.onEnd { calls++ }.close()
        connection.onEnd { calls++ }
        connection.end()
        assertEquals(1, calls)
    }
}
