package de.kadr

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.ProgressBar
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Checks GitHub releases of the public repo and installs a newer APK through PackageInstaller. */
object Updater {
    const val REPO = "QwertyQwertovich/svetopis"
    private val main = Handler(Looper.getMainLooper())

    class Release(val version: String, val notes: String, val apkUrl: String, val size: Long)

    fun currentVersion(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    private fun newer(a: String, b: String): Boolean { // a > b ?
        val pa = a.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }; val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun fetchLatest(): Release? = runCatching { fetchApi() }.getOrNull() ?: fetchRedirect()

    /** No API quota needed: github.com/.../releases/latest redirects to /releases/tag/vX.Y */
    private fun fetchRedirect(): Release? {
        val c = URL("https://github.com/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 8000; c.readTimeout = 8000
        try {
            val loc = c.getHeaderField("Location") ?: return null
            val tag = loc.substringAfterLast("/tag/", "").takeIf { it.isNotEmpty() } ?: return null
            return Release(tag.trimStart('v'), "", "https://github.com/$REPO/releases/download/$tag/Svetopis.apk", 0)
        } finally { c.disconnect() }
    }

    private fun fetchApi(): Release? {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 8000; c.readTimeout = 8000
        try {
            if (c.responseCode != 200) return null
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            val assets = o.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk"))
                    return Release(o.getString("tag_name").trimStart('v'), o.optString("body"), a.getString("browser_download_url"), a.optLong("size"))
            }
            return null
        } finally { c.disconnect() }
    }

    /** quiet = automatic check on start: at most once per 6 hours, no message when up to date. */
    fun check(act: Activity, quiet: Boolean) {
        val sp = act.getSharedPreferences("upd", Context.MODE_PRIVATE)
        if (quiet && System.currentTimeMillis() - sp.getLong("last", 0) < 6 * 3600_000L) return
        Thread {
            val r = runCatching { fetchLatest() }.getOrNull()
            sp.edit().putLong("last", System.currentTimeMillis()).apply()
            main.post {
                if (act.isFinishing) return@post
                val cur = currentVersion(act)
                when {
                    r == null -> if (!quiet) Toast.makeText(act, act.getString(R.string.upd_fail), Toast.LENGTH_SHORT).show()
                    !newer(r.version, cur) -> if (!quiet) Toast.makeText(act, act.getString(R.string.upd_latest, cur), Toast.LENGTH_SHORT).show()
                    quiet && sp.getString("skip", "") == r.version -> {}
                    else -> AlertDialog.Builder(act)
                        .setTitle(act.getString(R.string.upd_available, r.version))
                        .setMessage(act.getString(R.string.upd_current, cur) + (if (r.notes.isNotBlank()) "\n\n${r.notes.take(1200)}" else "") +
                            (if (r.size > 0) act.getString(R.string.upd_size, r.size / 1048576.0) else ""))
                        .setPositiveButton(act.getString(R.string.upd_update)) { _, _ -> download(act, r) }
                        .setNeutralButton(act.getString(R.string.upd_skip)) { _, _ -> sp.edit().putString("skip", r.version).apply() }
                        .setNegativeButton(act.getString(R.string.upd_later), null)
                        .show()
                }
            }
        }.start()
    }

    private fun download(act: Activity, r: Release) {
        val bar = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; setPadding(48, 24, 48, 24) }
        val dlg = AlertDialog.Builder(act).setTitle(act.getString(R.string.upd_downloading, r.version)).setView(bar).setCancelable(false).show()
        Thread {
            try {
                val installer = act.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(act.packageName)
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = installer.createSession(params)
                installer.openSession(id).use { s ->
                    var c = URL(r.apkUrl).openConnection() as HttpURLConnection
                    c.instanceFollowRedirects = true
                    c.connectTimeout = 15000; c.readTimeout = 30000
                    val total = c.contentLengthLong.takeIf { it > 0 } ?: r.size
                    s.openWrite("app.apk", 0, total.coerceAtLeast(-1)).use { out ->
                        c.inputStream.use { inp ->
                            val buf = ByteArray(64 * 1024); var done = 0L; var n: Int
                            while (inp.read(buf).also { n = it } > 0) {
                                out.write(buf, 0, n); done += n
                                val p = if (total > 0) (done * 100 / total).toInt() else 0
                                main.post { bar.progress = p }
                            }
                        }
                        s.fsync(out)
                    }
                    val i = Intent(act, InstallReceiver::class.java)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val pi = PendingIntent.getBroadcast(act, 1, i, flags)
                    s.commit(pi.intentSender)
                }
                main.post { dlg.dismiss() }
            } catch (e: Exception) {
                main.post { dlg.dismiss(); Toast.makeText(act, act.getString(R.string.upd_error, e.message ?: ""), Toast.LENGTH_LONG).show() }
            }
        }.start()
    }
}

/** Receives installer status; asks the user to confirm when the system needs it. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> Toast.makeText(ctx, ctx.getString(R.string.upd_not_installed,
                intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ctx.getString(R.string.error)), Toast.LENGTH_LONG).show()
        }
    }
}
