// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import helium314.keyboard.latin.BuildConfig
import helium314.keyboard.latin.R
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Tasta: keeps the keyboard up to date from its GitHub releases, in the background.
 *
 * - A job checks the latest release about every 6 hours, only on Wi-Fi (unmetered network).
 * - A newer APK is downloaded and checked: same package, higher version, same signing key as the installed app.
 *   Anything else is thrown away.
 * - It is installed only while the keyboard is hidden, and not within a minute of it being hidden
 *   (installing replaces the app and closes the keyboard). Otherwise the job tries again later.
 * - Android 12 and newer install it silently once this app installed itself before (it is then the "installer of
 *   record"). The first time, or on older Android, a notification asks the user to tap to install.
 * - Only release builds update themselves; the request to GitHub carries no personal data.
 * - Off until the user turns it on: asked once in settings (askAutoUpdate), "Not now" as easy as "Turn on".
 *   App stores (IzzyOnDroid) require this opt-in, since these updates skip the store's own checks.
 */
object TastaUpdater {
    const val PREF_AUTO_UPDATE = "tasta_auto_update"
    const val DEFAULT_AUTO_UPDATE = false
    private const val PREF_ASKED_AUTO_UPDATE = "tasta_update_asked"
    private const val TAG = "TastaUpdater"
    private const val JOB_ID = 0x7a57a
    private const val PERIOD_MS = 6 * 60 * 60 * 1000L
    private const val RELEASES = "https://api.github.com/repos/Beciu/BeciuBoard/releases/latest"
    private const val UA = "BeciuBoard/1.0 (Android; FOSS)"
    private const val CHANNEL = "tasta_updates"
    private const val ACTION_STATUS = "ro.tasta.keyboard.UPDATE_STATUS"
    private const val QUIET_AFTER_HIDE_MS = 60_000L

    /** set by LatinIME: whether the keyboard is on screen now, and when it was last hidden */
    @Volatile @JvmStatic var keyboardShown = false
        set(value) { if (field && !value) lastHidden = SystemClock.elapsedRealtime(); field = value }
    @Volatile private var lastHidden = 0L

    val supported get() = BuildConfig.BUILD_TYPE == "release"

    private fun keyboardInUse() = keyboardShown || SystemClock.elapsedRealtime() - lastHidden < QUIET_AFTER_HIDE_MS

    /** schedule or cancel the background check according to the setting; called at app start and on change */
    fun schedule(context: Context) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        if (!supported || !context.prefs().getBoolean(PREF_AUTO_UPDATE, DEFAULT_AUTO_UPDATE)) {
            scheduler.cancel(JOB_ID)
            return
        }
        if (scheduler.allPendingJobs.any { it.id == JOB_ID }) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setPeriodic(PERIOD_MS)
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(job) }.onFailure { Log.w(TAG, "could not schedule", it) }
    }

    private const val PREF_ASKED_NOTIFICATIONS = "tasta_update_asked_notifications"

    /**
     * Asks once whether to update automatically (only when the user never set the switch), then asks for permissions.
     * [keyboardReady]: false while the setup wizard is still needed; the question waits for a later visit.
     */
    fun askAutoUpdate(activity: android.app.Activity, keyboardReady: Boolean) {
        val prefs = activity.prefs()
        if (!supported || !keyboardReady || prefs.contains(PREF_AUTO_UPDATE) || prefs.getBoolean(PREF_ASKED_AUTO_UPDATE, false)) {
            askNotificationPermission(activity)
            return
        }
        prefs.edit().putBoolean(PREF_ASKED_AUTO_UPDATE, true).apply()
        android.app.AlertDialog.Builder(activity)
            .setTitle(R.string.tasta_update_ask_title)
            .setMessage(R.string.tasta_update_ask_message)
            .setNegativeButton(R.string.tasta_update_ask_no) { _, _ -> prefs.edit().putBoolean(PREF_AUTO_UPDATE, false).apply() }
            .setPositiveButton(R.string.tasta_update_ask_yes) { _, _ ->
                prefs.edit().putBoolean(PREF_AUTO_UPDATE, true).apply()
                schedule(activity)
            }
            // back or a tap outside counts as "Not now": the switch stays off and the question is not repeated
            .setOnDismissListener { askNotificationPermission(activity) }
            .show()
    }

    /** Android 13+: the "tap to install" notification needs permission; asked once, when settings are opened */
    fun askNotificationPermission(activity: android.app.Activity) {
        val ask = ArrayList<String>()
        val prefs = activity.prefs()
        if (supported && Build.VERSION.SDK_INT >= 33 && prefs.getBoolean(PREF_AUTO_UPDATE, DEFAULT_AUTO_UPDATE)
                && !prefs.getBoolean(PREF_ASKED_NOTIFICATIONS, false)
                && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean(PREF_ASKED_NOTIFICATIONS, true).apply()
            ask.add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        // verification codes from text messages (TastaOtp), asked in the same dialog
        if (TastaOtp.shouldAsk(activity)) ask.add(android.Manifest.permission.READ_SMS)
        if (ask.isNotEmpty()) activity.requestPermissions(ask.toTypedArray(), 0x7a5)
    }

    enum class Result { UP_TO_DATE, INSTALLING, WAITING, FAILED }

    /** the whole check; [fromUser]: started from settings (installs even if the keyboard was just used) */
    fun run(context: Context, fromUser: Boolean): Result {
        try {
            val (tag, apkUrl) = latestRelease(TastaOtp.declared(context)) ?: return Result.FAILED
            if (!isNewer(tag.removePrefix("v"), BuildConfig.VERSION_NAME)) return Result.UP_TO_DATE
            val apk = File(context.cacheDir, "update.apk")
            download(apkUrl, apk)
            if (!isTrustedUpdate(context, apk)) {
                apk.delete()
                return Result.FAILED
            }
            if (!fromUser && keyboardInUse()) return Result.WAITING
            install(context, apk)
            return Result.INSTALLING
        } catch (e: Exception) {
            Log.w(TAG, "update check failed", e)
            return Result.FAILED
        }
    }

    private fun get(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", UA)
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        return conn
    }

    /** tag and APK link of the latest release: the "-sms" APK if [sms] (this install asks for READ_SMS), else the other */
    private fun latestRelease(sms: Boolean): Pair<String, String>? {
        val conn = get(RELEASES)
        try {
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            val assets = json.getJSONArray("assets")
            var any: String? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.getString("name")
                if (!name.endsWith(".apk")) continue
                if (name.endsWith("-sms.apk") == sms) return json.getString("tag_name") to a.getString("browser_download_url")
                if (any == null) any = a.getString("browser_download_url")
            }
            // a release with one APK only
            return any?.let { json.getString("tag_name") to it }
        } finally {
            conn.disconnect()
        }
    }

    /** "1.0.10" is newer than "1.0.9"; anything after a '-' (like "-beta") is ignored */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val r = parts(remote)
        val l = parts(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun download(url: String, to: File) {
        var conn = get(url)
        // GitHub sends the file from another host; follow the redirects by hand (https only)
        repeat(5) {
            val code = conn.responseCode
            if (code !in 300..399) return@repeat
            val next = conn.getHeaderField("Location") ?: return@repeat
            conn.disconnect()
            require(next.startsWith("https://")) { "redirect away from https" }
            conn = get(next)
        }
        try {
            require(conn.responseCode == 200) { "download failed: ${conn.responseCode}" }
            to.outputStream().use { out -> conn.inputStream.use { it.copyTo(out) } }
        } finally {
            conn.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("PackageManagerGetSignatures")
    private fun isTrustedUpdate(context: Context, apk: File): Boolean {
        val pm = context.packageManager
        val new: PackageInfo = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES) ?: return false
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        if (new.packageName != context.packageName) return false
        if (new.versionCode <= installed.versionCode) return false
        val newSigs = new.signatures?.toSet() ?: return false
        return newSigs.isNotEmpty() && newSigs == installed.signatures?.toSet()
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(context, StatusReceiver::class.java).setAction(ACTION_STATUS)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(PendingIntent.getBroadcast(context, sessionId, intent, flags).intentSender)
        }
    }

    /** the system asks the user to confirm: show a notification they can tap (a background app may not open screens) */
    private fun askUser(context: Context, confirm: Intent) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.tasta_update_channel),
                NotificationManager.IMPORTANCE_DEFAULT))
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val tap = PendingIntent.getActivity(context, 0, confirm, flags)
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(context, CHANNEL)
            else android.app.Notification.Builder(context)
        val n = builder.setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(context.getString(R.string.tasta_update_ready))
            .setContentText(context.getString(R.string.tasta_update_tap))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(JOB_ID, n) } // no notification permission: the next check or Settings tries again
    }

    class StatusReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    if (fromSettings) {
                        // settings are on screen, so the app may open the system's confirm screen itself
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(confirm) }.onFailure { askUser(context, confirm) }
                    } else askUser(context, confirm)
                }
                PackageInstaller.STATUS_SUCCESS -> File(context.cacheDir, "update.apk").delete()
                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    // Android cancels the install when the user goes to allow "Install unknown apps"; once allowed,
                    // try again right away (once), instead of waiting hours for the next check
                    val apk = File(context.cacheDir, "update.apk")
                    if (retriedAfterAbort || Build.VERSION.SDK_INT < 26 || !apk.exists()) return
                    retriedAfterAbort = true
                    val app = context.applicationContext
                    Thread {
                        repeat(60) { // up to a minute for the user to flip the switch
                            if (app.packageManager.canRequestPackageInstalls()) {
                                runCatching { install(app, apk) }.onFailure { Log.w(TAG, "retry failed", it) }
                                return@Thread
                            }
                            Thread.sleep(1000)
                        }
                    }.start()
                }
                else -> Log.w(TAG, "install failed: $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
            }
        }
    }

    @Volatile private var fromSettings = false
    @Volatile private var retriedAfterAbort = false

    /** "Check for updates" in settings: runs now on any network, reports with a toast */
    fun checkNow(context: Context) {
        val app = context.applicationContext
        Toast.makeText(app, R.string.tasta_update_checking, Toast.LENGTH_SHORT).show()
        Thread {
            fromSettings = true
            val result = run(app, fromUser = true)
            val msg = when (result) {
                Result.UP_TO_DATE -> R.string.tasta_update_none
                Result.INSTALLING -> R.string.tasta_update_installing
                else -> R.string.tasta_update_failed
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    class UpdateJob : JobService() {
        override fun onStartJob(params: JobParameters): Boolean {
            Thread {
                fromSettings = false
                val result = run(applicationContext, fromUser = false)
                // keyboard in use or network trouble: try again later (the system backs off)
                jobFinished(params, result == Result.WAITING || result == Result.FAILED)
            }.start()
            return true
        }

        override fun onStopJob(params: JobParameters) = true
    }
}
