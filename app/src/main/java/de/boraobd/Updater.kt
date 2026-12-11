package de.boraobd

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(val version: String, val notes: String, val apkUrl: String, val pageUrl: String)

/**
 * Updates from the public GitHub releases of this app: the newest release that is
 * not a pre-release, with the asset obd2-board.apk. Installed with the Android
 * package installer; Android asks the user to confirm.
 */
object Updater {
    private const val API = "https://api.github.com/repos/ziegemann83/OBD2-Board/releases/latest"
    private const val APK_NAME = "obd2-board.apk"
    const val ACTION_INSTALL_STATUS = "de.boraobd.INSTALL_STATUS"

    fun localVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (e: Exception) {
        "0"
    }

    private const val PAGE = "https://github.com/ziegemann83/OBD2-Board/releases"

    /**
     * Network call: run on a background thread. Returns null when there is no newer version.
     * If api.github.com cannot be reached (some hotspots fail to resolve it), the release page
     * on github.com is asked instead: its redirect names the newest version.
     */
    fun check(ctx: Context): UpdateInfo? = try {
        checkApi(ctx)
    } catch (e: java.io.IOException) {
        checkPage(ctx) ?: throw e
    }

    private fun checkPage(ctx: Context): UpdateInfo? {
        val conn = URL("$PAGE/latest").openConnection() as HttpURLConnection
        val tag = try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "OBD2-Board-App")
            conn.responseCode
            conn.getHeaderField("Location")?.substringAfterLast("/tag/", "")?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        } ?: return null
        if (!Versions.isNewer(tag, localVersion(ctx))) return null
        return UpdateInfo(
            version = tag.removePrefix("v"),
            notes = "Die Änderungen stehen auf der Release-Seite.",
            apkUrl = "$PAGE/download/$tag/$APK_NAME",
            pageUrl = "$PAGE/tag/$tag",
        )
    }

    private fun checkApi(ctx: Context): UpdateInfo? {
        val conn = URL(API).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "OBD2-Board-App")
            if (conn.responseCode != 200) throw IllegalStateException("GitHub antwortet mit ${conn.responseCode}")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name")
            if (!Versions.isNewer(tag, localVersion(ctx))) return null
            val assets = json.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name") == APK_NAME) {
                    return UpdateInfo(
                        version = tag.removePrefix("v"),
                        notes = json.optString("body", ""),
                        apkUrl = a.getString("browser_download_url"),
                        pageUrl = json.optString("html_url", ""),
                    )
                }
            }
            return null
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Downloads the APK into an installer session and commits it; Android then shows
     * its "Update installieren?" dialog. Run on a background thread.
     */
    fun install(ctx: Context, info: UpdateInfo, progress: (Int) -> Unit) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            val conn = URL(info.apkUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "OBD2-Board-App")
            try {
                if (conn.responseCode != 200) throw IllegalStateException("Download: HTTP ${conn.responseCode}")
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    session.openWrite(APK_NAME, 0, if (total > 0) total else -1).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = (done * 100 / total).toInt()
                                if (pct != lastPct) progress(pct).also { lastPct = pct }
                            }
                        }
                        session.fsync(out)
                    }
                }
            } finally {
                conn.disconnect()
            }
            val intent = Intent(ctx, InstallReceiver::class.java).setAction(ACTION_INSTALL_STATUS)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(ctx, sessionId, intent, flags)
            session.commit(pi.intentSender)
        } catch (e: Exception) {
            session.abandon()
            throw e
        } finally {
            session.close()
        }
    }
}

/** Receives the installer status; opens Android's confirmation dialog. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { ctx.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // the app is restarted by Android
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unbekannter Fehler"
                Engine.get(ctx).diag.add("Update fehlgeschlagen: $msg")
                Toast.makeText(ctx, "Update fehlgeschlagen: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
