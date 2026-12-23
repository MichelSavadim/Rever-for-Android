package com.rever.reader

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.BitSet
import kotlin.math.roundToLong

/** Cumulative times are stored per device so repeated syncs never count them twice. */
class ReadingStats(context: Context) {
    private companion object { val fileLock = Any() }
    private val file = AtomicFile(File(context.filesDir, "reading_stats.json"))

    private fun read(): JSONObject = try {
        JSONObject(file.openRead().bufferedReader().use { it.readText() })
    } catch (_: Exception) { JSONObject() }

    private fun write(data: JSONObject) {
        val stream = file.startWrite()
        try {
            stream.write(data.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun update(change: (JSONObject) -> Unit) = synchronized(fileLock) {
        val data = read()
        change(data)
        write(data)
    }

    private fun book(data: JSONObject, id: String): JSONObject {
        val books = data.optJSONObject("books") ?: JSONObject().also { data.put("books", it) }
        return books.optJSONObject(id) ?: JSONObject().also { books.put(id, it) }
    }

    private fun bits(value: String): BitSet = try {
        BitSet.valueOf(Base64.decode(value, Base64.DEFAULT))
    } catch (_: Exception) { BitSet() }

    private fun activity(entry: JSONObject, day: LocalDate): JSONObject {
        val days = entry.optJSONObject("local_activity_days")
            ?: JSONObject().also { entry.put("local_activity_days", it) }
        val cutoff = LocalDate.now().minusDays(6).toString()
        days.keys().asSequence().filter { it < cutoff }.toList().forEach { days.remove(it) }
        entry.optJSONObject("local_reading_days")?.let { legacy ->
            legacy.keys().asSequence().filter { it < cutoff }.toList().forEach { legacy.remove(it) }
        }
        val date = day.toString()
        return days.optJSONObject(date) ?: JSONObject().put("visited_pages", "").also { days.put(date, it) }
    }

    private fun start(entry: JSONObject, day: JSONObject) {
        if (!entry.optBoolean("started")) day.put("started", true)
        entry.put("started", true)
    }

    private fun complete(entry: JSONObject, day: JSONObject) {
        if (!entry.optBoolean("completed")) day.put("completed", true)
        entry.put("completed", true)
    }

    fun markOpened(id: String) = update {
        val entry = book(it, id)
        val day = activity(entry, LocalDate.now())
        start(entry, day)
    }

    fun markPage(id: String, page: Int, total: Int, countForDailyReading: Boolean = true) {
        if (page !in 1..total) return
        update { data ->
            val entry = book(data, id)
            val day = activity(entry, LocalDate.now())
            val pages = bits(entry.optString("pages"))
            pages.set(page - 1)
            entry.put("pages", Base64.encodeToString(pages.toByteArray(), Base64.NO_WRAP))
            if (countForDailyReading) {
                val visited = bits(day.optString("visited_pages"))
                visited.set(page - 1)
                day.put("visited_pages", Base64.encodeToString(visited.toByteArray(), Base64.NO_WRAP))
            }
            start(entry, day)
            if (pages.cardinality() >= total) complete(entry, day)
        }
    }

    fun markCompleted(id: String) = update {
        val entry = book(it, id)
        val day = activity(entry, LocalDate.now())
        start(entry, day)
        complete(entry, day)
    }

    fun addDuration(id: String, key: String, millis: Long, endedAt: Instant = Instant.now(),
                    speed: Float = 1f) {
        if (millis <= 0 || (key != "reading_ms" && key != "narration_ms")) return
        update { data ->
            val entry = book(data, id)
            val devices = entry.optJSONObject("devices") ?: JSONObject().also { entry.put("devices", it) }
            val legacy = entry.optLong(key)
            if (legacy > 0) {
                val old = devices.optJSONObject("android-legacy") ?: JSONObject().also {
                    devices.put("android-legacy", it)
                }
                old.put(key, maxOf(old.optLong(key), legacy))
                entry.remove(key)
            }
            val android = devices.optJSONObject("android") ?: JSONObject().also { devices.put("android", it) }
            android.put(key, android.optLong(key) + millis)
            val zone = ZoneId.systemDefault()
            val oldest = LocalDate.now(zone).minusDays(6).atStartOfDay(zone).toInstant()
            var cursor = maxOf(endedAt.minusMillis(millis), oldest)
            while (cursor < endedAt) {
                val date = cursor.atZone(zone).toLocalDate()
                val boundary = minOf(endedAt, date.plusDays(1).atStartOfDay(zone).toInstant())
                val day = activity(entry, date)
                val elapsed = boundary.toEpochMilli() - cursor.toEpochMilli()
                val previous = day.optLong(key)
                if (key == "narration_ms") {
                    val media = day.optLong("narration_media_ms", previous)
                    day.put("narration_media_ms", media + (elapsed * speed.toDouble()).roundToLong())
                }
                day.put(key, previous + elapsed)
                cursor = boundary
            }
        }
    }

    @Synchronized fun removeBook(id: String) = update { it.optJSONObject("books")?.remove(id) }

    private fun mergeBook(target: JSONObject, incoming: JSONObject) {
        target.put("started", target.optBoolean("started") || incoming.optBoolean("started"))
        target.put("completed", target.optBoolean("completed") || incoming.optBoolean("completed"))
        val pages = bits(target.optString("pages"))
        pages.or(bits(incoming.optString("pages")))
        target.put("pages", Base64.encodeToString(pages.toByteArray(), Base64.NO_WRAP))
        val devices = target.optJSONObject("devices") ?: JSONObject().also { target.put("devices", it) }
        for (source in arrayOf(target, incoming)) {
            val legacy = devices.optJSONObject("android-legacy") ?: JSONObject().also {
                devices.put("android-legacy", it)
            }
            for (key in arrayOf("reading_ms", "narration_ms"))
                legacy.put(key, maxOf(legacy.optLong(key), source.optLong(key)))
            val from = source.optJSONObject("devices") ?: continue
            for (device in from.keys()) {
                if (device.length > 80) continue
                val values = from.optJSONObject(device) ?: continue
                val dest = devices.optJSONObject(device) ?: JSONObject().also { devices.put(device, it) }
                for (key in arrayOf("reading_ms", "narration_ms"))
                    dest.put(key, maxOf(dest.optLong(key), values.optLong(key)))
            }
        }
        target.remove("reading_ms")
        target.remove("narration_ms")
    }

    fun exchange(remote: JSONObject): JSONObject = synchronized(fileLock) {
        val data = read()
        val incoming = remote.optJSONObject("books") ?: JSONObject()
        val books = data.optJSONObject("books") ?: JSONObject().also { data.put("books", it) }
        for (id in incoming.keys()) {
            if (!id.matches(Regex("[0-9a-f]{20}"))) continue
            val source = incoming.optJSONObject(id) ?: continue
            mergeBook(book(data, id), source)
        }
        for (id in books.keys()) books.optJSONObject(id)?.let { mergeBook(it, JSONObject()) }
        write(data)
        // Daily activity stays on this device.
        for (id in books.keys()) books.optJSONObject(id)?.apply {
            remove("local_reading_days")
            remove("local_activity_days")
        }
        data
    }

    fun snapshot(existingIds: Set<String>): Snapshot = synchronized(fileLock) {
        val books = read().optJSONObject("books") ?: JSONObject()
        var started = 0
        var completed = 0
        var pages = 0
        var readingMs = 0L
        var narrationMs = 0L
        val today = LocalDate.now()
        val dates = (6L downTo 0L).map(today::minusDays)
        val dayEntries = dates.map { mutableListOf<DailyBook>() }
        for (id in existingIds) {
            val entry = books.optJSONObject(id) ?: continue
            val legacyDays = entry.optJSONObject("local_reading_days")
            val activityDays = entry.optJSONObject("local_activity_days")
            dates.forEachIndexed { index, date ->
                val day = activityDays?.optJSONObject(date.toString())
                val read = (legacyDays?.optLong(date.toString()) ?: 0L) + (day?.optLong("reading_ms") ?: 0L)
                val narration = day?.optLong("narration_ms") ?: 0L
                if (read > 0 || day != null) dayEntries[index].add(DailyBook(
                    id, read, narration, day?.optLong("narration_media_ms", narration) ?: 0L,
                    day?.takeIf { it.has("visited_pages") }?.let { bits(it.optString("visited_pages")).cardinality() },
                    day?.optBoolean("started") == true, day?.optBoolean("completed") == true
                ))
            }
            if (entry.optBoolean("started")) started++
            if (entry.optBoolean("completed")) completed++
            pages += bits(entry.optString("pages")).cardinality()
            readingMs += entry.optLong("reading_ms")
            narrationMs += entry.optLong("narration_ms")
            val devices = entry.optJSONObject("devices") ?: continue
            for (device in devices.keys()) {
                val values = devices.optJSONObject(device) ?: continue
                readingMs += values.optLong("reading_ms")
                narrationMs += values.optLong("narration_ms")
            }
        }
        Snapshot(readingMs, narrationMs, started, completed, pages,
            dates.mapIndexed { index, date -> ActivityDay(date, dayEntries[index]) })
    }

    internal fun libraryProgress(): Map<String, BookProgress> = synchronized(fileLock) {
        val books = read().optJSONObject("books") ?: return@synchronized emptyMap()
        books.keys().asSequence().mapNotNull { id ->
            books.optJSONObject(id)?.let { entry ->
                id to BookProgress(bits(entry.optString("pages")).cardinality(), entry.optBoolean("completed"))
            }
        }.toMap()
    }

    internal data class BookProgress(val pagesRead: Int, val completed: Boolean)

    data class DailyBook(val bookId: String, val readingMs: Long, val narrationMs: Long,
        val narrationMediaMs: Long, val pagesRead: Int?, val startedThatDay: Boolean, val completedThatDay: Boolean) {
        fun progress(pageCount: Int, narrationTotalMs: Long): DailyProgress? {
            val reading = pagesRead?.takeIf { pageCount > 0 }?.let { it.toDouble() / pageCount }
            val narration = narrationTotalMs.takeIf { it > 0 && narrationMediaMs > 0 }
                ?.let { narrationMediaMs.toDouble() / it }
            val byNarration = narration != null && (reading == null || narration > reading)
            val fraction = (if (byNarration) narration else reading) ?: return null
            return DailyProgress((fraction.coerceIn(0.0, 1.0) * 100).roundToLong().toInt(), byNarration)
        }
    }

    data class DailyProgress(val percent: Int, val byNarration: Boolean)

    data class ActivityDay(val date: LocalDate, val books: List<DailyBook>) {
        val readingMs: Long get() = books.sumOf { it.readingMs }
        val narrationMs: Long get() = books.sumOf { it.narrationMs }
        val totalMs: Long get() = readingMs + narrationMs
    }

    data class Snapshot(val readingMs: Long, val narrationMs: Long,
        val started: Int, val completed: Int, val pagesRead: Int, val activityDays: List<ActivityDay>)
}
