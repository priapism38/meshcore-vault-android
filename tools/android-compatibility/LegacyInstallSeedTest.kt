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
        File(context.filesDir, "compat-upgrade-seed.txt").writeText("ccc6cd0")
    }
}
