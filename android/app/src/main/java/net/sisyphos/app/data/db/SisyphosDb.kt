package net.sisyphos.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room schema v6 (A11; v2 added `sync.needs_resync`, v3 the tool journal and history marks, v4 the quota receipts,
 * v5 `messages.external` and `messages.tainted` and the drafts table, v6 `messages.server` and `messages.health_json`). Every step from v2 on has a real migration ([MIGRATION_2_3] and the ones after it) and
 * no destructive fallback applies from v2 on: unsent messages exist only on the phone, and the tool journal knows
 * whether a critical action may already have happened. Only v1 (a development build, never released) is dropped.
 * The schemas are exported to `app/schemas`; add the next version's file with every bump and a migration test.
 */
@Database(
    entities = [
        ConversationEntity::class, MessageEntity::class, RunEntity::class, SyncEntity::class,
        JournalEntity::class, HistoryMarkEntity::class, QuotaEntity::class, DraftEntity::class,
    ],
    version = 6,
    exportSchema = true,
)
abstract class SisyphosDb : RoomDatabase() {
    abstract fun conversations(): ConversationDao
    abstract fun messages(): MessageDao
    abstract fun runs(): RunDao
    abstract fun sync(): SyncDao
    abstract fun journal(): JournalDao
    abstract fun history(): HistoryDao
    abstract fun drafts(): DraftDao

    companion object {
        fun open(context: Context): SisyphosDb =
            Room.databaseBuilder(context.applicationContext, SisyphosDb::class.java, "sisyphos.db")
                .addMigrations(*MIGRATIONS)
                .fallbackToDestructiveMigrationFrom(true, 1)
                .build()
    }
}

/** v2 to v3: the `tools` flag of an outgoing message, the tool journal and the history marks (plan P4a T19, T20). */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `messages` ADD COLUMN `tools` INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `tool_journal` (`proposal_id` TEXT NOT NULL, `run_id` TEXT NOT NULL, " +
                "`conversation_id` TEXT NOT NULL, `assistant_message_id` TEXT NOT NULL, `tool` TEXT NOT NULL, " +
                "`args_json` TEXT NOT NULL, `risk` TEXT NOT NULL, `reason` TEXT NOT NULL, `forced_ask` INTEGER NOT NULL, " +
                "`decision` TEXT, `state` TEXT NOT NULL, `report_status` TEXT, `result_json` TEXT, " +
                "`reported` INTEGER NOT NULL, `received_at` INTEGER NOT NULL, `deadline_at` INTEGER NOT NULL, " +
                "`updated_at` INTEGER NOT NULL, PRIMARY KEY(`proposal_id`))",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_tool_journal_conversation_id` ON `tool_journal` (`conversation_id`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_tool_journal_state` ON `tool_journal` (`state`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `history_marks` (`conversation_id` TEXT NOT NULL, PRIMARY KEY(`conversation_id`))")
    }
}

/** v3 to v4: the hourly quota receipts. */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `tool_quota` (`proposal_id` TEXT NOT NULL, `received_at` INTEGER NOT NULL, " +
                "PRIMARY KEY(`proposal_id`))",
        )
    }
}

/**
 * v4 to v5: the `external` flag of an outgoing message (text from another app or pasted), the gateway's `tainted`
 * mark of a message, and the drafts table. Version 5 had not left the development machine when the last two came in.
 */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `messages` ADD COLUMN `external` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `messages` ADD COLUMN `tainted` INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `drafts` (`conversation_id` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                "`external` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`conversation_id`))",
        )
    }
}

/** v5 to v6: questions about the server, and the doctor's report their answers were written with. */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `messages` ADD COLUMN `server` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `messages` ADD COLUMN `health_json` TEXT")
    }
}

/** Room chains these, so a phone on v2 reaches the newest version through all of them and one on v5 through the last. */
val MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)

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
