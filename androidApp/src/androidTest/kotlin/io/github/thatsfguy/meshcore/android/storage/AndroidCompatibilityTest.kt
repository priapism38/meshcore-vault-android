package io.github.thatsfguy.meshcore.android.storage

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.thatsfguy.meshcore.android.AndroidStorage
import io.github.thatsfguy.meshcore.android.FileStorageAuthorization
import io.github.thatsfguy.meshcore.android.MainActivity
import io.github.thatsfguy.meshcore.android.StorageOpenState
import io.github.thatsfguy.meshcore.android.StorageReadiness
import io.github.thatsfguy.meshcore.android.platform.BlePermissions
import io.github.thatsfguy.meshcore.presentation.SetupChecklist
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Host-owned compatibility matrix: use an untouched, unlocked emulator for each
 * API/screen-lock combination. Run each scenario in a new process with fresh app
 * data, except installedUpgradeRealStorage (install -r, retain upstream data),
 * the PIN retries (retain failed no-lock data), and host credential transitions
 * (retain a supported encrypted install and its closed-database fingerprint).
 * Required instrumentation arguments: expectedApi=36.0|36.1|37.0, screenLock=none|pin.
 * No test changes the screen lock, clears app storage, or deletes production keys.
 * Evidence is emitted to logcat and instrumentation status as MeshCoreCompat.
 */
@RunWith(AndroidJUnit4::class)
class AndroidCompatibilityTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(*BlePermissions.required())

    private lateinit var context: Context
    private lateinit var policy: PolicyObservation

    @Before fun verifyHostConfiguration() {
        context = ApplicationProvider.getApplicationContext()
        val args = InstrumentationRegistry.getArguments()
        val expectedApi = checkNotNull(args.getString("expectedApi")) { "Pass expectedApi from the host matrix" }
        require(expectedApi in setOf("36.0", "36.1", "37.0")) { "Unsupported compatibility runtime: $expectedApi" }
        val screenLock = checkNotNull(args.getString("screenLock")) { "Pass screenLock=pin|none from the host matrix" }
        require(screenLock in setOf("pin", "none"))
        val version = expectedApi.split('.')
        assertEquals("Unexpected emulator API", version[0].toInt(), Build.VERSION.SDK_INT)
        val full = runCatching { Build.VERSION::class.java.getField("SDK_INT_FULL").getInt(null) }.getOrNull()
        val minor = full?.let {
            runCatching { Build::class.java.getMethod("getMinorSdkVersion", Int::class.javaPrimitiveType).invoke(null, it) as Int }
                .getOrNull()
        }
        assertEquals("Unexpected SDK_INT_FULL", version[0].toInt() * 100_000 + version[1].toInt(), full)
        assertEquals("Unexpected minor API; SDK_INT_FULL=$full", version[1].toInt(), minor)
        val lock = AndroidDatabaseDeviceLock(context)
        record("device api=${Build.VERSION.SDK_INT} full=$full minor=$minor release=${Build.VERSION.RELEASE} " +
            "model=${Build.MODEL} fingerprint=${Build.FINGERPRINT} secure=${lock.secure} locked=${lock.locked} " +
            "hostScreenLock=$screenLock")
        assertEquals("Host lock configuration does not match actual device", screenLock == "pin", lock.secure)
        assertFalse("The host must unlock the emulator before instrumentation", lock.locked)
        // Fixed contract: an unexpected policy regression must fail CI rather
        // than silently turn a supported cell into an expected blocked result.
        val expectedFailure = when {
            screenLock == "none" -> StorageFailureReason.DEVICE_LOCK_NOT_CONFIGURED
            expectedApi == "36.0" -> StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE
            else -> null
        }
        val observed = observePolicy(lock.secure)
        assertEquals("Runtime Keystore policy differs from the compatibility contract", expectedFailure, observed.failure)
        policy = PolicyObservation(expectedFailure)
    }

    @Test fun firstLaunchRealStorage() = runBlocking {
        requireFreshStorage()
        record("scenario=firstLaunchRealStorage before=${fileEvidence(databaseFiles())}")
        launchAndCheck { database ->
            assertTrue("A real encrypted database must be opened", database.isOpen)
            assertTrue(texts(database).isEmpty())
            database.messages().insert(message("fresh launch persisted history"))
            assertEquals(listOf("fresh launch persisted history"), texts(database))
        }
        if (policy.failure != null) {
            assertFalse(context.getDatabasePath(DB_NAME).exists())
            assertFalse(DatabaseKey.hasWrapper(Preferences(context)))
            SIDECARS.forEach { assertFalse(File(context.getDatabasePath(DB_NAME).path + it).exists()) }
            record("firstLaunch failClosed=true noDatabase=true noWrapper=true")
            File(context.filesDir, FRESH_RETRY_EVIDENCE).writeText(fileEvidence(blockedFreshFiles()))
        }
    }

    /** Host retains the failed fresh launch's sandbox and adds a PIN between processes. */
    @Test fun retryFirstLaunchAfterHostAddsPin() = runBlocking {
        assertTrue("Host must add and unlock a PIN before this phase", AndroidDatabaseDeviceLock(context).secure)
        val before = blockedFreshFiles()
        assertEquals("Preserve the first launch's creation intent across PIN setup",
            File(context.filesDir, FRESH_RETRY_EVIDENCE).readText(), fileEvidence(before))
        launchAndCheck { database ->
            assertTrue(texts(database).isEmpty())
            database.messages().insert(message("fresh launch persisted history"))
            assertEquals(listOf("fresh launch persisted history"), texts(database))
        }
        if (policy.failure != null) {
            assertFilesEqual(before)
            assertFalse(DatabaseKey.hasWrapper(Preferences(context)))
        }
    }

    /** A failed fresh open writes only its durable resume marker, before requesting a key. */
    private fun blockedFreshFiles(): Map<String, ByteArray> {
        val files = databaseFiles()
        val intent = "$DB_NAME.initial-creation/intent"
        assertEquals("Only the initial creation intent may exist", setOf(intent), files.keys)
        assertArrayEquals("Unexpected creation intent", "meshcore-initial-creation-v1".encodeToByteArray(), files.getValue(intent))
        assertFalse(DatabaseKey.hasWrapper(Preferences(context)))
        return files
    }

    @Test fun prepareHostCredentialTransition() = runBlocking {
        assertNull("Credential transitions require a supported PIN cell", policy.failure)
        launchAndCheck { database -> assertEquals(listOf("fresh launch persisted history"), texts(database)) }
        saveCredentialTransitionEvidence()
    }

    @Test fun reopenAfterHostChangesPin() = runBlocking {
        assertNull("Changed PIN must retain supported key policy", policy.failure)
        val before = requireCredentialTransitionEvidence()
        launchAndCheck { database -> assertEquals(listOf("fresh launch persisted history"), texts(database)) }
        assertWrapperEvidence(before)
        saveCredentialTransitionEvidence()
        record("pinChange historyPreserved=true wrappersPreserved=true")
    }

    @Test fun blockedAfterHostRemovesPin() = runBlocking {
        assertEquals(StorageFailureReason.DEVICE_LOCK_NOT_CONFIGURED, policy.failure)
        val evidence = requireCredentialTransitionEvidence()
        val before = databaseFiles()
        launchAndCheck { fail("Removed PIN unexpectedly opened storage") }
        assertFilesEqual(before)
        assertWrapperEvidence(evidence)
        record("pinRemoval failClosed=true exactFilesPreserved=true wrappersPreserved=true")
    }

    private suspend fun saveCredentialTransitionEvidence() {
        val storage = AndroidStorage.get(context)
        val opened = storage.state.value as StorageOpenState.Ready<MeshCoreDatabase>
        storage.lock().await()
        assertEquals(StorageOpenState.Locked, storage.state.value)
        assertFalse("The transition baseline must revoke its old session", opened.value.active)
        assertFalse("The transition baseline must close Room before fingerprinting", opened.value.value.isOpen)
        val files = databaseFiles()
        val wrappers = wrapperSnapshot()
        val authorization = FileStorageAuthorization(context.noBackupFilesDir)
        assertFalse("Closing the fixture session must persist denial", authorization.isAuthorized())
        // lock() is used only to close this test-owned session cleanly. Restore
        // its app authorization explicitly, without unlock() reopening storage
        // before the host changes credentials. The current owner stays revoked;
        // the next process must take the normal cold-open path and enforce the
        // real Keystore/device-lock policy independently of this fixture permit.
        authorization.authorize()
        assertTrue(authorization.isAuthorized())
        assertFilesEqual(files)
        assertEquals("Fixture authorization changed a key wrapper", wrappers, wrapperSnapshot())
        File(context.filesDir, CREDENTIAL_EVIDENCE).writeText(JSONObject().apply {
            put("files", fileEvidence(files))
            put("wrappers", JSONObject(wrappers))
            put("appAuthorized", true)
        }.toString())
        record("credentialBaseline closed=true appAuthorized=true currentOwnerLocked=true")
    }

    private fun requireCredentialTransitionEvidence(): JSONObject {
        val marker = File(context.filesDir, CREDENTIAL_EVIDENCE)
        assertTrue("Run the host credential baseline without clearing app data", marker.isFile)
        return JSONObject(marker.readText()).also {
            assertTrue("The fixture must authorize the next cold process", it.getBoolean("appAuthorized"))
            assertTrue("The durable fixture permit must survive the host transition",
                File(context.noBackupFilesDir, "storage-session/authorized").isFile)
            assertTrue("The next cold process must reach the real storage policy",
                FileStorageAuthorization(context.noBackupFilesDir).isAuthorized())
            assertEquals("History changed during the host credential transition", it.getString("files"), fileEvidence(databaseFiles()))
            assertWrapperEvidence(it)
            record("credentialTransition incomingAppAuthorized=true expectedStorage=${policy.failure?.name ?: "Ready"}")
        }
    }

    private fun assertWrapperEvidence(evidence: JSONObject) {
        val wrappers = evidence.getJSONObject("wrappers")
        wrapperSnapshot().forEach { (key, value) ->
            assertEquals("Wrapper changed during the host credential transition: $key",
                if (wrappers.isNull(key)) null else wrappers.getString(key), value)
        }
    }

    @Test fun plaintextV20UpgradeRealStorage() = runBlocking {
        requireFreshStorage()
        seedAuthenticPlaintextV20()
        val before = databaseFiles()
        assertTrue(DatabaseKey.isPlaintextDatabase(context.getDatabasePath(DB_NAME)))
        assertTrue("The second history row must depend on a real WAL", before.getValue(DB_NAME + "-wal").isNotEmpty())
        record("scenario=plaintextV20UpgradeRealStorage plaintextBefore=true before=${fileEvidence(before)}")
        launchAndCheck { database -> assertEquals(PLAINTEXT_HISTORY, texts(database)) }
        if (policy.failure != null) {
            assertFilesEqual(before)
            assertFalse(DatabaseKey.hasWrapper(Preferences(context)))
            assertPlaintextHistoryFromCopy(before)
            // An optional later host-only PIN change can retry this same family.
            File(context.filesDir, RETRY_EVIDENCE).writeText(fileEvidence(before))
            record("plaintextUpgrade failClosed=true exactFilesPreserved=true historyPreserved=true")
        }
    }

    /** The host installed upstream ccc6cd0, seeded its Room database, then used install -r. */
    @Test fun installedUpgradeRealStorage() = runBlocking {
        val marker = File(context.filesDir, "compat-upgrade-seed.txt")
        assertTrue("Upstream install -r marker missing", marker.isFile)
        assertEquals("ccc6cd0", marker.readText().trim())
        assertTrue("Upstream database missing", context.getDatabasePath(DB_NAME).isFile)
        val before = databaseFiles()
        val wrappers = wrapperSnapshot()
        assertFalse("Installed upgrade requires an encrypted upstream seed", DatabaseKey.isPlaintextDatabase(context.getDatabasePath(DB_NAME)))
        assertNotNull("Installed upgrade requires the real upstream legacy wrapper", wrappers[DatabaseKey.LEGACY_PREF_KEY])
        assertNull("Upstream seed unexpectedly contains a hardened wrapper", wrappers[DatabaseKey.PREF_KEY])
        record("scenario=installedUpgradeRealStorage upstream=ccc6cd0 " +
            "plaintextBefore=${DatabaseKey.isPlaintextDatabase(context.getDatabasePath(DB_NAME))} " +
            "legacyWrapperBefore=${wrappers[DatabaseKey.LEGACY_PREF_KEY] != null} " +
            "strictWrapperBefore=${wrappers[DatabaseKey.PREF_KEY] != null} before=${fileEvidence(before)}")
        launchAndCheck { database -> assertEquals(listOf("upstream installed history"), texts(database)) }
        assertEquals("ccc6cd0", marker.readText().trim())
        if (policy.failure != null) {
            assertFilesEqual(before)
            assertEquals("Failed upgrade changed a saved key wrapper", wrappers, wrapperSnapshot())
            record("installedUpgrade failClosed=true exactFilesPreserved=true wrappersPreserved=true packageDataPreserved=true")
        }
    }

    /** Optional host phase: add a PIN outside instrumentation, retain data, start a new process. */
    @Test fun retryPlaintextV20AfterHostAddsPin() = runBlocking {
        assertTrue("Host must add and unlock a PIN before this phase", AndroidDatabaseDeviceLock(context).secure)
        val evidence = File(context.filesDir, RETRY_EVIDENCE)
        assertTrue("Run the no-PIN plaintext upgrade first without clearing its data", evidence.isFile)
        val before = databaseFiles()
        assertEquals("History changed between the no-PIN failure and host PIN addition", evidence.readText(), fileEvidence(before))
        assertFalse(DatabaseKey.hasWrapper(Preferences(context)))
        assertTrue(DatabaseKey.isPlaintextDatabase(context.getDatabasePath(DB_NAME)))
        record("scenario=retryPlaintextV20AfterHostAddsPin before=${fileEvidence(before)}")
        launchAndCheck { database -> assertEquals(PLAINTEXT_HISTORY, texts(database)) }
        if (policy.failure != null) {
            assertFilesEqual(before)
            assertFalse(DatabaseKey.hasWrapper(Preferences(context)))
        }
    }

    private suspend fun launchAndCheck(checkHistory: suspend (MeshCoreDatabase) -> Unit) {
        val storage = AndroidStorage.get(context)
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            val state = storage.awaitSettled()
            record("storage outcome=${stateLabel(state)} expected=${policy.failure?.name ?: "Ready"}")
            val failure = policy.failure
            if (failure != null) {
                assertTrue("Storage unexpectedly opened: ${stateLabel(state)}", state is StorageOpenState.Unavailable)
                assertEquals(failure, (state as StorageOpenState.Unavailable).reason)
                assertEquals(failure.safeMessage, DatabaseKey.encryptionUnavailableReason)
                compose.onNodeWithText("Encrypted storage").assertExists()
                compose.onNodeWithText(failure.safeMessage).assertExists()
                // Foreground/recreation must not bypass a failed policy check.
                activity.recreate()
                val retried = storage.awaitSettled()
                assertTrue(retried is StorageOpenState.Unavailable)
                assertEquals(failure, (retried as StorageOpenState.Unavailable).reason)
                record("activity recreation outcome=${stateLabel(retried)}")
            } else {
                assertTrue("Supported device did not open: ${stateLabel(state)}", state is StorageOpenState.Ready)
                @Suppress("UNCHECKED_CAST")
                val ready = state as StorageOpenState.Ready<MeshCoreDatabase>
                assertTrue(ready.value.active)
                assertTrue(ready.value.value.isOpen)
                checkHistory(ready.value.value)
                assertNotNull(Preferences(context).getSealed(DatabaseKey.PREF_KEY))
                assertNull(Preferences(context).getSealed(DatabaseKey.LEGACY_PREF_KEY))
                assertNull(DatabaseKey.encryptionUnavailableReason)
                assertFalse("Plaintext database remained after a successful open", DatabaseKey.isPlaintextDatabase(context.getDatabasePath(DB_NAME)))
                if (Preferences(context).setupComplete) {
                    compose.onNodeWithContentDescription("Chats").assertExists()
                } else {
                    compose.onNodeWithText(SetupChecklist.TITLE).assertExists()
                }
                // Respect the process owner's open/close serialization while
                // checking the saved wrapper and history through a new session.
                val expected = texts(ready.value.value)
                storage.lock().await()
                assertFalse(ready.value.active)
                assertFalse(ready.value.value.isOpen)
                storage.unlock().await()
                val reopened = storage.awaitSettled()
                assertTrue("Reopen failed: ${stateLabel(reopened)}", reopened is StorageOpenState.Ready)
                @Suppress("UNCHECKED_CAST")
                val next = reopened as StorageOpenState.Ready<MeshCoreDatabase>
                assertTrue(next.value.generation > ready.value.generation)
                assertNotSame(ready.value.value, next.value.value)
                assertEquals(expected, texts(next.value.value))
                activity.recreate()
                assertTrue(storage.awaitSettled() is StorageOpenState.Ready)
                record("ready encrypted=true strictWrapper=true reopenedHistoryRows=${expected.size}")
            }
        }
        record("after=${fileEvidence(databaseFiles())}")
    }

    private suspend fun StorageReadiness<MeshCoreDatabase>.awaitSettled() = withTimeout(45_000) {
        state.first { it !is StorageOpenState.Opening }
    }

    /** Probe the actual framework/key property without using the production policy implementation. */
    private fun observePolicy(secure: Boolean): PolicyObservation {
        val setter = KeyGenParameterSpec.Builder::class.java.methods.firstOrNull {
            it.name == "setUnlockedDeviceRequired" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
        }
        val getter = KeyInfo::class.java.methods.firstOrNull { it.name == "isUnlockedDeviceRequired" && it.parameterTypes.isEmpty() }
        record("policy frameworkSetterPresent=${setter != null} keyInfoGetterPresent=${getter != null}")
        if (!secure) return PolicyObservation(StorageFailureReason.DEVICE_LOCK_NOT_CONFIGURED)
        if (getter == null) return PolicyObservation(StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE)
        checkNotNull(setter) { "KeyInfo exposes the authorization but its key-generation setter is absent" }
        val alias = KeystoreDatabaseKeyVault.KEY_ALIAS + ".test.compat." + UUID.randomUUID()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return try {
            val builder = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
            setter.invoke(builder, true)
            val generated = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(builder.build())
                generateKey()
            }
            val loaded = store.getKey(alias, null) as SecretKey
            val info = SecretKeyFactory.getInstance(loaded.algorithm, "AndroidKeyStore").getKeySpec(loaded, KeyInfo::class.java)
            val required = getter.invoke(info) == true
            val encrypt = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, generated) }
            val plaintext = ByteArray(32) { it.toByte() }
            val ciphertext = encrypt.doFinal(plaintext)
            val decrypted = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, loaded, GCMParameterSpec(128, encrypt.iv))
                doFinal(ciphertext)
            }
            assertArrayEquals("Independent Keystore roundtrip failed", plaintext, decrypted)
            record("policy generatedKey=true loadedKey=true reportedUnlockedDeviceRequired=$required cryptoRoundtrip=true")
            PolicyObservation(if (required) null else StorageFailureReason.DEVICE_LOCK_POLICY_UNAVAILABLE)
        } catch (failure: Exception) {
            record("policy probeUnexpectedFailure=${generateSequence<Throwable>(failure) { it.cause }.take(8).joinToString(" -> ") { it.javaClass.name }}")
            throw failure
        } finally {
            check(alias.startsWith(KeystoreDatabaseKeyVault.KEY_ALIAS + ".test.compat."))
            store.deleteEntry(alias)
        }
    }

    private fun requireFreshStorage() {
        assertTrue("Use fresh app data; tests never erase an existing database", databaseFiles().isEmpty())
        assertFalse("Use fresh app data; tests never erase an existing wrapper", DatabaseKey.hasWrapper(Preferences(context)))
        assertFalse("Use fresh app data; an upstream marker belongs to installedUpgradeRealStorage", File(context.filesDir, "compat-upgrade-seed.txt").exists())
    }

    private fun seedAuthenticPlaintextV20() {
        val baseline = InstrumentationRegistry.getInstrumentation().context.assets.open("legacy-room-v20.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        assertEquals(20, baseline.getInt("version"))
        assertEquals("f28417d4807147de131a206e6c4dfea1", baseline.getString("identityHash"))
        val scratch = File(context.cacheDir, "compat-v20-" + UUID.randomUUID()).apply { check(mkdir()) }
        val template = File(scratch, "upstream.db")
        try {
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(template, null).use { db ->
                val entities = baseline.getJSONArray("entities")
                for (index in 0 until entities.length()) {
                    val entity = entities.getJSONObject(index)
                    val table = entity.getString("tableName")
                    db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                    val indices = entity.getJSONArray("indices")
                    for (entry in 0 until indices.length()) db.execSQL(indices.getJSONObject(entry).getString("createSql").replace("\${TABLE_NAME}", table))
                }
                val queries = baseline.getJSONArray("setupQueries")
                for (index in 0 until queries.length()) db.execSQL(queries.getString(index))
                db.version = 20
                insertPlaintext(db, PLAINTEXT_HISTORY[0], 1)
            }
            android.database.sqlite.SQLiteDatabase.openDatabase(template.path, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE or android.database.sqlite.SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { live ->
                live.rawQuery("PRAGMA wal_autocheckpoint=0", null).use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
                insertPlaintext(live, PLAINTEXT_HISTORY[1], 2)
                val mainOnly = File(scratch, "main-only.db")
                template.copyTo(mainOnly)
                android.database.sqlite.SQLiteDatabase.openDatabase(mainOnly.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use {
                    assertEquals(listOf(PLAINTEXT_HISTORY[0]), plaintextTexts(it))
                }
                val target = context.getDatabasePath(DB_NAME)
                check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
                (listOf("") + SIDECARS).forEach { suffix ->
                    val source = File(template.path + suffix)
                    if (source.exists()) source.copyTo(File(target.path + suffix))
                }
            }
        } finally {
            check(scratch.parentFile == context.cacheDir && scratch.name.startsWith("compat-v20-"))
            scratch.deleteRecursively()
        }
    }

    private fun insertPlaintext(db: android.database.sqlite.SQLiteDatabase, text: String, order: Int) = db.execSQL(
        "INSERT INTO messages (selfKey,kind,peerKey,text,timestamp,receivedAt,outgoing,status,txtType,attempts,copies) VALUES (?,?,?,?,?,?,0,2,0,0,1)",
        arrayOf<Any>("compat-self", "dm", "compat-peer", text, order, order),
    )

    private fun assertPlaintextHistoryFromCopy(files: Map<String, ByteArray>) {
        val scratch = File(context.cacheDir, "compat-preserved-" + UUID.randomUUID()).apply { check(mkdir()) }
        try {
            files.filterKeys { it in listOf(DB_NAME, DB_NAME + "-wal", DB_NAME + "-shm", DB_NAME + "-journal") }
                .forEach { (name, bytes) -> File(scratch, name).writeBytes(bytes) }
            android.database.sqlite.SQLiteDatabase.openDatabase(File(scratch, DB_NAME).path, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { assertEquals(PLAINTEXT_HISTORY, plaintextTexts(it)) }
        } finally {
            check(scratch.parentFile == context.cacheDir && scratch.name.startsWith("compat-preserved-"))
            scratch.deleteRecursively()
        }
    }

    private fun message(text: String) = MessageEntity(selfKey = "compat-self", kind = "dm", peerKey = "compat-peer",
        senderName = null, text = text, timestamp = System.currentTimeMillis(), receivedAt = System.currentTimeMillis(),
        outgoing = false, status = MessageStatus.Delivered.ordinal, ackHash = null, contentKey = null, snr = null)

    private fun plaintextTexts(db: android.database.sqlite.SQLiteDatabase) = db.rawQuery("SELECT text FROM messages ORDER BY receivedAt", null).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

    private fun texts(db: MeshCoreDatabase) = db.openHelper.writableDatabase.query("SELECT text FROM messages ORDER BY receivedAt").use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

    private fun wrapperSnapshot() = listOf(DatabaseKey.PREF_KEY, DatabaseKey.LEGACY_PREF_KEY)
        .associateWith { Preferences(context).getSealed(it) }

    private fun databaseFiles(): Map<String, ByteArray> {
        val parent = context.getDatabasePath(DB_NAME).parentFile ?: error("Missing database parent")
        if (!parent.exists()) return emptyMap()
        return parent.walkTopDown().filter { it.isFile && it.relativeTo(parent).path.startsWith(DB_NAME) }
            .associate { it.relativeTo(parent).path to it.readBytes() }
    }

    private fun assertFilesEqual(before: Map<String, ByteArray>) {
        val after = databaseFiles()
        assertEquals("Database family changed", before.keys, after.keys)
        before.forEach { (name, bytes) -> assertArrayEquals("Database file changed: $name", bytes, after[name]) }
    }

    private fun fileEvidence(files: Map<String, ByteArray>) = files.toSortedMap().entries.joinToString(";") { (name, bytes) ->
        "$name:${bytes.size}:${MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }}"
    }

    private fun stateLabel(state: StorageOpenState<MeshCoreDatabase>): String = when (state) {
        is StorageOpenState.Unavailable -> "Unavailable(${state.reason.name})"
        is StorageOpenState.Ready -> "Ready"
        StorageOpenState.Locked -> "Locked"
        StorageOpenState.Opening -> "Opening"
    }

    private fun record(message: String) {
        Log.i("MeshCoreCompat", message)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "MeshCoreCompat $message\n")
        })
    }

    private data class PolicyObservation(val failure: StorageFailureReason?)
    private companion object {
        const val DB_NAME = "meshcore.db"
        const val RETRY_EVIDENCE = "compat-plaintext-before-pin.txt"
        const val FRESH_RETRY_EVIDENCE = "compat-fresh-before-pin.txt"
        const val CREDENTIAL_EVIDENCE = "compat-credential-transition.json"
        val SIDECARS = listOf("-wal", "-shm", "-journal")
        val PLAINTEXT_HISTORY = listOf("upstream v20 main-file history", "upstream v20 WAL-only history")
    }
}
