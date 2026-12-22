package net.sisyphos.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The real migrations against real SQLite. An old database is built from the schema Room exported for that version
 * (`app/schemas`, written by the build when that version was current), filled with rows, and then opened by the
 * real [SisyphosDb]: Room runs the migrations and validates the result against the current entities, so a column
 * or index that a migration forgets fails the open. No row of any table may be lost on the way.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "migration-test"

    /** Creates the database file as it was at [version] (Gradle runs unit tests in the module directory). */
    private fun oldDatabase(version: Int, fill: SQLiteDatabase.() -> Unit) {
        val schema = Json.parseToJsonElement(File("schemas/${SisyphosDb::class.java.name}/$version.json").readText())
            .jsonObject["database"]!!.jsonObject
        context.deleteDatabase(name)
        val db = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name), null)
        try {
            for (entity in schema["entities"]!!.jsonArray.map { it.jsonObject }) {
                val table = entity["tableName"]!!.jsonPrimitive.content
                val statements = listOf(entity["createSql"]!!.jsonPrimitive.content) +
                    (entity["indices"]?.jsonArray ?: emptyList()).map { it.jsonObject["createSql"]!!.jsonPrimitive.content }
                for (sql in statements) db.execSQL(sql.replace("\${TABLE_NAME}", table))
            }
            db.fill()
            db.version = version
        } finally {
            db.close()
        }
    }

    private fun open(): SisyphosDb = Room.databaseBuilder(context, SisyphosDb::class.java, name)
        .addMigrations(*MIGRATIONS).fallbackToDestructiveMigrationFrom(true, 1).build()

    private fun SQLiteDatabase.baseRows(withTools: Boolean) {
        execSQL("INSERT INTO conversations VALUES ('c1', 'T', 'm', '2026-12-01', '2026-12-02', 0)")
        val toolsColumn = if (withTools) ", tools" else ""
        // an unsent message and one that gave up on the network: such rows exist only on the phone
        execSQL(
            "INSERT INTO messages (id, conversation_id, role, text, status, model, sources_json, attachments_json, " +
                "error_code, error_message, run_id, created_at, client_msg_id, web$toolsColumn, finish_reason) VALUES " +
                "('K1', 'c1', 'user', 'gönderilmemiş', 'sending', 'm', '[]', '[\"up1\"]', NULL, NULL, NULL, " +
                "'2026-12-02T10:00:00.000Z', 'K1', 1${if (withTools) ", 1" else ""}, NULL)",
        )
        execSQL(
            "INSERT INTO messages (id, conversation_id, role, text, status, model, sources_json, attachments_json, " +
                "error_code, error_message, run_id, created_at, client_msg_id, web$toolsColumn, finish_reason) VALUES " +
                "('K2', 'c1', 'user', 'ağ hatası', 'send_failed', NULL, '[]', '[]', 'network', NULL, NULL, " +
                "'2026-12-02T10:00:01.000Z', 'K2', 0${if (withTools) ", 0" else ""}, NULL)",
        )
        execSQL("INSERT INTO runs VALUES ('r1', 'c1', 'a1', 'generating', '', 'running')")
        execSQL("INSERT INTO sync VALUES (1, 41, 1)")
    }

    private fun SQLiteDatabase.journalRow() = execSQL(
        "INSERT INTO tool_journal VALUES ('p1', 'r1', 'c1', 'a1', 'device.battery', '{}', 'low', 'why', 0, 'auto', " +
            "'executing', NULL, NULL, 0, 1000, 2000, 1500)",
    )

    /** What every version must still hold after the migration, read through the real DAOs. */
    private suspend fun SisyphosDb.assertBaseRowsKept(toolsOnK1: Boolean) {
        val unsent = messages().resumable()
        assertEquals(listOf("K1", "K2"), unsent.map { it.id })
        val k1 = unsent.first()
        assertEquals("gönderilmemiş", k1.text)
        assertEquals("sending", k1.status)
        assertEquals(true, k1.web)
        assertEquals(toolsOnK1, k1.tools)
        assertEquals(false, k1.external) // the new columns are off for what was written before
        assertEquals(false, k1.tainted)
        assertNull(drafts().get(""))
        assertEquals("[\"up1\"]", k1.attachmentsJson)
        assertEquals("network", unsent[1].errorCode)
        assertNotNull(conversations().get("c1"))
        assertNotNull(runs().get("r1"))
        assertEquals(41L, sync().lastSeq())
        assertEquals(true, sync().get()!!.needsResync)
    }

    @Test
    fun v2KeepsEveryRowAndGainsTheNewTables() = runBlocking {
        oldDatabase(2) { baseRows(withTools = false) }
        val db = open()
        try {
            db.assertBaseRowsKept(toolsOnK1 = false)
            assertNull(db.journal().get("p1"))
            assertEquals(0, db.journal().receivedSince(0, ""))
            assertEquals(false, db.history().isComplete("c1"))
        } finally {
            db.close()
        }
    }

    @Test
    fun v3KeepsEveryRowAndTheJournal() = runBlocking {
        oldDatabase(3) { baseRows(withTools = true); journalRow() }
        val db = open()
        try {
            db.assertBaseRowsKept(toolsOnK1 = true)
            assertEquals("executing", db.journal().get("p1")!!.state)
        } finally {
            db.close()
        }
    }

    @Test
    fun v4KeepsEveryRowTheJournalTheMarksAndTheQuota() = runBlocking {
        oldDatabase(4) {
            baseRows(withTools = true)
            journalRow()
            execSQL("INSERT INTO history_marks VALUES ('c1')")
            execSQL("INSERT INTO tool_quota VALUES ('p1', 1000)")
        }
        val db = open()
        try {
            db.assertBaseRowsKept(toolsOnK1 = true)
            assertEquals("executing", db.journal().get("p1")!!.state)
            assertEquals(true, db.history().isComplete("c1"))
            assertEquals(1, db.journal().receivedSince(0, ""))
        } finally {
            db.close()
        }
    }

    @Test
    fun v5KeepsEveryRowAndKnowsNoServerQuestionYet() = runBlocking {
        oldDatabase(5) {
            execSQL("INSERT INTO conversations VALUES ('c1', 'T', 'm', '2026-12-01', '2026-12-02', 0)")
            execSQL(
                "INSERT INTO messages (id, conversation_id, role, text, status, sources_json, attachments_json, created_at, web, tools, " +
                    "external, tainted) VALUES ('a1', 'c1', 'assistant', 'cevap', 'done', '[]', '[]', '2026-12-02', 0, 0, 0, 0)",
            )
            execSQL("INSERT INTO drafts VALUES ('c1', 'yarım', 0, 5)")
        }
        val db = open()
        try {
            val answer = db.messages().get("a1")!!
            assertEquals("cevap", answer.text)
            assertEquals(false, answer.server)
            assertNull(answer.healthJson)
            assertEquals("yarım", db.drafts().get("c1")!!.text)
            assertEquals(0, db.messages().untrustedIn("c1"))
            db.messages().upsert(answer.copy(server = true))
            assertEquals(1, db.messages().untrustedIn("c1"))
        } finally {
            db.close()
        }
    }
}
