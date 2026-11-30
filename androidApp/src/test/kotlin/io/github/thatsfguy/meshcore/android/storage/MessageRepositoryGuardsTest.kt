package io.github.thatsfguy.meshcore.android.storage

import io.github.thatsfguy.meshcore.model.Channel

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.thatsfguy.meshcore.android.StorageSession
import io.github.thatsfguy.meshcore.engine.MeshCoreEngine
import io.github.thatsfguy.meshcore.engine.MeshEvent
import io.github.thatsfguy.meshcore.engine.RadioSnapshot
import io.github.thatsfguy.meshcore.platform.AndroidCryptoProvider
import io.github.thatsfguy.meshcore.protocol.BufferWriter
import io.github.thatsfguy.meshcore.protocol.Codes
import io.github.thatsfguy.meshcore.transport.IncomingFrame
import io.github.thatsfguy.meshcore.transport.Transport
import io.github.thatsfguy.meshcore.transport.TransportState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The guards in [MessageRepository] that decide whether a message is
 * stored at all.
 *
 * Every one of these failed silently: no crash, no log, just a row that
 * never appeared. That is the shape worth pinning — a suite that only
 * exercised the happy path passed against all three bugs.
 */
@RunWith(RobolectricTestRunner::class)
class MessageRepositoryGuardsTest {

    @Test
    fun valueOnlyCliRepliesAreOmittedWithoutAnyPriorRequestContext() = runTest {
        val repository = repo(backgroundScope)
        repository.selfKey = selfHex
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })
        val secret = MeshEvent.DirectMessageReceived(
            senderPrefixHex = peer.copyOfRange(0, 6).joinToString("") { "%02x".format(it) },
            senderKeyHex = null, text = "> hunter2", timestamp = 1_700_000_100L,
            txtType = Codes.TXT_TYPE_CLI_DATA, snr = null,
        )
        repository.handle(engine, secret)
        assertEquals(0, db.messages().countAll(selfHex))
        repository.handle(engine, secret.copy(text = "OK - mac: C4:DE:E2:9A:87:E1", suppressHistory = false))
        assertEquals(1, db.messages().countAll(selfHex))
    }

    @Test
    fun bufferedMessagesStayWithTheirOriginAfterTheRadioChanges() = runTest {
        val repository = repo(backgroundScope)
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })
        val first = MinimalRadio(self)
        engine.attach(first)
        first.connect()
        while (engine.selfInfo.value == null) yield()
        val origin = engine.currentRadioSnapshot()
        val otherKey = ByteArray(32) { 0x22 }
        val otherHex = otherKey.joinToString("") { "%02x".format(it) }
        val next = MinimalRadio(otherKey)
        engine.attach(next)
        next.connect()
        while (engine.selfInfo.value == null) yield()
        repository.selfKey = otherHex
        var notifications = 0
        repository.onNewMessage = { _, _, _, _ -> notifications++ }

        repository.handle(engine, MeshEvent.DirectMessageReceived(
            senderPrefixHex = peer.copyOfRange(0, 6).joinToString("") { "%02x".format(it) },
            senderKeyHex = null, text = "drained before switching", timestamp = 1_700_000_100L,
            txtType = Codes.TXT_TYPE_PLAIN, snr = null,
        ), origin)

        assertEquals(1, db.messages().countAll(selfHex))
        assertEquals(0, db.messages().countAll(otherHex))
        assertEquals(0, notifications, "a buffered message must not preview as the newly selected radio")
    }

    @Test
    fun aDelayedChannelsSyncedCannotEraseTheReplacementRadiosHistory() = runTest {
        val repository = repo(backgroundScope)
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })
        val first = MinimalRadio(self)
        engine.attach(first)
        first.connect()
        while (engine.selfInfo.value == null) yield()
        val origin = engine.currentRadioSnapshot().copy(channels = emptyList(), channelsKnown = true)
        val otherKey = ByteArray(32) { 0x22 }
        val otherHex = otherKey.joinToString("") { "%02x".format(it) }
        val next = MinimalRadio(otherKey)
        engine.attach(next)
        next.connect()
        while (engine.selfInfo.value == null) yield()
        repository.selfKey = otherHex
        db.channels().upsert(ChannelEntity(selfKey = otherHex, idx = 0, name = "B", pskSealed = ByteArray(0)))
        repository.recordOutgoingChannel(0, "B", "keep this history", 1_700_000_000L, "history-b", self = otherHex)

        repository.handle(engine, MeshEvent.ChannelsSynced, origin)
        assertEquals(1, db.messages().countAll(otherHex))
        assertEquals(1, db.channels().allOnce(otherHex).size)

        // A current, authoritative empty list still reconciles normally.
        repository.handle(engine, MeshEvent.ChannelsSynced,
            engine.currentRadioSnapshot().copy(channels = emptyList(), channelsKnown = true))
        assertEquals(0, db.messages().countAll(otherHex))
        assertTrue(db.channels().allOnce(otherHex).isEmpty())
    }

    @Test
    fun aSendBeforeTheNewRadioIdentifiesItselfNeverUsesThePreviousSelfKey() = runTest {
        val repository = repo(backgroundScope)
        repository.selfKey = selfHex
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })
        val next = MinimalRadio(ByteArray(32) { 0x22 })
        engine.attach(next)
        var rejection: String? = null
        repository.log = { rejection = it }

        repository.sendDirectWithRetry(engine, peer.joinToString("") { "%02x".format(it) }, "wrong actor")

        assertEquals(0, db.messages().countAll(selfHex))
        assertTrue(rejection.orEmpty().contains("not identified"))
        assertTrue(next.sentFrames.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun switchingRadiosDuringAckWaitStopsTheServiceOwnedRetryLoop() = runTest {
        val repository = repo(backgroundScope)
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })
        val first = MinimalRadio(self)
        engine.attach(first)
        runCurrent()
        first.pushIdentity()
        runCurrent()
        repository.selfKey = selfHex
        first.acceptMessages = true
        val sending = launch {
            repository.sendDirectWithRetry(engine, peer.joinToString("") { "%02x".format(it) }, "one radio only")
        }
        while (first.sentFrames.none { (it[0].toInt() and 0xFF) == Codes.CMD_SEND_TXT_MSG }) yield()
        runCurrent()
        val otherKey = ByteArray(32) { 0x22 }
        val otherHex = otherKey.joinToString("") { "%02x".format(it) }
        val next = MinimalRadio(otherKey)
        engine.attach(next)
        runCurrent()
        next.pushIdentity()
        runCurrent()
        repository.selfKey = otherHex
        advanceTimeBy(60_000)
        runCurrent()
        sending.join()

        assertTrue(sending.isCancelled)
        assertEquals(1, first.sentFrames.count { (it[0].toInt() and 0xFF) == Codes.CMD_SEND_TXT_MSG })
        assertTrue(next.sentFrames.isEmpty(), "a retry or path-reset command moved to radio B")
        assertEquals(1, db.messages().countAll(selfHex))
        assertEquals(0, db.messages().countAll(otherHex))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun revocationAwaitsAnExternalRepositoryCallerAndPreventsItsLateInsert() = runTest {
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        val session = StorageSession(1, db)
        val vault = object : SecretVault {
            override suspend fun seal(plaintext: ByteArray): ByteArray {
                entered.complete(Unit)
                try { awaitCancellation() } finally { withContext(NonCancellable) { cleanup.await() } }
            }
            override suspend fun unseal(sealed: ByteArray) = sealed
        }
        val repository = MessageRepository(db, SecretsRepository(prefs, vault),
            session.consumerScope(StandardTestDispatcher(testScheduler)), session)
        val caller = launch { repository.persistChannel(selfHex, Channel(0, "private", ByteArray(16))) }
        entered.await()
        session.revoke()
        val stopped = async { session.awaitStopped() }
        runCurrent()
        assertFalse(stopped.isCompleted)
        cleanup.complete(Unit)
        stopped.await()
        caller.join()
        assertTrue(db.channels().allOnce(selfHex).isEmpty())
        var rejected = false
        try { repository.messageById(1) } catch (_: CancellationException) { rejected = true }
        assertTrue(rejected)
    }

    private val self = ByteArray(32) { 0x11 }
    private val selfHex = self.joinToString("") { "%02x".format(it) }
    private val peer = ByteArray(32) { (it + 40).toByte() }

    private lateinit var db: MeshCoreDatabase
    private lateinit var prefs: Preferences

    /**
     * The smallest radio that gets the engine to SELF_INFO. Everything
     * after the handshake's first step goes unanswered on purpose — the
     * engine's own timeouts are virtual under runTest, and the only
     * state these tests need is [MeshCoreEngine.selfInfo].
     */
    private class MinimalRadio(private val selfKey: ByteArray) : Transport {
        override val state = MutableStateFlow(TransportState.Disconnected)
        private val _incoming = MutableSharedFlow<IncomingFrame>(extraBufferCapacity = 64)
        override val incoming: Flow<IncomingFrame> = _incoming.asSharedFlow()
        val sentFrames = ArrayList<ByteArray>()
        var acceptMessages = false

        override suspend fun connect() { state.value = TransportState.Connected }
        override suspend fun disconnect() { state.value = TransportState.Disconnected }

        override suspend fun send(frame: ByteArray) {
            sentFrames += frame
            if ((frame[0].toInt() and 0xFF) == Codes.CMD_APP_START) push(selfInfoFrame(selfKey))
            if (acceptMessages && (frame[0].toInt() and 0xFF) == Codes.CMD_SEND_TXT_MSG) {
                val reply = BufferWriter()
                reply.writeByte(Codes.RESP_CODE_SENT)
                reply.writeByte(0)
                reply.writeUInt32LE(0xABCD1234L)
                reply.writeUInt32LE(3_000L)
                push(reply.toBytes())
            }
        }

        fun pushIdentity() = push(selfInfoFrame(selfKey))

        fun push(frame: ByteArray) {
            check(_incoming.tryEmit(IncomingFrame(frame)))
        }

        private fun selfInfoFrame(pubKey: ByteArray): ByteArray {
            val w = BufferWriter()
            w.writeByte(Codes.RESP_CODE_SELF_INFO)
            w.writeByte(Codes.ADV_TYPE_CHAT)
            w.writeByte(22); w.writeByte(30)
            w.writeBytes(pubKey)
            w.writeInt32LE(0); w.writeInt32LE(0)
            w.writeByte(1); w.writeByte(1); w.writeByte(0); w.writeByte(1)
            w.writeUInt32LE(910_525L); w.writeUInt32LE(250_000L)
            w.writeByte(9); w.writeByte(5)
            w.writeString("MyNode"); w.writeByte(0)
            return w.toBytes()
        }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, MeshCoreDatabase::class.java)
            .allowMainThreadQueries().build()
        context.getSharedPreferences("meshcore_prefs", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        prefs = Preferences(context)
    }

    @After
    fun tearDown() = db.close()

    private fun repo(scope: CoroutineScope, vault: SecretVault = WorkingVault()) =
        MessageRepository(db, SecretsRepository(prefs, vault), scope)

    /** Seals by prefixing a marker; enough to prove a round trip. */
    private class WorkingVault : SecretVault {
        override suspend fun seal(plaintext: ByteArray) = byteArrayOf(1) + plaintext
        override suspend fun unseal(sealed: ByteArray) = sealed.copyOfRange(1, sealed.size)
    }

    /** A device whose Keystore rejects every key spec. */
    private class DeadVault : SecretVault {
        override suspend fun seal(plaintext: ByteArray): ByteArray = error("no keystore")
        override suspend fun unseal(sealed: ByteArray): ByteArray = error("no keystore")
    }

    // ------------------------------------------------------------------
    // The self-key race
    // ------------------------------------------------------------------

    @Test
    fun anInboundMessageIsStoredBeforeTheServiceAssignsTheSelfKey() = runTest {
        // MessageRepository.selfKey is written by the SERVICE, from a
        // different coroutine collecting the same flow. handle() used to
        // read that field directly and return when it was still empty,
        // so a message arriving before the service caught up was
        // dropped — not deferred, dropped. resolveSelfKey exists for
        // exactly this and was used by the other three collectors but
        // not by this one.
        //
        // handle() is called DIRECTLY rather than through the engine's
        // event flow: driving it through two collectors and a Room
        // insert on Room's own executor made the assertion race the
        // write, and the test flaked. A test for a race must not have
        // one of its own.
        val radio = MinimalRadio(self)
        val repository = repo(backgroundScope)
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })
        engine.attach(radio)
        radio.connect()
        while (engine.selfInfo.value == null) yield()

        // The race, reproduced exactly: the engine knows who we are,
        // the repository field does not.
        assertEquals("", repository.selfKey)
        repository.handle(
            engine,
            MeshEvent.DirectMessageReceived(
                senderPrefixHex = peer.copyOfRange(0, 6).joinToString("") { "%02x".format(it) },
                senderKeyHex = null,
                text = "hello there",
                timestamp = 1_700_000_100L,
                txtType = Codes.TXT_TYPE_PLAIN,
                snr = null,
            ),
        )

        assertEquals(1, db.messages().countAll(selfHex), "the message was dropped, not stored")
        assertEquals(0, db.messages().countAll(""), "and not filed under an empty key")
    }

    @Test
    fun aMessageIsStillStoredOnceTheServiceHasAssignedTheSelfKey() = runTest {
        // Positive control: the fallback must not be the only path that
        // works, or an engine that never reports SELF_INFO would look
        // fine here and store nothing in the field.
        val repository = repo(backgroundScope)
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })
        repository.selfKey = selfHex

        repository.handle(
            engine,
            MeshEvent.DirectMessageReceived(
                senderPrefixHex = peer.copyOfRange(0, 6).joinToString("") { "%02x".format(it) },
                senderKeyHex = null,
                text = "second",
                timestamp = 1_700_000_200L,
                txtType = Codes.TXT_TYPE_PLAIN,
                snr = null,
            ),
        )

        assertEquals(1, db.messages().countAll(selfHex))
    }

    // ------------------------------------------------------------------
    // A Keystore that cannot seal
    // ------------------------------------------------------------------

    @Test
    fun aChannelSurvivesAVaultThatCannotSealItsKey() = runTest {
        // `sealPsk(...) ?: return` dropped the whole ROW, not just the
        // cached key — so on a device whose Keystore rejects every spec
        // the channel vanished from Chats entirely. Losing the cached
        // PSK is acceptable (the radio still holds it); losing the
        // channel is not.
        val repository = repo(backgroundScope, DeadVault())
        repository.selfKey = selfHex

        repository.persistChannel(
            selfHex,
            io.github.thatsfguy.meshcore.model.Channel(0, "Public", ByteArray(16) { 7 }),
        )

        val row = db.channels().byIdx(selfHex, 0)
        assertNotNull(row, "the channel row was dropped with the key")
        assertEquals("Public", row.name)
        assertEquals(0, row.pskSealed.size, "nothing may be stored in the clear")
    }

    @Test
    fun aWorkingVaultStillSealsTheKey() {
        // Positive control: the fallback above must not be what happens
        // on a healthy device.
        runTest {
            val repository = repo(backgroundScope)
            repository.persistChannel(
                selfHex,
                io.github.thatsfguy.meshcore.model.Channel(1, "somechannel", ByteArray(16) { 9 }),
            )
            val row = db.channels().byIdx(selfHex, 1)
            assertNotNull(row)
            assertTrue(row.pskSealed.isNotEmpty(), "a working vault must seal")
        }
    }

    @Test
    fun aSecretThatCannotBeSealedIsReportedNotSilentlyDropped() {
        // SecretsRepository returns false rather than throwing, and the
        // callers used to ignore it — which is how "Save password" came
        // to do nothing at all on affected devices.
        runTest {
            val secrets = SecretsRepository(prefs, DeadVault())
            assertEquals(false, secrets.storeLoginPassword("aa".repeat(32), "hunter2"))
            assertEquals(false, secrets.storeCommunitySecret("bb".repeat(32), ByteArray(32)))
            assertNull(secrets.loginPassword("aa".repeat(32)))
            // And nothing reached storage in the clear.
            assertTrue(prefs.sealedKeys("login_").isEmpty())
        }
    }

    // ------------------------------------------------------------------
    // The guard that never fired
    // ------------------------------------------------------------------

    @Test
    fun aRepeatSightingWithNoSelfKeyIsIgnored() {
        // `val self = selfKey ?: return` was elvis on a non-null String,
        // so the guard never fired and the query ran against "".
        runTest {
            val repository = repo(backgroundScope)
            repository.selfKey = ""
            repository.noteDirectRepeat(destHash = 0x11, pathHex = "b389", width = 2)
            assertEquals(0, db.messages().countAll(""))
        }
    }

    // ------------------------------------------------------------------
    // The radio dropping a contact on its own
    // ------------------------------------------------------------------

    private fun contactRow(keyHex: String, name: String) = ContactEntity(
        selfKey = selfHex, keyHex = keyHex, name = name, type = Codes.ADV_TYPE_REPEATER,
        flags = 0, pathLen = 0, latitude = null, longitude = null,
        lastSeen = 1_700_000_000L, lastModified = 1_700_000_000L,
    )

    private fun neighbourRow(repeaterKey: String) = NeighbourEntity(
        selfKey = selfHex, repeaterKey = repeaterKey, keyPrefixHex = "b389",
        snr = 12.0, heardSecondsAgo = 60, collectedAt = 1L,
    )

    @Test
    fun aContactTheRadioOverwroteLeavesTheStoreAndTakesItsLinesWithIt() = runTest {
        // The contacts collector only ever upserts, so a row the radio
        // dropped would outlive the contact — on the Nodes list, and as
        // neighbour lines on the map from a node with no pin. The other
        // row is the control: a handler that cleared the table passes
        // a one-row test.
        val gone = peer.joinToString("") { "%02x".format(it) }
        val kept = ByteArray(32) { 0x55 }.joinToString("") { "%02x".format(it) }
        db.contacts().upsertAll(listOf(contactRow(gone, "gone"), contactRow(kept, "kept")))
        db.neighbours().upsertAll(listOf(neighbourRow(gone), neighbourRow(kept)))
        val repository = repo(backgroundScope)
        repository.selfKey = selfHex
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })

        repository.handle(engine, MeshEvent.ContactDeletedByRadio(gone))

        assertEquals(listOf("kept"), db.contacts().allOnce(selfHex).map { it.name })
        assertTrue(db.neighbours().forRepeater(selfHex, gone).isEmpty())
        assertEquals(1, db.neighbours().forRepeater(selfHex, kept).size)
    }

    @Test
    fun aCompleteListPrunesWhatTheRadioNoLongerHolds() = runTest {
        // Overwrites made while no phone was connected send no push, so
        // a complete sweep is the only way the store finds out. Three
        // rows: one the radio still holds (kept), one it dropped
        // (pruned, with its neighbour lines), and one it dropped that
        // carries an OTA address (kept — see the next test).
        val held = "aa".repeat(32)
        val dropped = "bb".repeat(32)
        val flashed = "cc".repeat(32)
        db.contacts().upsertAll(
            listOf(
                contactRow(held, "held"),
                contactRow(dropped, "dropped"),
                contactRow(flashed, "flashed").copy(otaAddress = "C8:2E:18:0A:11:22"),
            ),
        )
        db.neighbours().upsertAll(listOf(neighbourRow(dropped), neighbourRow(held)))
        val repository = repo(backgroundScope)
        repository.selfKey = selfHex
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })

        repository.handle(engine, MeshEvent.ContactListComplete(setOf(held)))

        assertEquals(
            setOf("held", "flashed"),
            db.contacts().allOnce(selfHex).map { it.name }.toSet(),
        )
        assertTrue(db.neighbours().forRepeater(selfHex, dropped).isEmpty())
        assertEquals(1, db.neighbours().forRepeater(selfHex, held).size)
    }

    @Test
    fun aNodeWithAnOtaAddressOutlivesItsEviction() = runTest {
        // A node stuck in its bootloader has stopped advertising, which
        // is exactly how it gets evicted — and the recorded address is
        // how it is found again. Both radio-side paths must keep it,
        // with everything else on the row.
        val flashed = "cc".repeat(32)
        val row = contactRow(flashed, "flashed")
            .copy(otaAddress = "C8:2E:18:0A:11:22", updateModeSince = 1_700_000_050L)
        db.contacts().upsertAll(listOf(row))
        val repository = repo(backgroundScope)
        repository.selfKey = selfHex
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })

        repository.handle(engine, MeshEvent.ContactDeletedByRadio(flashed))
        repository.handle(engine, MeshEvent.ContactListComplete(emptySet()))

        assertEquals(listOf(row), db.contacts().allOnce(selfHex))
    }

    @Test
    fun anEmptyCompleteListEmptiesTheStore() = runTest {
        // A reset radio holds nothing. Gating on a non-empty list is how
        // channels once kept stale rows for ever.
        db.contacts().upsertAll(listOf(contactRow("aa".repeat(32), "a"), contactRow("bb".repeat(32), "b")))
        val repository = repo(backgroundScope)
        repository.selfKey = selfHex
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })

        repository.handle(engine, MeshEvent.ContactListComplete(emptySet()))

        assertTrue(db.contacts().allOnce(selfHex).isEmpty())
    }

    @Test
    fun anotherRadiosContactsAreNotPruned() = runTest {
        // Rows are scoped by the attached radio. Reconciling one radio's
        // list must not touch a second radio's cache.
        val otherRadio = "ee".repeat(32)
        db.contacts().upsertAll(listOf(contactRow("aa".repeat(32), "mine").copy(selfKey = otherRadio)))
        val repository = repo(backgroundScope)
        repository.selfKey = selfHex
        val engine = MeshCoreEngine(backgroundScope, AndroidCryptoProvider(), { 1_700_000_000L })

        repository.handle(engine, MeshEvent.ContactListComplete(emptySet()))

        assertEquals(1, db.contacts().allOnce(otherRadio).size)
    }
}
