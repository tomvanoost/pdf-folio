package app.pdffolio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates the app from the GitHub releases (tags v1.13, v1.13.1, ...): checks when the app starts and installs a newer
 * version right away; while the app stays open it checks every few hours and offers "Update now".
 * After an update Android closes the app; [UpdatedReceiver] opens it again.
 */
object Updater {
    private const val RELEASES = "https://api.github.com/repos/tomvanoost/pdf-folio/releases?per_page=30"
    private const val CHECK_EVERY_MS = 3L * 60 * 60 * 1000

    data class Release(val version: String, val apkUrl: String, val size: Long)

    sealed interface State {
        data object Idle : State
        data class Available(val release: Release) : State
        data class Downloading(val release: Release, val progress: Float) : State
        data class Installing(val release: Release) : State
        data class NeedsPermission(val release: Release) : State
        data class Failed(val release: Release, val message: String) : State
    }

    var state by mutableStateOf<State>(State.Idle)
        private set
    private var lastCheck = 0L
    private var startedOnce = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun current(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    /** "1.13.1" > "1.13" > "1.12.1". */
    fun newer(a: String, b: String): Boolean {
        fun parts(v: String) = v.trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** The newest Android release (tag v<number>… with an .apk), from the GitHub releases list. */
    fun pickLatest(json: String): Release? {
        val arr = JSONArray(json)
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { !it.optBoolean("draft") && !it.optBoolean("prerelease") }
            .mapNotNull { r ->
                val tag = r.optString("tag_name")
                if (!Regex("^v\\d+(\\.\\d+)*$").matches(tag)) return@mapNotNull null // skips windows-v… releases
                val assets = r.optJSONArray("assets") ?: return@mapNotNull null
                val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .firstOrNull { it.optString("name").endsWith(".apk", true) } ?: return@mapNotNull null
                Release(tag.removePrefix("v"), apk.getString("browser_download_url"), apk.optLong("size"))
            }
            .reduceOrNull { a, b -> if (newer(b.version, a.version)) b else a }
    }

    private suspend fun fetchLatest(): Release? = withContext(Dispatchers.IO) {
        val c = URL(RELEASES).openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 15_000; c.readTimeout = 15_000
        try {
            if (c.responseCode != 200) throw IOException("GitHub answered ${c.responseCode}")
            pickLatest(c.inputStream.bufferedReader().readText())
        } finally { c.disconnect() }
    }

    /** Looks for a newer version. With [install], downloads and installs it straight away. */
    fun check(ctx: Context, install: Boolean) {
        val app = ctx.applicationContext
        if (state is State.Downloading || state is State.Installing) return
        lastCheck = System.currentTimeMillis()
        scope.launch {
            val latest = runCatching { fetchLatest() }.getOrNull() ?: return@launch
            if (!newer(latest.version, current(app))) { state = State.Idle; return@launch }
            state = State.Available(latest)
            if (install) update(app)
        }
    }

    /** Called when the app comes to the front: on start it installs updates, later it only offers them. */
    fun onResume(ctx: Context) {
        // back from the "install unknown apps" setting: carry on with the update
        if (state is State.NeedsPermission && canInstall(ctx)) { update(ctx); return }
        if (!startedOnce) { startedOnce = true; check(ctx, install = true); return }
        if (System.currentTimeMillis() - lastCheck > CHECK_EVERY_MS) check(ctx, install = false)
    }

    fun canInstall(ctx: Context) = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    /** Opens the setting that lets PDF Folio install its updates (needed once). */
    fun openInstallPermission(ctx: Context) {
        runCatching {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun dismiss() { if (state is State.Available || state is State.Failed || state is State.NeedsPermission) state = State.Idle }

    /** Downloads the newer APK and hands it to Android's installer. */
    fun update(ctx: Context) {
        val app = ctx.applicationContext
        val release = when (val s = state) {
            is State.Available -> s.release
            is State.Failed -> s.release
            is State.NeedsPermission -> s.release
            else -> return
        }
        if (!canInstall(app)) { state = State.NeedsPermission(release); return }
        state = State.Downloading(release, 0f)
        scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) { download(app, release) }
                state = State.Installing(release)
                withContext(Dispatchers.IO) { install(app, apk) }
            } catch (e: Exception) {
                state = State.Failed(release, e.message ?: "The update couldn't be downloaded")
            }
        }
    }

    private fun download(ctx: Context, r: Release): File {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        val out = File(dir, "PDF-Folio-${r.version}.apk")
        if (out.exists() && r.size > 0 && out.length() == r.size) return out
        dir.listFiles()?.forEach { it.delete() }
        var url = URL(r.apkUrl)
        var c: HttpURLConnection
        var hops = 0
        while (true) { // GitHub sends the file from another host
            c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000; c.readTimeout = 30_000
            val code = c.responseCode
            if (code in 300..399 && hops++ < 5) { url = URL(url, c.getHeaderField("Location")); c.disconnect(); continue }
            if (code != 200) throw IOException("Download failed ($code)")
            break
        }
        val total = c.contentLengthLong.takeIf { it > 0 } ?: r.size
        val part = File(dir, out.name + ".part")
        try {
            c.inputStream.use { input ->
                part.outputStream().use { o ->
                    val buf = ByteArray(1 shl 16); var done = 0L; var shown = 0f
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        o.write(buf, 0, n); done += n
                        if (total > 0) {
                            val p = done.toFloat() / total
                            if (p - shown > 0.01f) { shown = p; scope.launch { state = State.Downloading(r, p) } }
                        }
                    }
                }
            }
        } finally { c.disconnect() }
        if (r.size > 0 && part.length() != r.size) { part.delete(); throw IOException("The download was incomplete") }
        if (!part.renameTo(out)) throw IOException("Couldn't save the update")
        return out
    }

    private fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            // From the second update on, Android 12+ lets an app update itself without asking.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallStatusReceiver::class.java), flags)
            s.commit(pi.intentSender)
        }
    }

    internal fun onInstallStatus(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android wants a tap on "Update": show its dialog
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                runCatching { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> {} // the app is replaced and restarted by UpdatedReceiver
            else -> {
                val release = (state as? State.Installing)?.release ?: return
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                state = if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, 0) == PackageInstaller.STATUS_FAILURE_ABORTED)
                    State.Available(release) else State.Failed(release, msg ?: "The update couldn't be installed")
            }
        }
    }
}

class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updater.onInstallStatus(context, intent)
}

/** After an update: open PDF Folio again (or, where Android doesn't allow that, show a notification to open it). */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(open) }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("updates") == null)
            nm.createNotificationChannel(NotificationChannel("updates", "Updates", NotificationManager.IMPORTANCE_DEFAULT))
        val pi = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, "updates")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("PDF Folio is updated to ${Updater.current(context)}")
            .setContentText("Tap to open")
            .setContentIntent(pi).setAutoCancel(true)
            .setTimeoutAfter(10 * 60 * 1000L)
            .build()
        runCatching { nm.notify(7001, n) }
    }
}

/** Checks for updates while the app is open and shows "Update available" when there is one. */
@Composable
fun UpdateBanner(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { while (true) { delay(15 * 60 * 1000L); Updater.onResume(ctx) } }
    val s = Updater.state
    if (s is Updater.State.Idle) return
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.SystemUpdate, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                val (title, sub) = when (s) {
                    is Updater.State.Available -> "Update available: ${s.release.version}" to "You have ${Updater.current(ctx)}"
                    is Updater.State.Downloading -> "Downloading ${s.release.version}… ${(s.progress * 100).toInt()}%" to "The app restarts when it's done"
                    is Updater.State.Installing -> "Installing ${s.release.version}…" to "The app restarts in a moment"
                    is Updater.State.NeedsPermission -> "Update available: ${s.release.version}" to "Allow PDF Folio to install updates (once)"
                    is Updater.State.Failed -> "Update ${s.release.version} failed" to s.message
                    Updater.State.Idle -> "" to ""
                }
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f), maxLines = 2)
                if (s is Updater.State.Downloading) LinearProgressIndicator(progress = { s.progress }, Modifier.fillMaxWidth().padding(top = 6.dp))
                if (s is Updater.State.Installing) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
            }
            when (s) {
                is Updater.State.Available, is Updater.State.Failed -> {
                    Button(onClick = { Updater.update(ctx) }, contentPadding = PaddingValues(horizontal = 14.dp)) {
                        Text(if (s is Updater.State.Failed) "Try again" else "Update now")
                    }
                    IconButton(onClick = { Updater.dismiss() }) { Icon(Icons.Default.Close, "Later") }
                }
                is Updater.State.NeedsPermission -> {
                    Button(onClick = { Updater.openInstallPermission(ctx) }, contentPadding = PaddingValues(horizontal = 14.dp)) { Text("Allow") }
                    IconButton(onClick = { Updater.dismiss() }) { Icon(Icons.Default.Close, "Later") }
                }
                else -> {}
            }
        }
    }
}
