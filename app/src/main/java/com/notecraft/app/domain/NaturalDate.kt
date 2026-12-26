package com.notecraft.app.domain

import com.notecraft.app.data.db.Repeat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * Lightweight natural-language parser for reminder input, e.g.
 * "Call mom tomorrow at 6pm", "Standup every weekday 9:30", "Pay rent on 1 dec", "Stretch in 20 min".
 */
object NaturalDate {

    data class Result(val title: String, val dueAt: Long?, val repeat: Int)

    private enum class DayPart(val defaultTime: LocalTime) {
        MORNING(LocalTime.of(9, 0)), NOON(LocalTime.NOON), AFTERNOON(LocalTime.of(14, 0)),
        EVENING(LocalTime.of(18, 0)), NIGHT(LocalTime.of(20, 0)), MIDNIGHT(LocalTime.of(23, 59));

        companion object {
            fun of(s: String) = when {
                "midnight" in s -> MIDNIGHT
                "night" in s -> NIGHT
                "evening" in s -> EVENING
                "afternoon" in s -> AFTERNOON
                "morning" in s -> MORNING
                else -> NOON
            }
        }
    }

    private val months = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val monthPattern = "(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)"
    private val dayNames = mapOf(
        "mon" to DayOfWeek.MONDAY, "tue" to DayOfWeek.TUESDAY, "wed" to DayOfWeek.WEDNESDAY,
        "thu" to DayOfWeek.THURSDAY, "fri" to DayOfWeek.FRIDAY, "sat" to DayOfWeek.SATURDAY, "sun" to DayOfWeek.SUNDAY,
    )
    private val dayPattern = "(mon(?:day)?|tue(?:s(?:day)?)?|wed(?:nesday)?|thu(?:r(?:s(?:day)?)?)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?)"

    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)

    private val rRelative = rx("""\bin\s+(\d{1,3}|an?|one|two|three|half an?)\s*(minutes?|mins?|m|hours?|hrs?|h|days?|d|weeks?|w)\b""")
    private val rEvery = rx("""\b(?:every\s+(day|weekday|weekend|week|month|year|morning|afternoon|evening|night|$dayPattern)|(daily|weekdays|weekly|monthly|yearly|annually))\b""")
    private val rTime = rx("""\b(?:at\s+)?(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm|a\.m\.|p\.m\.)\b|\bat\s+(\d{1,2})(?:[:.](\d{2}))?\b|\b(\d{1,2})[:.](\d{2})\b""")
    private val rPartOfDay = rx("""\b(tonight|this evening|this morning|this afternoon|(?:in the\s+)?morning|(?:in the\s+)?afternoon|(?:in the\s+)?evening|noon|midday|midnight)\b""")
    private val rDayWord = rx("""\b(today|tomorrow|tmrw|tmr|day after tomorrow|next week|next month|this weekend|weekend)\b""")
    private val rWeekday = rx("""\b(?:on\s+|next\s+|this\s+)?$dayPattern\b""")
    private val rDateDm = rx("""\b(?:on\s+)?(\d{1,2})(?:st|nd|rd|th)?\s+(?:of\s+)?$monthPattern\b""")
    private val rDateMd = rx("""\b(?:on\s+)?$monthPattern\s+(\d{1,2})(?:st|nd|rd|th)?\b""")
    private val rDateNum = rx("""\b(?:on\s+)?(\d{1,2})[/\-](\d{1,2})(?:[/\-](\d{2,4}))?\b""")

    fun parse(input: String, now: LocalDateTime = LocalDateTime.now()): Result {
        var text = " $input "
        var date: LocalDate? = null
        var time: LocalTime? = null
        var repeat = Repeat.NONE
        var relative: LocalDateTime? = null
        var relativeIsDays = false // "in 3 days" can still take a time of day; "in 20 min" can't.
        var namedDay = false // The date came from a day name, so "past" means "next week".
        var weekend = false
        var dayPart: DayPart? = null
        var thisPart = false // "tonight", "this evening", ...

        fun consume(m: MatchResult) {
            text = text.substring(0, m.range.first) + " " + text.substring(m.range.last + 1)
        }

        rRelative.find(text)?.let { m ->
            val nRaw = m.groupValues[1].lowercase()
            val unit = m.groupValues[2].lowercase()
            val n: Long = when {
                nRaw == "a" || nRaw == "an" || nRaw == "one" -> 1
                nRaw == "two" -> 2
                nRaw == "three" -> 3
                else -> nRaw.toLongOrNull() ?: 1
            }
            val unitMinutes = when {
                unit.startsWith("m") -> 1L
                unit.startsWith("h") -> 60L
                unit.startsWith("d") -> 24 * 60L
                else -> 7 * 24 * 60L
            }
            val half = nRaw.startsWith("half")
            relative = if (half) now.plusSeconds(unitMinutes * 30) else now.plusMinutes(n * unitMinutes)
            relativeIsDays = !half && unitMinutes >= 24 * 60
            consume(m)
        }

        rEvery.find(text)?.let { m ->
            val v = (m.groupValues[1].ifEmpty { m.groupValues[3] }).lowercase()
            repeat = when {
                v == "day" || v == "daily" -> Repeat.DAILY
                v == "weekday" || v == "weekdays" -> Repeat.WEEKDAYS
                v == "week" || v == "weekly" -> Repeat.WEEKLY
                v == "month" || v == "monthly" -> Repeat.MONTHLY
                v == "year" || v == "yearly" || v == "annually" -> Repeat.YEARLY
                v == "morning" || v == "afternoon" || v == "evening" || v == "night" -> { dayPart = DayPart.of(v); Repeat.DAILY }
                v == "weekend" -> {
                    date = now.toLocalDate().with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY)); namedDay = true; weekend = true
                    Repeat.WEEKLY
                }
                else -> {
                    dayNames[v.take(3)]?.let { dow -> date = now.toLocalDate().with(TemporalAdjusters.nextOrSame(dow)); namedDay = true }
                    Repeat.WEEKLY
                }
            }
            consume(m)
        }

        // Read before the time, so "tonight at 9" is 21:00 and "every morning at 7" is 07:00.
        if (dayPart == null) rPartOfDay.find(text)?.let { m ->
            val v = m.groupValues[1].lowercase()
            dayPart = DayPart.of(v)
            if (v.startsWith("this") || v == "tonight") { thisPart = true; date = date ?: now.toLocalDate() }
            consume(m)
        }

        rTime.find(text)?.let { m ->
            val g = m.groupValues
            var h: Int; val min: Int
            if (g[1].isNotEmpty()) {
                h = g[1].toInt(); min = g[2].toIntOrNull() ?: 0
                val pm = g[3].lowercase().startsWith("p")
                if (h == 12) h = 0
                if (pm) h += 12
            } else if (g[4].isNotEmpty()) {
                h = resolveHour(g[4].toInt(), dayPart, preferAfternoon = true); min = g[5].toIntOrNull() ?: 0
            } else {
                h = resolveHour(g[6].toInt(), dayPart, preferAfternoon = false); min = g[7].toInt()
            }
            if (h in 0..23 && min in 0..59) { time = LocalTime.of(h, min); consume(m) }
        }

        val explicitTime = time != null
        if (time == null) time = dayPart?.defaultTime

        rDayWord.find(text)?.let { m ->
            val v = m.groupValues[1].lowercase()
            val today = now.toLocalDate()
            date = when (v) {
                "today" -> today
                "tomorrow", "tmrw", "tmr" -> today.plusDays(1)
                "day after tomorrow" -> today.plusDays(2)
                "next week" -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                "next month" -> today.plusMonths(1).withDayOfMonth(1)
                else -> today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
            }
            if (v.contains("weekend")) weekend = true
            consume(m)
        }
        if (weekend && time == null) time = LocalTime.of(10, 0)

        if (date == null) rDateDm.find(text)?.let { m ->
            date = buildDate(m.groupValues[1].toInt(), monthIndex(m.groupValues[2]), null, now.toLocalDate()); if (date != null) consume(m)
        }
        if (date == null) rDateMd.find(text)?.let { m ->
            date = buildDate(m.groupValues[2].toInt(), monthIndex(m.groupValues[1]), null, now.toLocalDate()); if (date != null) consume(m)
        }
        if (date == null) rDateNum.find(text)?.let { m ->
            // Day-first (dd/mm), falling back to mm/dd when the first number can't be a month day order.
            val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
            val y = m.groupValues[3].toIntOrNull()?.let { if (it < 100) 2000 + it else it }
            val d = if (b <= 12) buildDate(a, b, y, now.toLocalDate()) else buildDate(b, a, y, now.toLocalDate())
            if (d != null) { date = d; consume(m) }
        }
        if (date == null) rWeekday.find(text)?.let { m ->
            val dow = dayNames[m.groupValues[1].lowercase().take(3)]
            if (dow != null) {
                val isNext = m.value.trim().lowercase().startsWith("next")
                val today = now.toLocalDate()
                date = if (isNext) today.with(TemporalAdjusters.next(dow))
                else today.with(TemporalAdjusters.nextOrSame(dow))
                namedDay = true
                consume(m)
            }
        }

        val title = text.replace(Regex("""\s+"""), " ").trim()
            .replace(Regex("""\s+(at|on|by|in|every|for)$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(remind me to|remind me|to)\s+""", RegexOption.IGNORE_CASE), "")
            .trim().replaceFirstChar { it.uppercase() }

        val due: LocalDateTime? = when {
            relative != null -> if (relativeIsDays && time != null) relative.toLocalDate().atTime(time) else relative
            date != null || time != null -> {
                val today = now.toLocalDate()
                val day = date
                val dt = LocalDateTime.of(day ?: today, time ?: LocalTime.of(9, 0))
                when {
                    !dt.isBefore(now) -> dt
                    day == null -> dt.plusDays(1)
                    weekend && repeat == Repeat.NONE -> dt.plusDays(1) // Saturday's slot has gone; Sunday is still the weekend.
                    namedDay && (time != null || repeat != Repeat.NONE) -> dt.plusWeeks(1)
                    day == today && dayPart == DayPart.NIGHT && dt.hour < 5 -> dt.plusDays(1) // "tonight at 2" is after midnight.
                    day == today && (time == null || (thisPart && !explicitTime)) -> now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
                    day.isBefore(today) && day.year == now.year && repeat == Repeat.NONE -> dt.plusYears(1)
                    else -> dt
                }
            }
            repeat != Repeat.NONE -> LocalDateTime.of(now.toLocalDate().plusDays(1), LocalTime.of(9, 0))
            else -> null
        }
        val millis = due?.let { alignToRepeat(it, repeat) }?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
        return Result(title, millis, repeat)
    }

    /** A weekday series must also *start* on a weekday, so weekend dates move to Monday. */
    fun alignToRepeat(at: LocalDateTime, repeat: Int): LocalDateTime {
        if (repeat != Repeat.WEEKDAYS) return at
        return when (at.dayOfWeek) {
            DayOfWeek.SATURDAY -> at.plusDays(2)
            DayOfWeek.SUNDAY -> at.plusDays(1)
            else -> at
        }
    }

    fun alignToRepeat(at: Long, repeat: Int): Long {
        val zone = ZoneId.systemDefault()
        return alignToRepeat(LocalDateTime.ofInstant(Instant.ofEpochMilli(at), zone), repeat).atZone(zone).toInstant().toEpochMilli()
    }

    /** Works out a 12-hour clock hour typed without am/pm, using the part of day if one was given. */
    private fun resolveHour(h: Int, part: DayPart?, preferAfternoon: Boolean): Int {
        val afternoon = when (part) {
            DayPart.MORNING -> false
            DayPart.AFTERNOON, DayPart.EVENING -> h in 1..11
            DayPart.NIGHT -> h in 5..11
            // "at 5" on its own: assume the next sensible occurrence (17:00).
            else -> preferAfternoon && h in 1..7
        }
        return if (afternoon) h + 12 else h
    }

    private fun monthIndex(s: String) = months.indexOf(s.lowercase().take(3)) + 1

    private fun buildDate(day: Int, month: Int, year: Int?, today: LocalDate): LocalDate? {
        if (month !in 1..12 || day !in 1..31) return null
        return runCatching {
            var d = LocalDate.of(year ?: today.year, month, day)
            if (year == null && d.isBefore(today)) d = d.plusYears(1)
            d
        }.getOrNull()
    }

    fun defaultDue(now: LocalDateTime = LocalDateTime.now()): Long {
        val dt = now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
        return dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
