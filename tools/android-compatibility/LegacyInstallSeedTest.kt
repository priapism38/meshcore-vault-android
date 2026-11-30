package io.github.thatsfguy.meshcore.android.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Compiled against the upstream APK to create history before Android replaces the package. */
@RunWith(AndroidJUnit4::class)
class LegacyInstallSeedTest {
    @Test fun saveMessageBeforeUpgrade() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = context.getDatabasePath("meshcore.db")
        assertFalse("Expected a new upstream install", file.exists())
        val key = runBlocking { DatabaseKey.passphrase(Preferences(context), KeystoreSecretVault()) }
        assertTrue("The real upstream seed must have an encryption key; plaintext fallback is not an upgrade fixture", key != null && key.size == 32)
        assertTrue("The upstream legacy wrapper must be persisted", Preferences(context).getSealed("db_passphrase") != null)
        assertTrue("Upstream must not have the hardened wrapper", Preferences(context).getSealed("db_passphrase_device_v1") == null)
        val room = MeshCoreDatabase.get(context, key)
        try {
            val message = MessageEntity(
                selfKey = "self", kind = "dm", peerKey = "peer", senderName = null,
                text = "upstream installed history", timestamp = 1, receivedAt = 1,
                outgoing = false, status = 2, ackHash = null, contentKey = null, snr = null,
            )
            assertTrue(runBlocking { room.messages().insert(message) } > 0)
            room.openHelper.readableDatabase.query("SELECT text FROM messages").use {
                assertTrue(it.moveToFirst())
                assertEquals(message.text, it.getString(0))
                assertFalse(it.moveToNext())
            }
        } finally {
            room.close()
            key?.fill(0)
        }
        assertTrue(file.length() > 16)
        val header = ByteArray(16)
        file.inputStream().use { assertEquals(16, it.read(header)) }
        assertFalse("The real upstream seed must be encrypted", header.contentEquals("SQLite format 3\u0000".encodeToByteArray()))
        File(context.filesDir, "compat-upgrade-seed.txt").writeText("ccc6cd0")
    }
}
