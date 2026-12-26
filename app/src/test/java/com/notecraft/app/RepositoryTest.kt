package com.notecraft.app

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.notecraft.app.data.AttachmentStore
import com.notecraft.app.data.NoteRepository
import com.notecraft.app.data.ReminderScheduling
import com.notecraft.app.data.db.AppDatabase
import com.notecraft.app.data.db.AttachmentEntity
import com.notecraft.app.data.db.ReminderEntity
import com.notecraft.app.data.db.Repeat
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** Runs the real repository on an in-memory database, with alarms recorded instead of set. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class RepositoryTest {

    private class FakeScheduler : ReminderScheduling {
        val alarms = HashMap<Long, Long>()
        override fun schedule(reminder: ReminderEntity) {
            if (reminder.done || reminder.dueAt <= System.currentTimeMillis()) alarms.remove(reminder.id) else alarms[reminder.id] = reminder.dueAt
        }
        override fun cancel(reminderId: Long) { alarms.remove(reminderId) }
    }

    private lateinit var db: AppDatabase
    private lateinit var store: AttachmentStore
    private lateinit var repo: NoteRepository
    private val scheduler = FakeScheduler()
    private val hour = TimeUnit.HOURS.toMillis(1)

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        store = AttachmentStore(context)
        repo = NoteRepository(db, store, scheduler) { }
    }

    @After fun tearDown() = db.close()

    private suspend fun overdue(repeat: Int, hoursAgo: Long) =
        db.reminders().insert(ReminderEntity(title = "Pills", dueAt = System.currentTimeMillis() - hoursAgo * hour, repeat = repeat))

    // ---- Reminders ------------------------------------------------------------------------

    @Test fun missedRepeatRingsOnceThenMovesOn() = runBlocking {
        val id = overdue(Repeat.DAILY, hoursAgo = 2)
        repo.rescheduleAll()
        val ringsIn = scheduler.alarms.getValue(id) - System.currentTimeMillis()
        assertTrue("should ring right away, was $ringsIn ms", ringsIn <= 1_000)

        assertNotNull(repo.onReminderFired(id))
        val next = repo.getReminder(id)!!.dueAt
        assertTrue(next > System.currentTimeMillis())
        assertEquals(next, scheduler.alarms[id])

        // A duplicate broadcast must not ring again or skip a day.
        assertNull(repo.onReminderFired(id))
        assertEquals(next, repo.getReminder(id)!!.dueAt)
    }

    @Test fun longMissedRepeatMovesOnSilently() = runBlocking {
        val id = overdue(Repeat.DAILY, hoursAgo = 24 * 10)
        repo.rescheduleAll()
        val due = repo.getReminder(id)!!.dueAt
        assertTrue(due > System.currentTimeMillis())
        assertEquals(due, scheduler.alarms[id])
    }

    @Test fun missedOneOffRingsOnlyAfterReboot() = runBlocking {
        val id = overdue(Repeat.NONE, hoursAgo = 1)
        repo.rescheduleAll()
        assertNull(scheduler.alarms[id])
        repo.rescheduleAll(afterBoot = true)
        assertNotNull(scheduler.alarms[id])
        assertNotNull(repo.onReminderFired(id))
    }

    @Test fun restoredBackupDoesNotRingForThePast() = runBlocking {
        val id = overdue(Repeat.DAILY, hoursAgo = 2)
        repo.rescheduleAll(alertMissed = false)
        assertTrue(scheduler.alarms.getValue(id) > System.currentTimeMillis() + hour)
    }

    @Test fun repeatSavedInThePastStillRings() = runBlocking {
        val id = repo.addReminder("Pills", System.currentTimeMillis() - hour, Repeat.DAILY, null)
        assertTrue(scheduler.alarms.getValue(id) > System.currentTimeMillis())
    }

    @Test fun restoringANoteRearmsItsOverdueRepeat() = runBlocking {
        val note = repo.createNote("Plants")
        val id = db.reminders().insert(ReminderEntity(title = "Water", dueAt = System.currentTimeMillis() - 50 * hour, repeat = Repeat.DAILY, noteId = note))
        repo.trash(listOf(note))
        repo.rescheduleAll()
        assertNull(scheduler.alarms[id])
        repo.restore(listOf(note))
        assertNotNull(scheduler.alarms[id])
    }

    @Test fun editingKeepsTheMonthlyDayUntilTheDateChanges() = runBlocking {
        val feb28 = LocalDateTime.of(2099, 2, 28, 9, 0)
        fun ms(t: LocalDateTime) = t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val id = db.reminders().insert(ReminderEntity(title = "Rent", dueAt = ms(feb28), repeat = Repeat.MONTHLY, anchorDay = 31))

        repo.updateReminder(repo.getReminder(id)!!.copy(title = "Pay rent", dueAt = ms(feb28.withHour(18))))
        assertEquals(31, repo.getReminder(id)!!.anchorDay)
        repo.completeReminder(id)
        assertEquals(ms(LocalDateTime.of(2099, 3, 31, 18, 0)), repo.getReminder(id)!!.dueAt)

        repo.updateReminder(repo.getReminder(id)!!.copy(dueAt = ms(LocalDateTime.of(2099, 4, 30, 18, 0))))
        repo.completeReminder(id)
        assertEquals(ms(LocalDateTime.of(2099, 5, 30, 18, 0)), repo.getReminder(id)!!.dueAt)
    }

    /** Builds a version 1 database exactly as 3.0.1 left it, then opens it the way the app does. */
    @Test fun updatingFromVersion1KeepsEverything() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val schema = JSONObject(File("schemas/${AppDatabase::class.java.name}/1.json").readText()).getJSONObject("database")
        val file = context.getDatabasePath("notecraft-native.db").apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            fun each(a: JSONArray?, run: (Any) -> Unit) { if (a != null) for (i in 0 until a.length()) run(a.get(i)) }
            each(schema.getJSONArray("entities")) { e ->
                e as JSONObject
                val table = e.getString("tableName")
                old.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                each(e.optJSONArray("indices")) { old.execSQL((it as JSONObject).getString("createSql").replace("\${TABLE_NAME}", table)) }
                each(e.optJSONArray("contentSyncTriggers")) { old.execSQL(it as String) }
            }
            each(schema.getJSONArray("setupQueries")) { old.execSQL(it as String) }
            old.execSQL("INSERT INTO notes (id, kind, title, body, color, pinned, archived, locked, createdAt, updatedAt) VALUES (7, 0, 'Flat', 'landlord details', 0, 1, 0, 0, 1, 2)")
            old.execSQL("INSERT INTO reminders (id, title, dueAt, repeat, noteId, done, createdAt) VALUES (3, 'Rent', 4102444800000, 4, 7, 0, 5)")
            old.version = 1
        }

        val upgraded = AppDatabase.build(context)
        try {
            assertEquals(ReminderEntity(id = 3, title = "Rent", dueAt = 4102444800000, repeat = Repeat.MONTHLY, noteId = 7, createdAt = 5), upgraded.reminders().get(3))
            assertEquals("Flat", upgraded.notes().get(7)!!.title)
            val upgradedRepo = NoteRepository(upgraded, store, scheduler) { }
            assertEquals(1, upgradedRepo.search("landlord").size)
            upgradedRepo.createNote("New", "plumber number")
            assertEquals("search index still follows new notes", 1, upgradedRepo.search("plumber").size)
        } finally { upgraded.close() }
    }

    // ---- Notes ----------------------------------------------------------------------------

    @Test fun emptyNoteWithAReminderIsKept() = runBlocking {
        val empty = repo.createNote()
        assertTrue(repo.deleteIfEmpty(empty))
        val withReminder = repo.createNote()
        repo.addReminder("Fill this in", System.currentTimeMillis() + hour, Repeat.NONE, withReminder)
        assertFalse(repo.deleteIfEmpty(withReminder))
        assertNotNull(repo.get(withReminder))
    }

    @Test fun backlinksMatchTheWholeTitle() = runBlocking {
        val plan = repo.createNote("Plan")
        repo.createNote("A", "see [[Plan]]")
        repo.createNote("B", "see [[plan|the plan]]")
        repo.createNote("C", "see [[Planning]]")
        assertEquals(setOf("A", "B"), repo.backlinks(repo.get(plan)!!).map { it.title }.toSet())
    }

    @Test fun searchIgnoresLoosePunctuation() = runBlocking {
        repo.createNote("Trip", "tea & biscuits - pack early")
        assertEquals(1, repo.search("tea & biscuits").size)
        assertEquals(1, repo.search("trip - early").size)
        assertEquals(0, repo.search("&").size)
    }

    @Test fun duplicateCopiesImages() = runBlocking {
        val id = repo.createNote("Photo")
        val bmp = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        store.file("original.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        db.attachments().insert(AttachmentEntity(noteId = id, fileName = "original.jpg", width = 8, height = 6))

        val copy = db.attachments().forNotes(listOf(repo.duplicate(id)!!)).single()
        assertNotEquals("original.jpg", copy.fileName)
        repo.deleteForever(listOf(id))
        assertTrue("deleting the original must not remove the copy's image", store.file(copy.fileName).exists())
    }
}
