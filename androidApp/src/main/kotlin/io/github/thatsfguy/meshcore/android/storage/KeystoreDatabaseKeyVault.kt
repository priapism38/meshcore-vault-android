package io.github.thatsfguy.meshcore.android.storage

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException

/** Database-only policy. Identity secrets retain their separate alias and policy. */
internal class KeystoreDatabaseKeyVault internal constructor(
    private val device: DatabaseDeviceLock,
    private val keys: DatabaseWrappingKeys,
) : SecretVault {
    constructor(context: Context) : this(AndroidDatabaseDeviceLock(context), AndroidDatabaseWrappingKeys())

    override suspend fun seal(plaintext: ByteArray): ByteArray = keyOperation {
        if (plaintext.size != 32) throw StorageUnavailableException(StorageFailureReason.KEY_WRAPPER_DAMAGED)
        device.requireUnlockedSecure()
        val key = verifiedKey(create = true)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_BYTES)
        PREFIX + cipher.iv + cipher.doFinal(plaintext)
    }

    override suspend fun unseal(sealed: ByteArray): ByteArray = keyOperation {
        if (sealed.size != WRAPPER_BYTES || !sealed.copyOfRange(0, PREFIX.size).contentEquals(PREFIX)) {
            throw StorageUnavailableException(StorageFailureReason.KEY_WRAPPER_DAMAGED)
        }
        device.requireUnlockedSecure()
        val key = verifiedKey(create = false)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.copyOfRange(PREFIX.size, PREFIX.size + IV_BYTES)))
        cipher.doFinal(sealed, PREFIX.size + IV_BYTES, sealed.size - PREFIX.size - IV_BYTES)
    }

    private fun verifiedKey(create: Boolean): SecretKey {
        val key = keys.load() ?: if (create) try {
            keys.generate()
        } catch (t: CancellationException) {
            throw t
        } catch (t: StorageUnavailableException) {
            throw t
        } catch (t: Exception) {
            val reason = classifyKeyFailure(t).takeUnless { it == StorageFailureReason.UNKNOWN }
                ?: StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE
            throw StorageUnavailableException(reason, t)
        } else {
            throw StorageUnavailableException(StorageFailureReason.KEY_MISSING_OR_INVALIDATED)
        }
        val required = try {
            keys.isUnlockedDeviceRequired(key)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Exception) {
            throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE, t)
        } catch (t: LinkageError) {
            throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE, t)
        }
        if (!required) throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE)
        return key
    }

    internal companion object {
        const val KEY_ALIAS = "io.github.thatsfguy.meshcore.database-key.device-lock.v1"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private val PREFIX = byteArrayOf(0x4d, 0x43, 0x44, 0x4b, 1)
        private const val WRAPPER_BYTES = 5 + IV_BYTES + 32 + 16
    }
}

internal interface DatabaseDeviceLock {
    val secure: Boolean
    val locked: Boolean
    val supportsUnlockedDeviceKeys: Boolean
}

internal fun DatabaseDeviceLock.requireUnlockedSecure() {
    if (locked) throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCKED)
    if (!secure) throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCK_NOT_CONFIGURED)
    if (!supportsUnlockedDeviceKeys) {
        throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE)
    }
}

internal class AndroidDatabaseDeviceLock(context: Context) : DatabaseDeviceLock {
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    override val secure: Boolean get() = keyguard?.isDeviceSecure == true
    override val locked: Boolean get() = keyguard?.isDeviceLocked != false
    override val supportsUnlockedDeviceKeys get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
}

internal interface DatabaseWrappingKeys {
    fun load(): SecretKey?
    fun generate(): SecretKey
    fun isUnlockedDeviceRequired(key: SecretKey): Boolean
}

internal class AndroidDatabaseWrappingKeys(private val alias: String = KeystoreDatabaseKeyVault.KEY_ALIAS) : DatabaseWrappingKeys {
    init {
        require(alias == KeystoreDatabaseKeyVault.KEY_ALIAS || alias.startsWith(KeystoreDatabaseKeyVault.KEY_ALIAS + ".test."))
    }

    override fun load(): SecretKey? = KeyStore.getInstance("AndroidKeyStore").run {
        load(null)
        getKey(alias, null) as? SecretKey
    }

    override fun generate(): SecretKey {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            throw StorageUnavailableException(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE)
        }
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUnlockedDeviceRequired(true)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    override fun isUnlockedDeviceRequired(key: SecretKey): Boolean {
        val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        // Older public APIs cannot attest this authorization. Never infer it
        // from an alias, wrapper version, or a previous process's generation.
        return KeyInfo::class.java.getMethod("isUnlockedDeviceRequired").invoke(info) == true
    }
}

/** Used only to upgrade an existing identity-vault database wrapper. */
internal class LegacyDatabaseKeyVault(context: Context) : SecretVault {
    private val device = AndroidDatabaseDeviceLock(context)

    override suspend fun seal(plaintext: ByteArray): ByteArray = error("Legacy database wrappers are read-only")

    override suspend fun unseal(sealed: ByteArray): ByteArray = keyOperation {
        if (sealed.size != 61 || sealed[0] != 12.toByte()) {
            throw StorageUnavailableException(StorageFailureReason.KEY_WRAPPER_DAMAGED)
        }
        device.requireUnlockedSecure()
        val key = KeyStore.getInstance("AndroidKeyStore").run {
            load(null)
            getKey(KeystoreSecretVault.KEY_ALIAS, null) as? SecretKey
        } ?: throw StorageUnavailableException(StorageFailureReason.KEY_MISSING_OR_INVALIDATED)
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.copyOfRange(1, 13)))
            doFinal(sealed, 13, sealed.size - 13)
        }
    }
}

internal inline fun <T> keyOperation(block: () -> T): T = try {
    block()
} catch (t: CancellationException) {
    throw t
} catch (t: StorageUnavailableException) {
    throw t
} catch (t: Exception) {
    throw StorageUnavailableException(classifyKeyFailure(t), t)
}

internal fun classifyKeyFailure(failure: Throwable): StorageFailureReason {
    val causes = generateSequence(failure) { it.cause }.take(16).toList()
    return when {
        causes.any { it is KeyPermanentlyInvalidatedException } ->
            StorageFailureReason.KEY_MISSING_OR_INVALIDATED
        causes.any { it is UserNotAuthenticatedException } -> StorageFailureReason.DEVICE_LOCKED
        Build.VERSION.SDK_INT >= 33 && causes.any {
            it is android.security.KeyStoreException && it.requiresUserAuthentication()
        } -> StorageFailureReason.DEVICE_LOCKED
        causes.any { it is UnrecoverableKeyException } -> StorageFailureReason.KEY_MISSING_OR_INVALIDATED
        Build.VERSION.SDK_INT >= 33 && causes.any {
            it is android.security.KeyStoreException && it.numericErrorCode in setOf(
                android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST,
                android.security.KeyStoreException.ERROR_KEY_CORRUPTED,
            )
        } -> StorageFailureReason.KEY_MISSING_OR_INVALIDATED
        causes.any { it is AEADBadTagException || it is BadPaddingException } -> StorageFailureReason.KEY_WRAPPER_DAMAGED
        else -> StorageFailureReason.UNKNOWN
    }
}
