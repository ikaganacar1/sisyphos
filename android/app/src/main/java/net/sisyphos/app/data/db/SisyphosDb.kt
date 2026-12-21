package net.sisyphos.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction

/** Room schema v2 (A11; v2 added `sync.needs_resync`). The server is the source of truth, so a schema change may drop the cache. */
@Database(
    entities = [ConversationEntity::class, MessageEntity::class, RunEntity::class, SyncEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class SisyphosDb : RoomDatabase() {
    abstract fun conversations(): ConversationDao
    abstract fun messages(): MessageDao
    abstract fun runs(): RunDao
    abstract fun sync(): SyncDao

    companion object {
        fun open(context: Context): SisyphosDb =
            Room.databaseBuilder(context.applicationContext, SisyphosDb::class.java, "sisyphos.db")
                .fallbackToDestructiveMigration(true)
                .build()
    }
}

/**
 * Runs a block in one database transaction. The sink and the repositories go through this interface
 * so JVM tests can use fake DAOs.
 */
interface TransactionRunner {
    suspend fun <T> run(block: suspend () -> T): T
}

class RoomTransactionRunner(private val db: SisyphosDb) : TransactionRunner {
    override suspend fun <T> run(block: suspend () -> T): T = db.withTransaction { block() }
}
