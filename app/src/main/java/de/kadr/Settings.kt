package de.kadr

import android.content.Context

/** App-wide settings (not per profile). */
class AppSettings(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var jpegQuality: Int
        get() = sp.getInt("jq", 95); set(v) = sp.edit().putInt("jq", v).apply()
    var noise: Int // 0 off, 1 fast, 2 high quality
        get() = sp.getInt("nr", 1); set(v) = sp.edit().putInt("nr", v).apply()
    var sharp: Int // 0 off, 1 normal, 2 high
        get() = sp.getInt("edge", 1); set(v) = sp.edit().putInt("edge", v).apply()
    var sound: Boolean
        get() = sp.getBoolean("sound", true); set(v) = sp.edit().putBoolean("sound", v).apply()
    var fixRaw: Boolean
        get() = sp.getBoolean("fixraw", true); set(v) = sp.edit().putBoolean("fixraw", v).apply()

    var geo: Boolean
        get() = sp.getBoolean("geo", true); set(v) = sp.edit().putBoolean("geo", v).apply()
    var maxJpegMb: Int // 0 = no limit
        get() = sp.getInt("maxmb", 0); set(v) = sp.edit().putInt("maxmb", v).apply()
    var autoUpdate: Boolean
        get() = sp.getBoolean("autoupd", true); set(v) = sp.edit().putBoolean("autoupd", v).apply()

    var author: String
        get() = sp.getString("author", "") ?: ""; set(v) = sp.edit().putString("author", v.trim()).apply()
    var watermark: Boolean
        get() = sp.getBoolean("wm", false); set(v) = sp.edit().putBoolean("wm", v).apply()
    var videoQuality: Int
        get() = sp.getInt("vq", 0); set(v) = sp.edit().putInt("vq", v).apply()

    companion object { const val FOLDER = "DCIM/Kadr" }
}

/** Recents shows a cached title per task; give it the current (localised) app name explicitly. */
@Suppress("DEPRECATION")
fun android.app.Activity.setAppTaskName() {
    runCatching { setTaskDescription(android.app.ActivityManager.TaskDescription(getString(R.string.app_name))) }
}
