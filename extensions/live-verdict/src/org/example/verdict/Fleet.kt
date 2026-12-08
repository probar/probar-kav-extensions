package org.example.verdict

import android.os.Handler
import android.os.HandlerThread
import kav.kavapp.api.Kav
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

// Which bus each live departure on a stop board is, and whether that bus is diesel or electric.
//
// Kav's departures don't name their bus, so each one is matched to a live vehicle: the vehicles of its line going to
// its destination, coming toward the stop, nearest first, paired with the live departures soonest first (a bus once
// paired stays with its departure). A pair that
// doesn't add up (a bus too far to make it in time, a trip that starts after the bus is due) ends the matching for
// that line, so a departure is either matched with confidence or not at all.
//
// A bus of one of Dan's operators always counts as safe (green V): Dan has adapted its electric buses to be safer.
// Otherwise the bus's fuel comes from the Ministry of Transport's register of vehicles over 3.5 tons on data.gov.il, by plate.
class Fleet(private val kav: Kav) {
    // "<stop>|<line>|<to>|<at>" to the plate's digits, and to the plate as written ("123-45-678").
    private val plates = ConcurrentHashMap<String, String>()
    private val written = ConcurrentHashMap<String, String>()
    /** Told a stop's ref each time its departures were matched again, on a thread of Fleet's. */
    @Volatile var matched: ((String) -> Unit)? = null
    // Plate digits to "diesel", "electric", or "" when the register has another fuel or no such plate.
    private val fuels = ConcurrentHashMap<String, String>()
    // The departures whose bus runs for one of Dan's operators.
    private val dans: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val asked = ConcurrentHashMap<String, Long>()
    private val logged: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // Each stop's departures as its board had them at the last match.
    private val boards = ConcurrentHashMap<String, List<JSONObject>>()
    // A vehicle's trip ("key" of vehicles) to the departure it was matched to, and when.
    private val tied = ConcurrentHashMap<String, Pair<String, Long>>()
    private val thread: Handler by lazy { Handler(HandlerThread("live-verdict-fleet").apply { start() }.looper) }

    /** true for a diesel bus or a Dan one (green V), false for another electric one (red X), null when it isn't
     *  known (yet). */
    fun safe(stop: String, departure: JSONObject): Boolean? {
        want(stop)
        val key = key(stop, departure)
        if (key in dans) return true
        val plate = plates[key] ?: return null.also {
            val have = plates.keys.filter { it.startsWith("$stop|") }
            if (have.isNotEmpty() && logged.add("miss $key")) android.util.Log.i("LiveVerdict", "miss $key; have $have")
        }
        return when (fuels[plate]) {
            "diesel" -> true
            "electric" -> false
            else -> null
        }
    }

    /** The same for a ride of a planned trip (a leg as route rules get it): its departure on its boarding stop's board,
     *  the one of its line due when the ride leaves. A ride of another planner's stop isn't known. */
    fun safe(leg: JSONObject): Boolean? {
        if (leg.optString("kind") != "ride") return null
        val stop = leg.optJSONObject("from")?.optString("stop") ?: return null
        if (!stop.startsWith("il.mot/gtfs/stop/")) return null
        val board = boards[stop]
        if (board == null) { want(stop); return null }
        val line = leg.optString("lineNumber")
        val dep = leg.optLong("dep")
        val live = if (leg.isNull("liveDep")) null else leg.optLong("liveDep")
        // Kav's planner gives the ride's own time as dep: the timetable's, or its live one when it has one.
        val d = board.filter { it.optString("line") == line }
            .map { it to minOf(abs(it.optLong("at") - dep), if (it.isNull("live")) Long.MAX_VALUE else abs(it.getLong("live") - (live ?: dep))) }
            .filter { it.second <= 120 }
            .minByOrNull { it.second }?.first
        val said = "$line@$dep from $stop: ${d?.optLong("at")}"
        if (logged.add(said)) android.util.Log.i("LiveVerdict", "ride $said live=$live")
        if (d == null) { want(stop); return null }
        return safe(stop, d)
    }

    /** The next departures of a line from a stop, as a line's page lists them under the stop ("Next:"): its first
     *  three, by the time Kav shows (the live one where there is one). Empty until the stop's board is known. */
    fun next(stop: String, line: String): List<JSONObject> {
        want(stop)
        val now = System.currentTimeMillis() / 1000
        fun shownAt(d: JSONObject) = if (d.isNull("live")) d.optLong("at") else d.getLong("live")
        return (boards[stop] ?: return emptyList())
            .filter { it.optString("line") == line && !it.optBoolean("cancelled") && shownAt(it) >= now - 60 }
            .sortedBy { shownAt(it) }
            .take(3)
    }

    /** The same for a line's departure from a stop that Kav shows as due in that many minutes (null: its next live
     *  one). Null when no live departure of the line is due then. */
    fun safe(stop: String, line: String, minutes: Int?): Boolean? {
        want(stop)
        val now = System.currentTimeMillis() / 1000
        val live = (boards[stop] ?: return null)
            .filter { it.optString("line") == line && !it.isNull("live") && !it.optBoolean("cancelled") && it.getLong("live") >= now - 60 }
            .sortedBy { it.getLong("live") }
        val d = if (minutes == null) live.firstOrNull()
        else live.minByOrNull { abs(it.getLong("live") - now - minutes * 60) }?.takeIf { abs(it.getLong("live") - now - minutes * 60) <= 100 }
        return d?.let { safe(stop, it) }
    }

    /** The plate of the bus matched to a departure, as written, or null. */
    fun plate(stop: String, departure: JSONObject): String? = written[key(stop, departure)]

    /** "dan", "diesel", "electric", or null when the bus or its fuel isn't known. */
    fun kind(stop: String, departure: JSONObject): String? {
        val key = key(stop, departure)
        if (key in dans) return "dan"
        return fuels[plates[key] ?: return null]?.takeIf { it.isNotEmpty() }
    }

    private fun key(stop: String, d: JSONObject) = "$stop|${d.optString("line")}|${d.optString("to")}|${d.optLong("at")}"

    // Matches a stop's departures again at most every 20 seconds, while its board is on screen.
    private fun want(stop: String) {
        val now = System.currentTimeMillis()
        if (now - (asked[stop] ?: 0L) < 20_000) return
        asked[stop] = now
        thread.post {
            try { match(stop) } catch (e: Exception) { kav.log("matching $stop failed: $e") }
        }
    }

    private fun match(stop: String) {
        val code = stop.substringAfterLast('/').toLongOrNull() ?: return
        val place = JSONArray(kav.stops("""{"code": $code}""") ?: return).optJSONObject(0) ?: return
        val lat = place.getDouble("lat")
        val lon = place.getDouble("lon")
        val board = JSONArray(kav.departures("""{"stop": ${JSONObject.quote(stop)}, "limit": 100}""") ?: return)
        val now = System.currentTimeMillis() / 1000
        boards[stop] = (0 until board.length()).map { board.getJSONObject(it) }

        val groups = LinkedHashMap<String, MutableList<JSONObject>>()
        for (i in 0 until board.length()) {
            val d = board.getJSONObject(i)
            if (d.isNull("live") || d.optBoolean("cancelled")) continue
            if (d.getLong("live") < now - 300) continue
            groups.getOrPut(d.getString("line") + "|" + d.getString("to")) { ArrayList() }.add(d)
        }

        tied.values.removeIf { System.currentTimeMillis() - it.second > 4 * 3600_000L }
        val found = HashMap<String, String>()
        val dan = HashSet<String>()
        val shown = HashMap<String, String>()
        val vehiclesOf = HashMap<String, JSONArray?>()
        for ((_, deps) in groups) {
            val line = deps[0].getString("line")
            val to = deps[0].getString("to")
            val all = vehiclesOf.getOrPut(line) {
                kav.vehicles("""{"line": ${JSONObject.quote(line)}, "near": [$lat, $lon], "km": 30}""")?.let { JSONArray(it) }
            } ?: continue
            val going = (0 until all.length()).map { all.getJSONObject(it) }
                .filter { it.optString("to") == to && it.optString("plate").any(Char::isDigit) }
            // A bus's trip matched once stays with its departure: it's never taken for another one, as when it has
            // just gone by and its departure left the board.
            val free = ArrayDeque(going.filter { !tied.containsKey(it.optString("key")) && towards(it, lat, lon) }
                .sortedBy { it.optDouble("metres", Double.MAX_VALUE) })
            var pairing = true
            deps.sortBy { it.getLong("live") }
            for (d in deps) {
                val k = key(stop, d)
                var v = going.firstOrNull { tied[it.optString("key")]?.first == k }
                if (v == null) {
                    if (!pairing) continue
                    v = free.removeFirstOrNull()
                    if (v == null || !adds(d, v, now)) { pairing = false; continue }
                    tied[v.optString("key")] = k to System.currentTimeMillis()
                }
                found[k] = v.getString("plate").filter(Char::isDigit)
                shown[k] = v.getString("plate")
                if (v.optInt("agency", -1) in DAN) dan.add(k)
            }
        }
        plates.keys.removeAll { it.startsWith("$stop|") && it !in found }
        plates.putAll(found)
        written.keys.removeAll { it.startsWith("$stop|") && it !in shown }
        written.putAll(shown)
        dans.removeAll { it.startsWith("$stop|") && it !in dan }
        dans.addAll(dan)
        register(found.values.filter { !fuels.containsKey(it) }.distinct())
        val said = found.entries.joinToString { (k, p) -> k.split('|').let { "${it[1]}@${it[3]}=$p:${fuels[p]}${if (k in dan) ":dan" else ""}" } }
        android.util.Log.i("LiveVerdict", "$stop: ${groups.values.sumOf { it.size }} live, ${found.size} matched: $said")
        matched?.invoke(stop)
    }

    // Leaves out a bus moving away from the stop (one that already went by), unless it's right there.
    private fun towards(v: JSONObject, lat: Double, lon: Double): Boolean {
        val heading = v.optInt("bearing", -1)
        if (heading < 0 || v.optDouble("metres", 0.0) < 400) return true
        val vLat = Math.toRadians(v.getDouble("lat")); val sLat = Math.toRadians(lat)
        val dLon = Math.toRadians(lon - v.getDouble("lon"))
        val toStop = Math.toDegrees(atan2(sin(dLon) * cos(sLat), cos(vLat) * sin(sLat) - sin(vLat) * cos(sLat) * cos(dLon)))
        val off = abs(((toStop - heading) % 360 + 540) % 360 - 180)
        return off <= 100
    }

    // Whether that bus can be the one due: its trip started before it's due here (within 4 hours), and it's near enough
    // to get here by its live time.
    private fun adds(d: JSONObject, v: JSONObject, now: Long): Boolean {
        val start = v.optString("key").split('_').getOrNull(1)?.let {
            try { OffsetDateTime.parse(it).toEpochSecond() } catch (_: Exception) { null }
        } ?: return false
        val at = d.getLong("at")
        if (start > at + 300 || at - start > 4 * 3600) return false
        val metres = v.optDouble("metres", Double.NaN)
        if (metres.isNaN()) return false
        val secs = d.getLong("live") - now
        return if (secs <= 90) metres <= 1500 else metres / secs <= 22
    }

    // Looks plates up in the register, 50 at a time. A plate the register answered is kept for good; on a network
    // failure it's asked again with the next match.
    private fun register(wanted: List<String>) {
        for (chunk in wanted.chunked(50)) {
            val filters = JSONObject().put("mispar_rechev", JSONArray(chunk.map { it.toLong() })).toString()
            val url = "https://data.gov.il/api/3/action/datastore_search?resource_id=$HEAVY_VEHICLES" +
                "&fields=mispar_rechev,sug_delek_nm&limit=100&filters=" + URLEncoder.encode(filters, "UTF-8")
            val body = try { get(url) } catch (e: Exception) { kav.log("register: $e"); return }
            val records = JSONObject(body).getJSONObject("result").getJSONArray("records")
            val got = HashMap<String, String>()
            for (i in 0 until records.length()) {
                val r = records.getJSONObject(i)
                got[r.get("mispar_rechev").toString()] = when (r.optString("sug_delek_nm").trim()) {
                    "דיזל" -> "diesel"
                    "חשמל" -> "electric"
                    else -> ""
                }
            }
            for (plate in chunk) fuels[plate] = got[plate] ?: ""
        }
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        // data.gov.il turns away requests without a browser's User-Agent.
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) live-verdict")
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }

    companion object {
        // Dan's operators in the Ministry of Transport's GTFS agency list: דן, דן בדרום, דן באר שבע, דן נתיבים.
        val DAN = setOf(5, 31, 32, 39)
        const val HEAVY_VEHICLES = "cd3acc5c-03c3-4c89-9c54-d40f93c0d790"
    }
}
