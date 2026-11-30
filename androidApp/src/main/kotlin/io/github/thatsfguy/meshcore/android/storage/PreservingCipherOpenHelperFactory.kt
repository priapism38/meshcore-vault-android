package io.github.thatsfguy.meshcore.android.storage

import androidx.sqlite.db.SupportSQLiteOpenHelper
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper

/** SQLCipher's stock Room factory installs a corruption handler that deletes files. */
internal class PreservingCipherOpenHelperFactory(private val password: ByteArray) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        object : SQLiteOpenHelper(
            configuration.context, configuration.name, password, null,
            configuration.callback.version, 0, preserveDatabaseOnCorruption, null, false,
        ) {
            override fun onCreate(db: SQLiteDatabase) = configuration.callback.onCreate(db)
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
                configuration.callback.onUpgrade(db, oldVersion, newVersion)
            override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
                configuration.callback.onDowngrade(db, oldVersion, newVersion)
            override fun onConfigure(db: SQLiteDatabase) = configuration.callback.onConfigure(db)
            override fun onOpen(db: SQLiteDatabase) = configuration.callback.onOpen(db)
        }
}

internal val preserveDatabaseOnCorruption = DatabaseErrorHandler { _, exception ->
    // Throwing also prevents SQLiteDatabase.open() from retrying creation after
    // its corruption callback. Never call Room's destructive default callback.
    throw exception
}
