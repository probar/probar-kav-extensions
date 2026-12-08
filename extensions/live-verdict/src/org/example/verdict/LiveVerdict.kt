package org.example.verdict

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import kav.kavapp.api.Kav
import kav.kavapp.api.KavExtension
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Beside every green real-time sign on a stop board: a green V when the bus it's about is diesel or runs for Dan, a
// red X when it's another electric bus, and nothing when that isn't known.
// Kav gives no list of where its real-time signs are, so the overlay looks for them: it takes a picture of the
// screen now and then and finds small blobs in Kav's "realtime" color. Which departure a sign belongs to comes from an
// invisible anchor after each departure row; which bus that is, and its fuel, from Fleet.
class LiveVerdict : KavExtension {
    override fun start(kav: Kav) {
        val fleet = Fleet(kav)
        // A departure row on a stop board: the sign is in the row ending at the anchor under it. Only a live
        // departure has a sign, so a sign over any other row's anchor is left unmarked.
        val rows = Kav.Card { context, about ->
            val o = JSONObject(about)
            val departure = o.optJSONObject("departure") ?: JSONObject()
            Anchor(context, "stop.departure", "bottom", about) {
                if (departure.isNull("live")) null else fleet.safe(o.optString("stop"), departure)
            }
        }
        kav.part("stop.departure", "after", rows)
        // A route's card in a search's results: an anchor in its footer (the results line), and its sign is the first
        // ride's. Anchors before or after a part would add Kav's spacing between cards; these add none.
        kav.card("results") { context, about ->
            val trip = JSONObject(about).optJSONObject("trip") ?: JSONObject()
            Anchor(context, "results", "bottom", about) { firstRide(trip)?.let { fleet.safe(it) } }
        }
        // A ride's card on a trip's page: an anchor under it.
        kav.part("trip.ride", "after") { context, about ->
            val leg = JSONObject(about).optJSONObject("leg")
            Anchor(context, "trip.ride", "bottom", about) { leg?.let { fleet.safe(it) } }
        }
        // Each stop on a line's page: an anchor under it. The open stop's card lists the line's next departures from
        // it ("Next:"), a sign before each live one; under that card go the plates of their buses.
        val lineStops = LineStops(kav, fleet)
        kav.part("line.stop", "after", lineStops.card)
        // Kav keeps a part's views when its rows change (a stop board reorders as times change), so the overlay asks
        // for the row anchors again now and then, to keep each with its own departure.
        kav.part("screen.overlay", "after") { context, _ ->
            Overlay(context, kav, fleet, lineStops) { kav.part("stop.departure", "after", rows) }
        }
        kav.log("Live verdict started, API ${kav.apiVersion()}")
    }

    private fun firstRide(trip: JSONObject): JSONObject? {
        val legs = trip.optJSONArray("legs") ?: return null
        return (0 until legs.length()).map { legs.getJSONObject(it) }.firstOrNull { it.optString("kind") == "ride" }
    }
}

// A view at the bottom of one of Kav's rows or cards, of no height unless it holds something, so the overlay knows
// where it is and what it's about. verdictAt: for a card with several signs, the verdict of its i-th of n, in reading
// order.
private class Anchor(
    context: Context,
    val part: String,
    val edge: String,
    val about: String,
    val verdictAt: ((Int, Int) -> Boolean?)? = null,
    val verdict: () -> Boolean?,
) : LinearLayout(context) {
    init { orientation = VERTICAL }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (childCount == 0) setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), 0)
        else super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); shown.add(this) }
    override fun onDetachedFromWindow() { shown.remove(this); super.onDetachedFromWindow() }

    companion object {
        val shown = LinkedHashSet<Anchor>()
    }
}

// The stops of a line's page. The open stop (the one whose card shows live signs) gets its buses' plates under it.
private class LineStops(private val kav: Kav, private val fleet: Fleet) {
    private val main = Handler(Looper.getMainLooper())
    private val he = kav.locale() == "he"
    // The about of the open stop's part, or null.
    private var open: String? = null

    val card = Kav.Card { context, about ->
        val o = JSONObject(about)
        val stop = o.optString("stop")
        val line = o.optString("number")
        val anchor = Anchor(context, "line.stop", "bottom", about, verdictAt = { i, n ->
            // Paired in order. When the board Kav gave ends before the line's third departure, the ones missing are
            // all later than those it has, so the first signs still pair with these.
            val next = fleet.next(stop, line)
            val live = next.filter { !it.isNull("live") }
            val whole = next.size == 3
            if (if (whole) live.size != n else live.size > n || i >= live.size) null else fleet.safe(stop, live[i])
        }) { null }
        if (about == open) plates(context, anchor, stop, line)
        anchor
    }

    init {
        fleet.matched = { stop -> main.post { if (open?.let { JSONObject(it).optString("stop") } == stop) renew() } }
    }

    fun openAbout() = open

    /** The overlay found live signs in this stop's card (null: in none, with the open one in sight). */
    fun opened(about: String?) {
        if (about == open) return
        open = about
        renew()
    }

    private fun renew() = kav.part("line.stop", "after", card)

    // A row for each of the line's next live departures from the stop: its bus's plate, when it comes, and its fuel.
    private fun plates(c: Context, into: LinearLayout, stop: String, line: String) {
        val now = System.currentTimeMillis() / 1000
        val live = fleet.next(stop, line).filter { !it.isNull("live") }
        if (live.isEmpty()) return
        into.addView(kav.ui().header(c, if (he) "מספרי רישוי" else "Plates"))
        for (d in live) {
            val min = ((d.getLong("live") - now) / 60).coerceAtLeast(0)
            val time = if (he) (if (min == 0L) "עכשיו" else "בעוד $min דק׳") else (if (min == 0L) "Now" else "In $min min")
            val kind = when (fleet.kind(stop, d)) {
                "dan" -> if (he) "דן" else "Dan"
                "diesel" -> if (he) "דיזל" else "diesel"
                "electric" -> if (he) "חשמלי" else "electric"
                else -> null
            }
            val plate = fleet.plate(stop, d) ?: if (he) "האוטובוס לא זוהה" else "Bus not found"
            into.addView(kav.ui().row(c, "bus", plate, listOfNotNull(time, kind).joinToString(" · "), null))
        }
    }
}

// before: the mark goes on the sign's left (its time is to its right), else on its right.
// panel: the top and bottom of the panel the sign sits on (as a ride's gray card), found by its background color.
private class Found(val box: RectF, val before: Boolean, val panel: Pair<Float, Float>?)

private class Sign(val box: RectF, val before: Boolean, val good: Boolean)

private class Label(val text: String, val box: RectF)

private class Overlay(
    context: Context,
    private val kav: Kav,
    private val fleet: Fleet,
    private val lineStops: LineStops,
    private val renewRows: () -> Unit,
) : View(context) {
    private val main = Handler(Looper.getMainLooper())
    private val density = resources.displayMetrics.density
    private var signs: List<Sign> = emptyList()
    private var running = false
    private var busy = false
    private var shownLayout: String? = null
    private var lastLayout: String? = null
    private var stableSince = 0L
    private var lastCapture = 0L
    private var lastRenew = 0L
    // Kav's screen text, as its accessibility nodes give it: the ids scanned so far.
    private var textIds = 3000

    private val red = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE53935.toInt(); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val green = Paint(red).apply { color = 0xFF00C853.toInt() }
    private val halo = Paint(red).apply { color = Color.WHITE }
    private val path = Path()

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            poll()
            main.postDelayed(this, 100)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        main.post(tick)
    }

    override fun onDetachedFromWindow() {
        running = false
        main.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    // Every 100 ms: while Kav's pieces move (a scroll, a new page), hide the marks; once they have stood still for a
    // moment, or every second anyway (live times change), take a new picture.
    private fun poll() {
        val now = System.currentTimeMillis()
        if (now - lastRenew >= 3000 && Anchor.shown.any { it.part == "stop.departure" && it.isShown }) {
            lastRenew = now
            renewRows()
        }
        val layout = try { kav.pieces() } catch (_: LinkageError) { null }
        if (layout != lastLayout) {
            lastLayout = layout
            stableSince = now
        }
        if (layout != null && layout != shownLayout && signs.isNotEmpty()) {
            signs = emptyList()
            invalidate()
        }
        val settled = now - stableSince >= 150
        val due = layout != shownLayout || now - lastCapture >= 1000
        if (!busy && settled && due) {
            busy = true
            lastCapture = now
            kav.capture { picture, _ ->
                if (picture == null) { busy = false; return@capture }
                val marks = signs.map { markBox(it) to it.box }
                val color = kav.ui().color("realtime")
                worker.post {
                    val found = try { find(picture, color, marks) } catch (e: Throwable) { null } finally { picture.recycle() }
                    main.post {
                        busy = false
                        if (found != null && running) {
                            // Each sign's row or card. A card with more than one sign (a ride's card listing other lines to
                            // take instead) doesn't say which is its ride's, so none of them is marked; nor is a ride's
                            // card partly out of sight, as its other signs may be.
                            val rows = found.map { anchorOf(it.box) }
                            var labels: List<Label>? = null
                            // A line's page: the stop card with signs is the open one.
                            val stopCard = rows.firstOrNull { it?.part == "line.stop" }
                            if (stopCard != null) lineStops.opened(stopCard.about)
                            else if (wholeOnScreen(lineStops.openAbout())) lineStops.opened(null)
                            signs = found.indices.mapNotNull { i ->
                                val row = rows[i] ?: return@mapNotNull null
                                if (row.part == "line.stop") {
                                    val mine = found.indices.filter { rows[it] === row }.sortedWith(readingOrder(found))
                                    return@mapNotNull row.verdictAt?.invoke(mine.indexOf(i), mine.size)
                                        ?.let { Sign(found[i].box, found[i].before, it) }
                                }
                                if (rows.count { it === row } > 1) return@mapNotNull null
                                if (row.part == "trip.ride") {
                                    // A ride's card may list several lines to take instead, each with its own signs:
                                    // the line is the label above the sign in the card ("Bus 201"), the departure the
                                    // minutes beside it.
                                    val texts = labels ?: screenText().also { labels = it }
                                    lineAt(found[i], texts)?.let { (line, minutes) ->
                                        val stop = JSONObject(row.about).optJSONObject("leg")?.optJSONObject("from")?.optString("stop")
                                        return@mapNotNull stop?.let { fleet.safe(it, line, minutes) }
                                            ?.let { Sign(found[i].box, found[i].before, it) }
                                    }
                                    // Else: the ride's card, whole on screen (its bottom at its anchor, its top under the
                                    // page's header), with no other sign on it.
                                    val (top, bottom) = found[i].panel ?: return@mapNotNull null
                                    val at = IntArray(2).also { row.getLocationOnScreen(it) }[1] - IntArray(2).also { getLocationOnScreen(it) }[1]
                                    if (abs(at - bottom) > 24 * density || top < 120 * density) return@mapNotNull null
                                    if (found.count { it.box.centerY() in top..bottom } > 1) return@mapNotNull null
                                }
                                row.verdict()?.let { Sign(found[i].box, found[i].before, it) }
                            }
                            shownLayout = layout
                            invalidate()
                        }
                    }
                }
            }
        }
    }

    // Kav's screen text with where each piece is, in this view's pixels, from its accessibility nodes (Compose fills
    // them in for any caller). Ids grow as Kav's screens come and go, so the scan reaches past the highest one seen.
    private fun screenText(): List<Label> {
        val here = IntArray(2).also { getLocationOnScreen(it) }
        val out = ArrayList<Label>()
        val r = android.graphics.Rect()
        fun walk(v: View) {
            v.accessibilityNodeProvider?.let { p ->
                for (id in 0 until textIds) {
                    val info = p.createAccessibilityNodeInfo(id) ?: continue
                    val text = (info.text ?: info.contentDescription)?.toString() ?: continue
                    info.getBoundsInScreen(r)
                    if (r.isEmpty) continue
                    if (id > textIds - 1500) textIds = id + 1500
                    out.add(Label(text, RectF((r.left - here[0]).toFloat(), (r.top - here[1]).toFloat(), (r.right - here[0]).toFloat(), (r.bottom - here[1]).toFloat())))
                }
            }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        try { walk(rootView) } catch (e: Exception) { kav.log("reading the screen's text failed: $e") }
        return out
    }

    // In a ride's card: the line whose label is nearest above the sign, within its card, and the minutes of the
    // departure beside the sign (null when they aren't plain minutes).
    private fun lineAt(sign: Found, texts: List<Label>): Pair<String, Int?>? {
        val box = sign.box
        val (top, _) = sign.panel ?: return null
        val label = texts.filter { it.box.bottom <= box.top && it.box.top >= top - 4 * density && LINE.matches(it.text) }
            .maxByOrNull { it.box.bottom } ?: return null
        val line = LINE.matchEntire(label.text)!!.groupValues[2]
        val beside = texts.filter { abs(it.box.centerY() - box.centerY()) < box.height() }
            .filter { if (sign.before) it.box.left >= box.right - 2 * density else it.box.right <= box.left + 2 * density }
            .minByOrNull { if (sign.before) it.box.left - box.right else box.left - it.box.right }
        val minutes = beside?.text?.trim()?.let { t ->
            when {
                t.startsWith("עכשיו") || t.startsWith("Now", ignoreCase = true) -> 0
                t.contains(':') -> null
                else -> Regex("^(\\d+)").find(t)?.groupValues?.get(1)?.toIntOrNull()
            }
        }
        return line to minutes
    }

    // Signs in the order they're read: line by line, and along each line in the text's direction, which the signs
    // show themselves (a sign comes before its time: in Hebrew the time is on its left).
    private fun readingOrder(found: List<Found>) = Comparator<Int> { a, b ->
        val ya = found[a].box.centerY(); val yb = found[b].box.centerY()
        if (abs(ya - yb) > 10 * density) ya.compareTo(yb)
        else if (!found[a].before) found[b].box.centerX().compareTo(found[a].box.centerX())
        else found[a].box.centerX().compareTo(found[b].box.centerX())
    }

    // Whether the open stop's card is all in sight: from the stop's anchor above it down to its own (a card with no
    // live sign then is one with none, closed or with no bus coming, not one scrolled out of sight).
    private fun wholeOnScreen(about: String?): Boolean {
        about ?: return false
        val here = IntArray(2).also { getLocationOnScreen(it) }[1]
        fun y(a: Anchor) = IntArray(2).also { a.getLocationOnScreen(it) }[1] - here
        val stops = Anchor.shown.filter { it.part == "line.stop" && it.isShown }
        val mine = stops.firstOrNull { it.about == about } ?: return false
        val bottom = y(mine)
        val top = stops.map { y(it) }.filter { it < bottom }.maxOrNull() ?: return false
        return top >= 0 && bottom <= height
    }

    // The row or card the sign is in: the nearest anchor under it, as far up as its row or card reaches (a stop
    // board's row 120 dp, a route's card 300 dp; a ride's card up to the ride's card above it, so that a card listing
    // other lines to take instead has all their signs, and isn't marked).
    private fun anchorOf(box: RectF): Anchor? {
        val here = IntArray(2).also { getLocationOnScreen(it) }
        val at = IntArray(2)
        fun place(a: Anchor): Pair<Float, Float> {
            a.getLocationOnScreen(at)
            return (at[0] - here[0]).toFloat() to (at[1] - here[1]).toFloat()
        }
        val shown = Anchor.shown.filter { it.isShown }
        var best: Anchor? = null
        var bestGap = Float.MAX_VALUE
        for (a in shown) {
            if (a.edge != "bottom") continue
            val (x, bottom) = place(a)
            if (box.centerX() < x || box.centerX() > x + a.width) continue
            val top = if (a.part == "trip.ride" || a.part == "line.stop") {
                shown.filter { it.part == a.part && it !== a }.map { place(it).second }.filter { it < bottom }.maxOrNull()
                    ?: Float.NEGATIVE_INFINITY
            } else {
                bottom - (if (a.part == "stop.departure") 120 else 300) * density
            }
            if (box.centerY() < top || box.centerY() > bottom) continue
            if (bottom - box.centerY() < bestGap) { best = a; bestGap = bottom - box.centerY() }
        }
        return best
    }

    // The mark sits on the sign's top corner away from its time, like a badge, mostly above the line, so it never
    // covers the words beside the sign.
    private fun markBox(sign: Sign): RectF {
        val b = sign.box
        val s = max(10 * density, b.height() * 0.85f)
        val cx = if (sign.before) b.left else b.right
        val bottom = b.top + s * 0.35f
        return RectF(cx - s / 2, bottom - s, cx + s / 2, bottom)
    }

    override fun onDraw(canvas: Canvas) {
        for (sign in signs) {
            val b = markBox(sign)
            val p = b.width() * 0.2f
            path.reset()
            if (sign.good) {
                path.moveTo(b.left + p, b.centerY())
                path.lineTo(b.left + b.width() * 0.42f, b.bottom - p)
                path.lineTo(b.right - p, b.top + p)
            } else {
                path.moveTo(b.left + p, b.top + p); path.lineTo(b.right - p, b.bottom - p)
                path.moveTo(b.right - p, b.top + p); path.lineTo(b.left + p, b.bottom - p)
            }
            val ink = if (sign.good) green else red
            ink.strokeWidth = b.width() * 0.16f
            halo.strokeWidth = ink.strokeWidth + 3 * density
            canvas.drawPath(path, halo)
            canvas.drawPath(path, ink)
        }
    }

    // Finds the real-time signs in a picture of the screen: blobs of the realtime color, sign-sized and roughly square.
    // Our own marks are left out of the picture first (all but where they lie over their sign), so a green V is never
    // taken for a sign.
    private fun find(picture: Bitmap, realtime: Int, marks: List<Pair<RectF, RectF>>): List<Found> {
        val soft = if (picture.config == Bitmap.Config.HARDWARE) picture.copy(Bitmap.Config.ARGB_8888, false) else picture
        val step = 2
        val w = soft.width / step
        val h = soft.height / step
        val small = Bitmap.createScaledBitmap(soft, w, h, false)
        if (soft !== picture) soft.recycle()
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== soft) small.recycle()

        val rr = Color.red(realtime); val rg = Color.green(realtime); val rb = Color.blue(realtime)
        val on = BooleanArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            if (abs(Color.red(c) - rr) + abs(Color.green(c) - rg) + abs(Color.blue(c) - rb) < 70) on[i] = true
        }
        for ((m, sign) in marks) {
            val x0 = max(0, (m.left / step).toInt()); val x1 = min(w - 1, (m.right / step).toInt())
            val y0 = max(0, (m.top / step).toInt()); val y1 = min(h - 1, (m.bottom / step).toInt())
            for (y in y0..y1) for (x in x0..x1) {
                if (sign.contains(x * step.toFloat(), y * step.toFloat())) continue
                on[y * w + x] = false
            }
        }

        // Connected blobs, then blobs close to each other joined (a sign's arcs are apart from each other).
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val blobs = ArrayList<RectF>()
        for (start in on.indices) {
            if (!on[start] || seen[start]) continue
            var top = 0
            stack[top++] = start; seen[start] = true
            var l = w; var t = h; var r = 0; var b = 0; var n = 0
            while (top > 0) {
                val i = stack[--top]
                val x = i % w; val y = i / w
                n++
                if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y
                if (x > 0 && on[i - 1] && !seen[i - 1]) { seen[i - 1] = true; stack[top++] = i - 1 }
                if (x < w - 1 && on[i + 1] && !seen[i + 1]) { seen[i + 1] = true; stack[top++] = i + 1 }
                if (y > 0 && on[i - w] && !seen[i - w]) { seen[i - w] = true; stack[top++] = i - w }
                if (y < h - 1 && on[i + w] && !seen[i + w]) { seen[i + w] = true; stack[top++] = i + w }
            }
            if (n >= 2) blobs.add(RectF((l * step).toFloat(), (t * step).toFloat(), ((r + 1) * step).toFloat(), ((b + 1) * step).toFloat()))
        }
        val gap = 3 * density
        var merged = true
        while (merged) {
            merged = false
            loop@ for (i in blobs.indices) for (j in i + 1 until blobs.size) {
                val a = blobs[i]; val c = blobs[j]
                if (a.left - gap <= c.right && c.left - gap <= a.right && a.top - gap <= c.bottom && c.top - gap <= a.bottom) {
                    a.union(c); blobs.removeAt(j); merged = true; break@loop
                }
            }
        }
        // Line badges and live times are in the same color as the signs. A sign is small and about square, has its
        // time on one side only, is sparse (its arcs fill about a quarter of its box, a digit's strokes more), and has
        // a solid dot in its bottom corner away from its time, with nothing else along its bottom.
        fun fill(l: Float, t: Float, r: Float, b: Float): Float {
            val x0 = (l / step).toInt(); val x1 = min(w, (r / step).toInt())
            val y0 = (t / step).toInt(); val y1 = min(h, (b / step).toInt())
            var n = 0
            for (y in y0 until y1) for (x in x0 until x1) if (on[y * w + x]) n++
            return n.toFloat() / max(1, (x1 - x0) * (y1 - y0))
        }
        val found = ArrayList<Found>()
        for (b in blobs) {
            if (b.width() !in 6 * density..18 * density || b.height() !in 6 * density..18 * density) continue
            if (b.width() / b.height() !in 0.6f..1.6f) continue
            fun beside(o: RectF) = o !== b && abs(o.centerY() - b.centerY()) < b.height() * 0.6f
            val left = blobs.any { beside(it) && b.left - it.right in 0f..12 * density }
            val right = blobs.any { beside(it) && it.left - b.right in 0f..12 * density }
            if (left == right) continue
            if (fill(b.left, b.top, b.right, b.bottom) >= 0.33f) continue
            val cw = b.width() * 0.35f; val ch = b.height() * 0.35f
            val dot = if (right) fill(b.left, b.bottom - ch, b.left + cw, b.bottom) else fill(b.right - cw, b.bottom - ch, b.right, b.bottom)
            if (dot < 0.4f) continue
            // Along its bottom there is nothing but that dot (a number's comma is a dot too, under its digits).
            val band = if (right) fill(b.left + cw, b.bottom - ch, b.right, b.bottom) else fill(b.left, b.bottom - ch, b.right - cw, b.bottom)
            if (band >= 0.12f) continue
            found.add(Found(b, right, panel(px, w, h, step, b, timeLeft = !right)))
        }
        return found
    }

    // The panel behind a sign: from the sign, toward the side away from its time, to the panel's edge; then up and
    // down just inside that edge, as far as the panel's background goes. null when it can't be followed.
    private fun panel(px: IntArray, w: Int, h: Int, step: Int, b: RectF, timeLeft: Boolean): Pair<Float, Float>? {
        fun near(a: Int, c: Int) = abs(Color.red(a) - Color.red(c)) + abs(Color.green(a) - Color.green(c)) + abs(Color.blue(a) - Color.blue(c)) < 12
        val dir = if (timeLeft) 1 else -1
        val y = (b.centerY() / step).toInt()
        var x = ((if (timeLeft) b.right else b.left) / step).toInt() + dir * (4 * density / step).toInt()
        if (x !in 0 until w || y !in 0 until h) return null
        val bg = px[y * w + x]
        var n = 0
        while (x + dir in 0 until w && near(px[y * w + x + dir], bg) && n < 40 * density / step) { x += dir; n++ }
        x -= dir * (3 * density / step).toInt()
        if (x !in 0 until w || !near(px[y * w + x], bg)) return null
        var top = y
        while (top > 0 && near(px[(top - 1) * w + x], bg)) top--
        var bottom = y
        while (bottom < h - 1 && near(px[(bottom + 1) * w + x], bg)) bottom++
        return (top * step).toFloat() to ((bottom + 1) * step).toFloat()
    }

    companion object {
        // A line's label in a ride's card: "אוטובוס 201", "Bus 201".
        val LINE = Regex("^(אוטובוס|Bus)\\s+(\\S+)$")
        val worker: Handler by lazy { Handler(HandlerThread("live-verdict").apply { start() }.looper) }
    }
}
