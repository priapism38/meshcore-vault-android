package io.github.thatsfguy.meshcore.android.storage

import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
class KeystoreDatabaseKeyVaultTest {
    private class Device(override var secure: Boolean = true, override var locked: Boolean = false,
        override val supportsUnlockedDeviceKeys: Boolean = true) : DatabaseDeviceLock

    private class Keys : DatabaseWrappingKeys {
        val candidate: SecretKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        var stored: SecretKey? = null
        var generations = 0
        var checks = 0
        var required = true
        var verificationFailure: Exception? = null
        var generationFailure: Exception? = null
        override fun load(): SecretKey? = stored
        override fun generate(): SecretKey {
            generations++
            generationFailure?.let { throw it }
            return candidate.also { stored = it }
        }
        override fun isUnlockedDeviceRequired(key: SecretKey): Boolean {
            assertSame(stored, key)
            checks++
            verificationFailure?.let { throw it }
            return required
        }
    }

    @Test fun `strict wrappers reopen with a new vault and verify the persistent key each time`() = runBlocking {
        val keys = Keys()
        val expected = ByteArray(32) { it.toByte() }
        val wrapper = KeystoreDatabaseKeyVault(Device(), keys).seal(expected)
        assertFalse(wrapper.contentEquals(expected))
        assertContentEquals(expected, KeystoreDatabaseKeyVault(Device(), keys).unseal(wrapper))
        assertEquals(1, keys.generations)
        assertEquals(2, keys.checks)
    }

    @Test fun `a key without the required property is never used or regenerated`() = runBlocking {
        val keys = Keys().apply { stored = candidate; required = false }
        val vault = KeystoreDatabaseKeyVault(Device(), keys)
        val failure = assertFailsWith<StorageUnavailableException> { vault.seal(ByteArray(32)) }
        assertEquals(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE, failure.reason)
        assertEquals(0, keys.generations)
        assertSame(keys.candidate, keys.stored)
    }

    @Test fun `an unavailable public authorization getter fails before wrapper publication`() = runBlocking {
        val cause = NoSuchMethodException("diagnostic-only authorization getter")
        val keys = Keys().apply { verificationFailure = cause }
        val failure = assertFailsWith<StorageUnavailableException> {
            KeystoreDatabaseKeyVault(Device(), keys).seal(ByteArray(32))
        }
        assertEquals(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE, failure.reason)
        assertSame(cause, failure.cause)
        assertEquals(1, keys.generations)
    }

    @Test fun `generation failure cannot retry with a weaker key specification`() = runBlocking {
        val cause = IllegalStateException("private provider diagnostic")
        val keys = Keys().apply { generationFailure = cause }
        val failure = assertFailsWith<StorageUnavailableException> {
            KeystoreDatabaseKeyVault(Device(), keys).seal(ByteArray(32))
        }
        assertEquals(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE, failure.reason)
        assertSame(cause, failure.cause)
        assertEquals(1, keys.generations)
        assertEquals(0, keys.checks)
    }

    @Test fun `missing wrapping key never generates a replacement while unsealing`() = runBlocking {
        val keys = Keys()
        val wrapper = KeystoreDatabaseKeyVault(Device(), keys).seal(ByteArray(32))
        keys.stored = null
        val failure = assertFailsWith<StorageUnavailableException> {
            KeystoreDatabaseKeyVault(Device(), keys).unseal(wrapper)
        }
        assertEquals(StorageFailureReason.KEY_MISSING_OR_INVALIDATED, failure.reason)
        assertEquals(1, keys.generations)
    }

    @Test fun `temporary device lock prevents all wrapping key operations`() = runBlocking {
        val keys = Keys()
        val device = Device()
        val vault = KeystoreDatabaseKeyVault(device, keys)
        val wrapper = vault.seal(ByteArray(32))
        device.locked = true
        for (operation in listOf<suspend () -> Unit>({ vault.seal(ByteArray(32)); Unit }, { vault.unseal(wrapper); Unit })) {
            val failure = assertFailsWith<StorageUnavailableException> { operation() }
            assertEquals(StorageFailureReason.DEVICE_LOCKED, failure.reason)
        }
        assertEquals(1, keys.generations)
        assertEquals(1, keys.checks)
    }

    @Test fun `a missing secure device lock cannot silently weaken the database policy`() = runBlocking {
        val keys = Keys()
        val failure = assertFailsWith<StorageUnavailableException> {
            KeystoreDatabaseKeyVault(Device(secure = false), keys).seal(ByteArray(32))
        }
        assertEquals(StorageFailureReason.DEVICE_LOCK_NOT_CONFIGURED, failure.reason)
        assertEquals(0, keys.generations)
    }

    @Test fun `malformed and unauthenticated wrappers fail safely without replacing keys`() = runBlocking {
        val keys = Keys()
        val vault = KeystoreDatabaseKeyVault(Device(), keys)
        val valid = vault.seal(ByteArray(32))
        val damaged = valid.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        for (wrapper in listOf(byteArrayOf(), valid.copyOfRange(0, 12), damaged)) {
            val failure = assertFailsWith<StorageUnavailableException> { vault.unseal(wrapper) }
            assertEquals(StorageFailureReason.KEY_WRAPPER_DAMAGED, failure.reason)
        }
        assertEquals(1, keys.generations)
    }
}
