package de.kadr

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** One point of the program line: exposure time in seconds and ISO. */
data class PPoint(val t: Double, val iso: Double)

enum class Metering(val res: Int) {
    MATRIX(R.string.m_matrix), CENTER(R.string.m_center), SPOT(R.string.m_spot), HIGHLIGHT(R.string.m_highlight);
    fun label(c: Context) = c.getString(res)
}

enum class Wb(val res: Int, val mode: Int) {
    AUTO(R.string.wb_auto, 1), DAYLIGHT(R.string.wb_daylight, 5), CLOUDY(R.string.wb_cloudy, 6), SHADE(R.string.wb_shade, 8),
    TUNGSTEN(R.string.wb_tungsten, 2), FLUORESCENT(R.string.wb_fluor, 3);
    fun label(c: Context) = c.getString(res)
}

/** Output format. */
enum class Fmt(val label: String) { JPEG("JPG"), RAW("RAW"), RAW_JPEG("RAW+JPG") }

/**
 * A shooting profile. The exposure program is a polyline from the brightest-scene point
 * (fastest shutter, lowest ISO) to the darkest-scene point. When the scene gets darker the
 * camera walks along this line, so the order of segments decides what is raised first.
 */
data class Profile(
    var name: String,
    var points: MutableList<PPoint>,
    var ev: Double = 0.0,
    var metering: Metering = Metering.MATRIX,
    var wb: Wb = Wb.AUTO,
    var burst: Int = 1,
    var noiseReduction: Int = 1, // 0 off, 1 fast, 2 high quality
    var format: Fmt? = null, // null = keep the format chosen in the top bar
    var visible: Boolean = true,
    /** built-in preset id; its name is shown translated until the user renames it */
    var preset: String? = null
) {
    fun displayName(c: Context): String = when (preset) {
        "universal" -> c.getString(R.string.p_universal)
        "motion" -> c.getString(R.string.p_motion)
        "clean" -> c.getString(R.string.p_clean)
        "tripod" -> c.getString(R.string.p_tripod)
        else -> name
    }

    fun copyDeep() = copy(points = points.toMutableList())

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("ev", ev)
        put("metering", metering.name)
        put("wb", wb.name)
        put("burst", burst)
        put("nr", noiseReduction)
        put("format", format?.name ?: "")
        put("visible", visible)
        put("preset", preset ?: "")
        put("points", JSONArray().apply {
            points.forEach { put(JSONObject().put("t", it.t).put("iso", it.iso)) }
        })
    }

    companion object {
        /** profiles saved before presets had ids: recognise the original names */
        private fun legacyPreset(n: String) = when (n) {
            "Универсал", "Everyday" -> "universal"
            "Движение", "Motion" -> "motion"
            "Чистый ISO", "Clean ISO" -> "clean"
            "Штатив / ночь", "Tripod / night" -> "tripod"
            else -> null
        }

        fun fromJson(o: JSONObject): Profile {
            val arr = o.getJSONArray("points")
            val pts = MutableList(arr.length()) {
                val p = arr.getJSONObject(it); PPoint(p.getDouble("t"), p.getDouble("iso"))
            }
            return Profile(
                o.getString("name"), pts, o.optDouble("ev", 0.0),
                runCatching { Metering.valueOf(o.getString("metering")) }.getOrDefault(Metering.MATRIX),
                runCatching { Wb.valueOf(o.getString("wb")) }.getOrDefault(Wb.AUTO),
                o.optInt("burst", 1), o.optInt("nr", 1),
                o.optString("format").takeIf { it.isNotEmpty() }?.let { runCatching { Fmt.valueOf(it) }.getOrNull() },
                o.optBoolean("visible", true),
                o.optString("preset").takeIf { it.isNotEmpty() } ?: legacyPreset(o.getString("name"))
            )
        }
    }
}

object Presets {
    fun all(c: Context): List<Profile> = listOf(
        Profile(c.getString(R.string.p_universal), mutableListOf(
            PPoint(1 / 4000.0, 100.0), PPoint(1 / 250.0, 100.0), PPoint(1 / 125.0, 400.0),
            PPoint(1 / 60.0, 800.0), PPoint(1 / 30.0, 3200.0), PPoint(1 / 15.0, 6400.0)), preset = "universal"),
        Profile(c.getString(R.string.p_motion), mutableListOf(
            PPoint(1 / 8000.0, 100.0), PPoint(1 / 1000.0, 100.0), PPoint(1 / 1000.0, 1600.0),
            PPoint(1 / 500.0, 3200.0), PPoint(1 / 250.0, 6400.0)), burst = 5, preset = "motion"),
        Profile(c.getString(R.string.p_clean), mutableListOf(
            PPoint(1 / 4000.0, 100.0), PPoint(1 / 30.0, 100.0), PPoint(1 / 15.0, 200.0),
            PPoint(1 / 8.0, 800.0), PPoint(1 / 4.0, 1600.0)), noiseReduction = 0, format = Fmt.RAW, preset = "clean"),
        Profile(c.getString(R.string.p_tripod), mutableListOf(
            PPoint(1 / 1000.0, 100.0), PPoint(4.0, 100.0), PPoint(10.0, 200.0)),
            noiseReduction = 0, format = Fmt.RAW, preset = "tripod")
    )
}

object Program {
    fun ev100(p: PPoint) = log2(p.t * p.iso / 100.0)

    /**
     * Clamp the program to what the module can do; the result stays monotonic because
     * clamping is monotonic in each coordinate.
     */
    fun clampTo(points: List<PPoint>, tMin: Double, tMax: Double, isoMin: Double, isoMax: Double) =
        points.map { PPoint(it.t.coerceIn(tMin, tMax), it.iso.coerceIn(isoMin, isoMax)) }

    /**
     * Pick shutter and ISO for the required exposure E = t*ISO.
     * Returns the point and how many stops of exposure are missing (+ = too dark, - = too bright).
     */
    fun solve(points: List<PPoint>, e: Double): Pair<PPoint, Double> {
        val le = ln(e)
        val first = points.first(); val last = points.last()
        val lFirst = ln(first.t) + ln(first.iso)
        val lLast = ln(last.t) + ln(last.iso)
        if (le <= lFirst) return first to (le - lFirst) / ln(2.0)
        if (le >= lLast) return last to (le - lLast) / ln(2.0)
        for (i in 0 until points.size - 1) {
            val a = points[i]; val b = points[i + 1]
            val la = ln(a.t) + ln(a.iso); val lb = ln(b.t) + ln(b.iso)
            if (le in la..lb) {
                if (lb - la < 1e-9) return b to 0.0
                val s = (le - la) / (lb - la)
                val t = kotlin.math.exp(ln(a.t) + s * (ln(b.t) - ln(a.t)))
                val iso = kotlin.math.exp(ln(a.iso) + s * (ln(b.iso) - ln(a.iso)))
                return PPoint(t, iso) to 0.0
            }
        }
        return last to 0.0
    }

    /** Keep the line monotonic: each point must not have a shorter shutter or lower ISO than the previous one. */
    fun normalize(points: MutableList<PPoint>) {
        for (i in 1 until points.size) {
            val p = points[i - 1]; val c = points[i]
            points[i] = PPoint(maxOf(c.t, p.t), maxOf(c.iso, p.iso))
        }
    }
}

object Fmt3 {
    private val shutterStops: List<Double> by lazy {
        // 1/3-stop shutter scale from 1/16000 to 30 s
        val l = ArrayList<Double>()
        var e = -14.0
        while (e <= 5.0 + 1e-9) { l += 2.0.pow(e); e += 1.0 / 3 }
        l
    }
    private val nice = mapOf(
        -14.0 to "1/16000", -13.0 to "1/8000", -12.0 to "1/4000", -11.0 to "1/2000", -10.0 to "1/1000",
        -9.0 to "1/500", -8.0 to "1/250", -7.0 to "1/125", -6.0 to "1/60", -5.0 to "1/30",
        -4.0 to "1/15", -3.0 to "1/8", -2.0 to "1/4", -1.0 to "1/2"
    )

    fun snapShutter(t: Double): Double = shutterStops.minByOrNull { abs(log2(it) - log2(t)) }!!

    fun shutter(t: Double): String {
        if (t >= 0.3) {
            val v = (t * 10).roundToInt() / 10.0
            return if (v == v.toInt().toDouble()) "${v.toInt()}\"" else "$v\""
        }
        val l = log2(t)
        val r = l.roundToInt().toDouble()
        nice[r]?.let { if (abs(l - r) < 0.05) return it }
        val d = 1.0 / t
        val rounded = when {
            d >= 1000 -> (d / 100).roundToInt() * 100
            d >= 100 -> (d / 10).roundToInt() * 10
            else -> d.roundToInt()
        }
        return "1/$rounded"
    }

    fun snapIso(iso: Double): Double {
        val stops = log2(iso / 100.0) * 3
        return 100.0 * 2.0.pow(stops.roundToInt() / 3.0)
    }

    fun iso(iso: Double): String {
        val v = iso.roundToInt()
        val std = listOf(100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500,
            3200, 4000, 5000, 6400, 8000, 10000, 12800)
        val s = std.minByOrNull { abs(it - v) }!!
        return if (abs(s - v) <= s * 0.04) "$s" else "$v"
    }

    fun ev(e: Double): String {
        val r = (e * 3).roundToInt()
        if (r == 0) return "0"
        val sign = if (r > 0) "+" else "−"
        val a = abs(r)
        val whole = a / 3; val frac = a % 3
        val fs = when (frac) { 1 -> "⅓"; 2 -> "⅔"; else -> "" }
        return sign + (if (whole > 0) "$whole" else "") + fs
    }
}

class ProfileStore(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("profiles", Context.MODE_PRIVATE)

    fun load(): MutableList<Profile> {
        val s = sp.getString("list", null) ?: return Presets.all(ctx).toMutableList()
        return runCatching {
            val a = JSONArray(s)
            MutableList(a.length()) { Profile.fromJson(a.getJSONObject(it)) }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: Presets.all(ctx).toMutableList()
    }

    fun save(list: List<Profile>) {
        val a = JSONArray(); list.forEach { a.put(it.toJson()) }
        sp.edit().putString("list", a.toString()).apply()
    }

    var selected: Int
        get() = sp.getInt("sel", 0)
        set(v) { sp.edit().putInt("sel", v).apply() }
}
