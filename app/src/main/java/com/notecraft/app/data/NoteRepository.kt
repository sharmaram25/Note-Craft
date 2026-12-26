package com.notecraft.app.data

import android.net.Uri
import androidx.room.withTransaction
import com.notecraft.app.data.db.AppDatabase
import com.notecraft.app.data.db.AttachmentEntity
import com.notecraft.app.data.db.ChecklistItemEntity
import com.notecraft.app.data.db.NoteEntity
import com.notecraft.app.data.db.NoteKind
import com.notecraft.app.data.db.NoteWithMeta
import com.notecraft.app.data.db.ReminderEntity
import com.notecraft.app.data.db.Repeat
import com.notecraft.app.data.db.RevisionEntity
import com.notecraft.app.data.db.SearchHit
import com.notecraft.app.domain.NaturalDate
import com.notecraft.app.domain.TextTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

interface ReminderScheduling {
    fun schedule(reminder: ReminderEntity)
    fun cancel(reminderId: Long)
}

data class TagCount(val tag: String, val count: Int)

class NoteRepository(
    private val db: AppDatabase,
    private val attachmentsStore: AttachmentStore,
    private val scheduler: ReminderScheduling,
    private val onChanged: () -> Unit,
) {
    private val notes = db.notes()
    private val items = db.checklist()
    private val reminders = db.reminders()
    private val attachments = db.attachments()
    private val revisions = db.revisions()
    private val activity = db.activity()

    /** Alarms, the UI and app start-up all read, change and re-arm reminders; do it one at a time. */
    private val reminderMutex = Mutex()

    // ---- Queries --------------------------------------------------------------------------

    fun cards(kind: Int): Flow<List<NoteWithMeta>> = notes.observeCards(kind)
    fun archived(): Flow<List<NoteWithMeta>> = notes.observeArchived()
    fun trashed(): Flow<List<NoteWithMeta>> = notes.observeTrashed()
    fun observe(id: Long): Flow<NoteEntity?> = notes.observe(id)
    suspend fun get(id: Long): NoteEntity? = notes.get(id)
    fun titles(): Flow<List<String>> = notes.observeTitles()
    fun activeCount(): Flow<Int> = notes.observeActiveCount()
    suspend fun widgetCards(limit: Int) = notes.widgetCards(limit)

    fun tags(): Flow<List<TagCount>> = notes.observeNoteBodies().map { bodies ->
        val counts = HashMap<String, Pair<String, Int>>()
        for (b in bodies) for (t in TextTools.hashtags(b)) {
            val k = t.lowercase()
            val prev = counts[k]
            counts[k] = (prev?.first ?: t) to ((prev?.second ?: 0) + 1)
        }
        counts.values.map { TagCount(it.first, it.second) }.sortedWith(compareByDescending<TagCount> { it.count }.thenBy { it.tag.lowercase() })
    }.flowOn(Dispatchers.Default)

    suspend fun search(raw: String): List<SearchHit> {
        val tokens = raw.trim().split(Regex("""\s+""")).map { it.replace(Regex("""["*^():]"""), "") }.filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()
        // Punctuation-only words ("-", "&") have nothing to match and would empty the whole result.
        val match = tokens.map { it.trimStart('#') }.filter { t -> t.any { it.isLetterOrDigit() } }.joinToString(" ") { "\"$it*\"" }
        if (match.isBlank()) return emptyList()
        return runCatching { notes.search(match, HL_START, HL_END) }.getOrElse { emptyList() }
    }

    suspend fun findByTitle(title: String) = notes.findByTitle(title.trim())
    suspend fun backlinks(note: NoteEntity): List<NoteEntity> =
        if (note.title.isBlank()) emptyList()
        else notes.backlinks("[[${note.title.trim()}", note.id).filter { TextTools.linksTo(it.body, note.title) }

    // ---- Notes ----------------------------------------------------------------------------

    suspend fun createNote(title: String = "", body: String = "", kind: Int = NoteKind.NOTE, color: Int = 0): Long {
        val now = System.currentTimeMillis()
        val id = notes.insert(NoteEntity(kind = kind, title = title, body = body, color = color, createdAt = now, updatedAt = now))
        bumpActivity()
        onChanged()
        return id
    }

    suspend fun saveContent(id: Long, title: String, body: String) {
        notes.updateContent(id, title, body, System.currentTimeMillis())
        bumpActivity()
        onChanged()
    }

    suspend fun setPinned(ids: List<Long>, pinned: Boolean) { notes.setPinned(ids, pinned); onChanged() }
    suspend fun setColor(ids: List<Long>, color: Int) { notes.setColor(ids, color); onChanged() }
    suspend fun setArchived(ids: List<Long>, archived: Boolean) { notes.setArchived(ids, archived); onChanged() }
    suspend fun setLocked(id: Long, locked: Boolean) { notes.setLocked(id, locked); onChanged() }

    suspend fun trash(ids: List<Long>) {
        notes.trash(ids, System.currentTimeMillis())
        reminders.forNotes(ids).forEach { scheduler.cancel(it.id) }
        onChanged()
    }

    suspend fun restore(ids: List<Long>) {
        notes.restore(ids)
        reminderMutex.withLock { reminders.forNotes(ids).filter { !it.done }.forEach { arm(it) } }
        onChanged()
    }

    suspend fun deleteForever(ids: List<Long>) {
        if (ids.isEmpty()) return
        val files = attachments.forNotes(ids).map { it.fileName }
        reminders.forNotes(ids).forEach { scheduler.cancel(it.id) }
        notes.deleteForever(ids)
        files.forEach { attachmentsStore.delete(it) }
        onChanged()
    }

    suspend fun purgeExpiredTrash() = deleteForever(notes.expiredTrash(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(TRASH_DAYS)))
    suspend fun emptyTrash() = deleteForever(notes.allTrashed())

    /** Deletes a note silently if the user left it completely empty (a pending reminder counts as content). */
    suspend fun deleteIfEmpty(id: Long): Boolean {
        val n = notes.get(id) ?: return false
        val empty = n.title.isBlank() && n.body.isBlank() &&
            attachments.forNotes(listOf(id)).isEmpty() && items.get(id).all { it.text.isBlank() } &&
            reminders.forNotes(listOf(id)).none { !it.done }
        if (empty) deleteForever(listOf(id))
        return empty
    }

    suspend fun duplicate(id: Long): Long? {
        val images = attachments.forNotes(listOf(id)).mapNotNull { attachmentsStore.importFile(attachmentsStore.file(it.fileName)) }
        val newId = duplicate(id, images)
        if (newId == null) images.forEach { attachmentsStore.delete(it.fileName) }
        onChanged()
        return newId
    }

    private suspend fun duplicate(id: Long, images: List<AttachmentStore.Imported>): Long? = db.withTransaction {
        val n = notes.get(id) ?: return@withTransaction null
        val now = System.currentTimeMillis()
        val newId = notes.insert(n.copy(id = 0, title = if (n.title.isBlank()) "" else "${n.title} (copy)", pinned = false, createdAt = now, updatedAt = now))
        if (n.isList) items.insertAll(items.get(id).map { it.copy(id = 0, noteId = newId) })
        images.forEach { attachments.insert(AttachmentEntity(noteId = newId, fileName = it.fileName, width = it.width, height = it.height)) }
        newId
    }

    suspend fun convertToList(id: Long) = db.withTransaction {
        val n = notes.get(id) ?: return@withTransaction
        val lines = TextTools.parseTasks(n.body).takeIf { it.isNotEmpty() }
            ?: TextTools.splitToItems(n.body).map { TextTools.TaskLine(false, it) }
        items.deleteAllFor(id)
        items.insertAll(lines.mapIndexed { i, t -> ChecklistItemEntity(noteId = id, text = TextTools.inlineStrip(t.text), checked = t.checked, position = i) })
        val all = items.get(id)
        notes.update(n.copy(kind = NoteKind.LIST, body = TextTools.checklistBody(all), updatedAt = System.currentTimeMillis()))
    }.also { onChanged() }

    suspend fun convertToNote(id: Long) = db.withTransaction {
        val n = notes.get(id) ?: return@withTransaction
        val body = TextTools.checklistBody(items.get(id))
        items.deleteAllFor(id)
        notes.update(n.copy(kind = NoteKind.NOTE, body = body, updatedAt = System.currentTimeMillis()))
    }.also { onChanged() }

    // ---- Checklists -----------------------------------------------------------------------

    fun observeItems(noteId: Long) = items.observe(noteId)
    suspend fun getItems(noteId: Long) = items.get(noteId)

    suspend fun addItem(noteId: Long, text: String, position: Int, checked: Boolean = false): Long =
        items.insert(ChecklistItemEntity(noteId = noteId, text = text, checked = checked, position = position))

    suspend fun syncChecklist(noteId: Long, title: String, list: List<ChecklistItemEntity>) {
        db.withTransaction {
            val normalized = list.mapIndexed { i, it -> it.copy(position = i, noteId = noteId) }
            items.upsertAll(normalized)
            items.deleteOthers(noteId, normalized.map { it.id }.ifEmpty { listOf(-1L) })
            notes.updateContent(noteId, title, TextTools.checklistBody(normalized), System.currentTimeMillis())
        }
        bumpActivity()
        onChanged()
    }

    // ---- Reminders ------------------------------------------------------------------------

    fun observeReminders() = reminders.observeAll()
    fun observeRemindersFor(noteId: Long) = reminders.observeForNote(noteId)
    suspend fun getReminder(id: Long) = reminders.get(id)

    suspend fun addReminder(title: String, dueAt: Long, repeat: Int, noteId: Long?): Long {
        val r = ReminderEntity(title = title, dueAt = dueAt, repeat = repeat, noteId = noteId)
        val id = reminderMutex.withLock { reminders.insert(r).also { arm(r.copy(id = it)) } }
        onChanged()
        return id
    }

    suspend fun updateReminder(r: ReminderEntity) {
        reminderMutex.withLock {
            // Editing the title or time of a "31st" reminder in February keeps the 31st; choosing a date replaces it.
            val old = reminders.get(r.id)
            val sameDay = old != null && old.repeat == r.repeat && localTime(old.dueAt).toLocalDate() == localTime(r.dueAt).toLocalDate()
            save(r.copy(anchorDay = if (sameDay) old!!.anchorDay else 0))
        }
        onChanged()
    }

    suspend fun deleteReminder(r: ReminderEntity) {
        reminderMutex.withLock {
            scheduler.cancel(r.id)
            reminders.delete(r)
        }
        onChanged()
    }

    suspend fun restoreReminder(r: ReminderEntity) {
        reminderMutex.withLock {
            val id = reminders.insert(r.copy(id = 0))
            if (!r.done) arm(r.copy(id = id))
        }
        onChanged()
    }

    /** Marks done; repeating reminders roll forward to their next occurrence instead. */
    suspend fun completeReminder(id: Long) = change(id) { r ->
        val now = System.currentTimeMillis()
        if (r.repeat != Repeat.NONE) moveOn(r, after = maxOf(now, r.dueAt))
        else r.copy(done = true, doneAt = now)
    }

    suspend fun reopenReminder(id: Long) = change(id) { r ->
        val due = if (r.dueAt < System.currentTimeMillis()) NaturalDate.defaultDue() else r.dueAt
        r.copy(done = false, doneAt = null, dueAt = due)
    }

    suspend fun snoozeReminder(id: Long, minutes: Long) = change(id) { r ->
        r.copy(dueAt = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(minutes), done = false)
    }

    private suspend fun change(id: Long, transform: (ReminderEntity) -> ReminderEntity) {
        reminderMutex.withLock { save(transform(reminders.get(id) ?: return)) }
        onChanged()
    }

    /** Stores a user's change and re-arms it, dropping any alarm or snooze set for the old version. */
    private suspend fun save(r: ReminderEntity) {
        scheduler.cancel(r.id)
        reminders.update(r)
        if (!r.done) arm(r)
    }

    /**
     * Sets the next alarm. A repeating reminder whose time has passed first moves to its next
     * occurrence: only a firing alarm rolls it forward, so otherwise it would never ring again.
     */
    private suspend fun arm(r: ReminderEntity) {
        val now = System.currentTimeMillis()
        if (r.repeat == Repeat.NONE || r.dueAt > now) { scheduler.schedule(r); return }
        val next = moveOn(r, after = now)
        reminders.update(next)
        scheduler.schedule(next)
    }

    /**
     * Called when an alarm fires. Returns the reminder to show, or null if there is nothing due
     * (deleted, done, or this occurrence was already handled). Repeating reminders move on.
     */
    suspend fun onReminderFired(id: Long): ReminderEntity? {
        val fired = reminderMutex.withLock {
            val r = reminders.get(id)?.takeIf { !it.done } ?: return null
            arm(r)
            r.takeIf { it.dueAt <= System.currentTimeMillis() }
        }
        onChanged()
        return fired
    }

    suspend fun clearCompletedReminders() { reminders.clearCompleted(); onChanged() }

    /**
     * Re-arms every pending reminder. Ones missed in the last day ring straight away if [alertMissed]:
     * a repeating reminder still in the past has never rung. One-off reminders may already have been
     * seen, so they only ring again [afterBoot], when their notification is gone anyway.
     */
    suspend fun rescheduleAll(alertMissed: Boolean = true, afterBoot: Boolean = false) {
        val trashedIds = notes.allTrashed().toSet()
        reminderMutex.withLock {
            val now = System.currentTimeMillis()
            for (r in reminders.pending()) {
                if (r.noteId != null && r.noteId in trashedIds) continue
                val repeats = r.repeat != Repeat.NONE
                when {
                    r.dueAt > now -> scheduler.schedule(r)
                    alertMissed && (repeats || afterBoot) && now - r.dueAt < MISSED_WINDOW_MS -> scheduler.schedule(r.copy(dueAt = now + 1_000))
                    repeats -> arm(r)
                }
            }
        }
        onChanged()
    }

    // ---- Attachments ----------------------------------------------------------------------

    fun observeAttachments(noteId: Long) = attachments.observe(noteId)

    suspend fun addAttachment(noteId: Long, uri: Uri): Boolean {
        val imported = attachmentsStore.import(uri) ?: return false
        attachments.insert(AttachmentEntity(noteId = noteId, fileName = imported.fileName, width = imported.width, height = imported.height))
        notes.touch(noteId, System.currentTimeMillis())
        onChanged()
        return true
    }

    suspend fun removeAttachment(a: AttachmentEntity) {
        attachments.delete(a)
        attachmentsStore.delete(a.fileName)
        onChanged()
    }

    // ---- Revisions & activity -------------------------------------------------------------

    fun observeRevisions(noteId: Long) = revisions.observe(noteId)

    suspend fun addRevision(noteId: Long, title: String, body: String) {
        if (title.isBlank() && body.isBlank()) return
        revisions.insert(RevisionEntity(noteId = noteId, title = title, body = body, savedAt = System.currentTimeMillis()))
        revisions.trim(noteId, MAX_REVISIONS)
    }

    fun observeActivity() = activity.observeAll()

    private suspend fun bumpActivity() = withContext(Dispatchers.IO) {
        activity.bump(LocalDate.now().toEpochDay())
    }

    companion object {
        const val HL_START = "\u0001"
        const val HL_END = "\u0002"
        const val TRASH_DAYS = 30L
        const val MAX_REVISIONS = 30
        val MISSED_WINDOW_MS = TimeUnit.DAYS.toMillis(1)

        private fun localTime(ms: Long) = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())

        /** The day a monthly or yearly repeat aims for. [anchorDay] only counts while it explains the current date. */
        private fun targetDay(at: LocalDateTime, anchorDay: Int): Int =
            if (at.dayOfMonth == minOf(anchorDay, at.toLocalDate().lengthOfMonth())) anchorDay else at.dayOfMonth

        /** Moves a repeating reminder to its first occurrence after [after], remembering the day it aims for. */
        fun moveOn(r: ReminderEntity, after: Long): ReminderEntity = r.copy(
            dueAt = nextOccurrence(r.dueAt, r.repeat, after, r.anchorDay),
            anchorDay = targetDay(localTime(r.dueAt), r.anchorDay),
        )

        fun nextOccurrence(from: Long, repeat: Int, after: Long, anchorDay: Int = 0): Long {
            val zone = ZoneId.systemDefault()
            val start = localTime(from)
            val day = targetDay(start, anchorDay)
            fun LocalDateTime.onDay() = withDayOfMonth(minOf(day, toLocalDate().lengthOfMonth()))
            var dt = start
            var n = 0L
            do {
                n++
                // Count from the start each time, and aim for the original day: short months must not shift the rest.
                dt = when (repeat) {
                    Repeat.DAILY -> start.plusDays(n)
                    Repeat.WEEKDAYS -> NaturalDate.alignToRepeat(dt.plusDays(1), repeat)
                    Repeat.WEEKLY -> start.plusWeeks(n)
                    Repeat.MONTHLY -> start.plusMonths(n).onDay()
                    Repeat.YEARLY -> start.plusYears(n).onDay()
                    else -> return from
                }
            } while (dt.atZone(zone).toInstant().toEpochMilli() <= after && n < 5000)
            return dt.atZone(zone).toInstant().toEpochMilli()
        }
    }
}
