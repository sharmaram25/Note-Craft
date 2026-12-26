package com.notecraft.app

import android.app.Application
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
