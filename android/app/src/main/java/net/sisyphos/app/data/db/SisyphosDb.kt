package net.sisyphos.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction

/**
 * Room schema v4 (A11; v2 added `sync.needs_resync`, v3 the tool journal and history marks, v4 the quota receipts). The server is the source
 * of truth, so a schema change may drop the cache.
 *
 * P4b gate: before a critical tool ships, tool_journal needs a real migration. A destructive bump forgets `executing`
 * rows, and with them the knowledge that a critical action may already have happened (and a destructive
 * bump of `tool_quota` forgets the hour's count).
 */
@Database(
    entities = [
        ConversationEntity::class, MessageEntity::class, RunEntity::class, SyncEntity::class,
        JournalEntity::class, HistoryMarkEntity::class, QuotaEntity::class,
    ],
    version = 4,
    exportSchema = false,
)
abstract class SisyphosDb : RoomDatabase() {
    abstract fun conversations(): ConversationDao
    abstract fun messages(): MessageDao
    abstract fun runs(): RunDao
    abstract fun sync(): SyncDao
    abstract fun journal(): JournalDao
    abstract fun history(): HistoryDao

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
