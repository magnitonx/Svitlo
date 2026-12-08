package ua.svitlo.app

import android.content.Context
import android.text.Html
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Клієнт сайту hoe.com.ua (АТ «Хмельницькобленерго»). */
object Hoe {
    private const val BASE = "https://hoe.com.ua"

    data class Item(val id: Long, val text: String)
    data class Event(
        val kind: String, val type: String, val queue: String,
        val gav: String, val start: String, val end: String,
    ) {
        val startDate: Date? get() = parseDate(start)
        val endDate: Date? get() = parseDate(end)
        fun toJson() = JSONObject().put("kind", kind).put("type", type).put("queue", queue)
            .put("gav", gav).put("start", start).put("end", end)
        companion object {
            fun fromJson(o: JSONObject) = Event(
                o.optString("kind"), o.optString("type"), o.optString("queue"),
                o.optString("gav"), o.optString("start"), o.optString("end"),
            )
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun http(path: String, post: String? = null): String {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.setRequestProperty("X-Requested-With", "XMLHttpRequest")
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Svitlo)")
        c.setRequestProperty("Referer", "$BASE/shutdown/new")
        if (post != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            c.outputStream.use { it.write(post.toByteArray(Charsets.UTF_8)) }
        }
        try {
            val code = c.responseCode
            if (code !in 200..299) throw RuntimeException("Сайт відповів $code")
            return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun query(t: String) = "term=${enc(t)}&_type=query&q=${enc(t)}"

    private fun items(json: String): List<Item> {
        val a = JSONArray(json)
        return (0 until a.length()).map { val o = a.getJSONObject(it); Item(o.getLong("id"), o.getString("text")) }
    }

    fun settlements(term: String) = items(http("/settlements/?" + query(term)))
    fun streets(cityId: Long, term: String) = items(http("/streets/$cityId?" + query(term)))
    fun houses(streetId: Long): List<String> {
        val a = JSONArray(http("/houses/$streetId"))
        return (0 until a.length()).map { a.getString(it) }
    }

    fun events(streetId: Long, house: String): List<Event> =
        parseEvents(http("/shutdown-events", "streetId=$streetId&house=${enc(house)}"))

    private fun clean(s: String): String =
        Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString().replace(Regex("\\s+"), " ").trim()

    fun parseEvents(page: String): List<Event> {
        val body = Regex("<tbody[^>]*>(.*?)</tbody>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(page)?.groupValues?.get(1) ?: return emptyList()
        val tr = Regex("<tr[^>]*>(.*?)</tr>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val td = Regex("<td[^>]*>(.*?)</td>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        return tr.findAll(body).mapNotNull { m ->
            val c = td.findAll(m.groupValues[1]).map { clean(it.groupValues[1]) }.toList()
            if (c.isEmpty()) null else {
                val g = { i: Int -> c.getOrElse(i) { "" } }
                Event(g(0), g(1), g(2), g(3), g(4), g(5))
            }
        }.toList()
    }

    fun parseDate(s: String): Date? {
        val m = Regex("(\\d\\d\\.\\d\\d\\.\\d{4}\\s+\\d\\d:\\d\\d)").find(s) ?: return null
        return try {
            SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).parse(m.groupValues[1].replace(Regex("\\s+"), " "))
        } catch (e: Exception) { null }
    }

    fun norm(s: String) = s.lowercase().replace(Regex("[’'ʼ`]"), "").trim()

    fun shortName(text: String): String =
        norm(text.substringBefore(" (")
            .replace(Regex("^(м\\.|с\\.|смт\\.?|сщ\\.|вул\\.|пров\\.|просп\\.|бул\\.|пл\\.|туп\\.|проїзд)\\s*"), ""))

    /** Поточне відключення та наступний початок. */
    fun status(rows: List<Event>, now: Date): Pair<Event?, Date?> {
        var cur: Event? = null
        var next: Date? = null
        for (r in rows) {
            val a = r.startDate
            val b = r.endDate
            if (a != null && b != null && !a.after(now) && now.before(b)) cur = r
            if (a != null && a.after(now) && (next == null || a.before(next))) next = a
        }
        return cur to next
    }

    fun hm(d: Date): String = SimpleDateFormat("HH:mm", Locale.US).format(d)

    // ---------- Черга адреси та графік черг (ГПВ) ----------

    const val SCHEDULE_URL = "$BASE/page/pogodinni-vidkljuchennja"

    /** Підчерга ГПВ для адреси, напр. "2.2". */
    fun queueOf(streetId: Long, house: String): String {
        val page = http("/shutdown-queues", "streetId=$streetId&house=${enc(house)}")
        val m = Regex("<strong>(.*?)</strong>", RegexOption.DOT_MATCHES_ALL).find(page)
        return m?.let { clean(it.groupValues[1]) } ?: ""
    }

    data class Block(val title: String, val extra: Boolean, val queues: LinkedHashMap<String, String>)

    fun schedule(): List<Block> = parseSchedule(http("/page/pogodinni-vidkljuchennja"))

    fun parseSchedule(page: String, limit: Int = 4): List<Block> {
        val post = Regex("<div class=\"post\">(.*?)</div>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(page)?.groupValues?.get(1) ?: return emptyList()
        val qre = Regex("^(?:Під)?черга\\s*(\\d+(?:\\.\\d+)?)\\s*[–—-]\\s*(.+?)\\.?\\s*$", RegexOption.IGNORE_CASE)
        val out = mutableListOf<Block>()
        for (chunk in post.split(Regex("<hr\\s*/?>", RegexOption.IGNORE_CASE))) {
            val lines = chunk.replace(Regex("<br\\s*/?>|</p>|</li>|</h\\d>", RegexOption.IGNORE_CASE), "\n")
                .split("\n").map { clean(it) }.filter { it.isNotEmpty() }
            val qs = LinkedHashMap<String, String>()
            for (l in lines) qre.find(l)?.let { qs[it.groupValues[1]] = it.groupValues[2].trim() }
            if (qs.isNotEmpty()) {
                val title = lines.firstOrNull { !Regex("^(?:Під)?черга", RegexOption.IGNORE_CASE).containsMatchIn(it) } ?: ""
                out += Block(title, lines.any { it.lowercase().contains("додатков") }, qs)
            }
            if (out.size >= limit) break
        }
        return out
    }

    fun blocksToJson(b: List<Block>): String {
        val a = JSONArray()
        b.forEach { x ->
            val q = JSONObject(); x.queues.forEach { (k, v) -> q.put(k, v) }
            a.put(JSONObject().put("title", x.title).put("extra", x.extra).put("queues", q))
        }
        return a.toString()
    }

    fun blocksFromJson(s: String?): List<Block> = try {
        val a = JSONArray(s ?: "[]")
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i); val q = o.getJSONObject("queues"); val m = LinkedHashMap<String, String>()
            q.keys().forEach { k -> m[k] = q.getString(k) }
            Block(o.optString("title"), o.optBoolean("extra"), m)
        }
    } catch (e: Exception) { emptyList() }

    /** Рядки графіка для однієї підчерги з усіх свіжих оголошень. */
    fun queueText(queue: String, blocks: List<Block>): String =
        blocks.filter { it.queues.containsKey(queue) }.joinToString("\n\n") {
            (if (it.extra) "➕ додатково: " else "") + it.queues[queue] + "\n" + it.title
        }
}

/** Збережені налаштування та останній результат. */
class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("svitlo", Context.MODE_PRIVATE)

    var city: String get() = p.getString("city", "Хмельницький")!!; set(v) = p.edit().putString("city", v).apply()
    var street: String get() = p.getString("street", "Паркова")!!; set(v) = p.edit().putString("street", v).apply()
    var house: String get() = p.getString("house", "2/2")!!; set(v) = p.edit().putString("house", v).apply()
    var streetId: Long get() = p.getLong("streetId", 280867L); set(v) = p.edit().putLong("streetId", v).apply()
    var resolvedName: String
        get() = p.getString("resolved", "м. Хмельницький, вул. Паркова, 2/2")!!
        set(v) = p.edit().putString("resolved", v).apply()
    var enabled: Boolean get() = p.getBoolean("enabled", false); set(v) = p.edit().putBoolean("enabled", v).apply()
    var lastJson: String? get() = p.getString("lastJson", null); set(v) = p.edit().putString("lastJson", v).apply()
    var lastCheck: Long get() = p.getLong("lastCheck", 0L); set(v) = p.edit().putLong("lastCheck", v).apply()
    var lastError: String? get() = p.getString("lastError", null); set(v) = p.edit().putString("lastError", v).apply()
    var wasOff: Boolean get() = p.getBoolean("wasOff", false); set(v) = p.edit().putBoolean("wasOff", v).apply()
    var warned: Long get() = p.getLong("warned", 0L); set(v) = p.edit().putLong("warned", v).apply()
    var queue: String get() = p.getString("queue", "")!!; set(v) = p.edit().putString("queue", v).apply()
    var queueAt: Long get() = p.getLong("queueAt", 0L); set(v) = p.edit().putLong("queueAt", v).apply()
    var scheduleJson: String? get() = p.getString("schedule", null); set(v) = p.edit().putString("schedule", v).apply()

    fun lastRows(): List<Hoe.Event>? = lastJson?.let { s ->
        try {
            val a = JSONArray(s)
            (0 until a.length()).map { Hoe.Event.fromJson(a.getJSONObject(it)) }
        } catch (e: Exception) { null }
    }

    fun saveRows(rows: List<Hoe.Event>) {
        val a = JSONArray()
        rows.forEach { a.put(it.toJson()) }
        lastJson = a.toString()
        lastCheck = System.currentTimeMillis()
        lastError = null
    }
}
