package io.rustterm.terminal

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the newest GitHub release of the app itself (the guest system has its
 * own updater) and hands the APK to Android's DownloadManager, whose completion
 * notification opens the system installer.
 */
object AppUpdate {
    private const val API = "https://api.github.com/repos/gymnasticst/rustterm/releases/latest"

    data class Release(val version: String, val apkUrl: String?, val pageUrl: String, val notes: String)

    /** Parses the JSON of GitHub's `releases/latest`; returns null when it is unusable. */
    fun parse(json: String): Release? = try {
        val o = JSONObject(json)
        val version = o.optString("tag_name").removePrefix("v").trim().takeIf { it.isNotEmpty() }
        val assets = o.optJSONArray("assets")
        var apk: String? = null
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name")
                if (name.endsWith(".apk", ignoreCase = true) && !name.contains("debug", ignoreCase = true)) {
                    apk = a.optString("browser_download_url").takeIf { it.isNotEmpty() }
                    break
                }
            }
        }
        version?.let { Release(it, apk, o.optString("html_url"), o.optString("body")) }
    } catch (e: Exception) {
        null
    }

    /** Compares dotted numeric versions; returns <0, 0 or >0 like a comparator. */
    fun compare(a: String, b: String): Int {
        val left = numbers(a)
        val right = numbers(b)
        for (i in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrElse(i) { 0 }
            val r = right.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    fun isNewer(current: String, candidate: String): Boolean = compare(candidate, current) > 0

    private fun numbers(v: String): List<Int> =
        v.trim().removePrefix("v").split('.', '-', '+').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }

    /** Runs a blocking request off the caller's thread; failures are reported as null. */
    fun fetch(timeoutMs: Int = 8000): Release? = try {
        val conn = URL(API).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "RustTerm-Android")
            if (conn.responseCode != 200) null
            else conn.inputStream.bufferedReader().use { parse(it.readText()) }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    /** Checks in the background and shows the result on the UI thread. */
    fun check(activity: Activity, current: String) {
        Thread({
            val release = fetch()
            activity.runOnUiThread { showResult(activity, current, release) }
        }, "app-update").start()
    }

    private fun showResult(activity: Activity, current: String, release: Release?) {
        val tr = { s: String -> L10n.t(activity, s) }
        val builder = AlertDialog.Builder(activity).setTitle(tr("App update"))
        when {
            release == null -> builder
                .setMessage(tr("Could not reach GitHub. Check the connection and try again."))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            isNewer(current, release.version) -> builder
                .setMessage(
                    tr("Installed version") + " " + current + "\n" +
                        tr("Available version") + " " + release.version +
                        (release.notes.take(400).takeIf { it.isNotBlank() }?.let { "\n\n$it" } ?: "")
                )
                .setPositiveButton(tr("Download APK")) { _, _ ->
                    if (release.apkUrl != null && download(activity, release.apkUrl, release.version)) {
                        activity.runOnUiThread {
                            AlertDialog.Builder(activity)
                                .setMessage(tr("Download started. The notification opens the installer when it finishes."))
                                .setPositiveButton(android.R.string.ok, null)
                                .show()
                        }
                    } else {
                        openPage(activity, release.pageUrl)
                    }
                }
                .setNeutralButton(tr("Open release page")) { _, _ -> openPage(activity, release.pageUrl) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            else -> builder
                .setMessage(tr("Version") + " " + current + " " + tr("is up to date."))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun openPage(activity: Activity, url: String) {
        try {
            activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            // No browser installed: nothing else to offer.
        }
    }

    /** Enqueues the APK download; returns false when the system downloader is unavailable. */
    fun download(ctx: Context, apkUrl: String, version: String): Boolean = try {
        val manager = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("RustTerm $version")
            .setMimeType("application/vnd.android.package-archive")
            .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, "RustTerm-$version.apk")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        manager.enqueue(request)
        true
    } catch (e: Exception) {
        false
    }
}
