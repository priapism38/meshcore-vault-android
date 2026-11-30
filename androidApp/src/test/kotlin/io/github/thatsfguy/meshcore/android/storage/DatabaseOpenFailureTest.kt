package io.github.thatsfguy.meshcore.android.storage

import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDiskIOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatabaseOpenFailureTest {
    @Test fun failedIntegrityResultsRequireRecovery() {
        listOf(emptyList(), listOf("page error"), listOf("ok", "another error")).forEach { rows ->
            android.database.MatrixCursor(arrayOf("quick_check")).use { cursor ->
                rows.forEach { cursor.addRow(arrayOf(it)) }
                val error = assertFailsWith<StorageUnavailableException> { MeshCoreDatabase.requireQuickCheck(cursor) }
                assertEquals(StorageFailureReason.DATABASE_REJECTED, error.reason)
                assertFalse(error.reason.canRetry)
            }
        }
    }

    @Test fun nativeAndDatabaseFailuresKeepDiagnosticsOutOfUserMessages() {
        val privateDetail = "/data/user/0/private-detail"
        listOf(
            UnsatisfiedLinkError(privateDetail) to StorageFailureReason.NATIVE_LIBRARY_UNAVAILABLE,
            SQLiteDatabaseCorruptException(privateDetail) to StorageFailureReason.DATABASE_REJECTED,
            SQLiteDiskIOException(privateDetail) to StorageFailureReason.UNKNOWN,
            IllegalStateException(privateDetail) to StorageFailureReason.UNKNOWN,
        ).forEach { (cause, reason) ->
            val failure = MeshCoreDatabase.classifyOpenFailure(cause)
            assertEquals(reason, failure.reason)
            assertSame(cause, failure.cause)
            assertFalse(failure.message.orEmpty().contains(privateDetail))
        }
    }
}
