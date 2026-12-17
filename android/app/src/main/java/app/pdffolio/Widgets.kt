package app.pdffolio

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Executors

/** The large home screen widget: Continue Reading (your last PDF) and Continue Listening (your last audiobook). */
object Widgets {
    const val EXTRA_AUDIOBOOK = "app.pdffolio.AUDIOBOOK"
    private const val ACTION_TOGGLE = "app.pdffolio.WIDGET_TOGGLE"
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var pending = false

    /** Redraws the widgets soon (calls close together are merged). */
    fun refresh(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) { if (pending) return; pending = true }
        main.postDelayed({
            synchronized(this) { pending = false }
            worker.execute { runCatching { update(app) } }
        }, 600)
    }

    private fun ids(ctx: Context): IntArray =
        AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, ContinueWidget::class.java))

    data class Reading(val file: File, val page: Int, val total: Int)
    data class Listening(val book: Audiobooks.Made, val place: AudiobookProgress.Place, val durations: List<Long>)

    fun reading(prefs: Prefs): Reading? = prefs.recent().firstNotNullOfOrNull { f ->
        if (!f.exists()) return@firstNotNullOfOrNull null
        val p = prefs.progress(f)
        if (p != null && p.first + 1 >= p.second) null else Reading(f, p?.first ?: 0, p?.second ?: 0)
    }

    fun listening(ctx: Context, prefs: Prefs): Listening? {
        val all = Audiobooks.all(ctx, prefs.rootFolder)
        val playing = AudiobookService.playingFolder
        val book = all.firstOrNull { it.folder == playing }
            ?: all.filter { AudiobookProgress.place(it.folder).let { p -> p.started && !p.finished } }.maxByOrNull { AudiobookProgress.place(it.folder).at }
            ?: all.firstOrNull { !AudiobookProgress.place(it.folder).finished }
            ?: return null
        return Listening(book, AudiobookProgress.place(book.folder), AudiobookProgress.durations(book.folder))
    }

    private fun update(ctx: Context) {
        val ids = ids(ctx)
        if (ids.isEmpty()) return
        val prefs = Prefs(ctx)
        val views = RemoteViews(ctx.packageName, R.layout.widget_continue)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val openApp = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), flags)

        // Continue Reading
        val r = reading(prefs)
        if (r != null) {
            views.setTextViewText(R.id.read_title, r.file.nameWithoutExtension)
            val pct = if (r.total > 0) (r.page + 1) * 100 / r.total else 0
            views.setTextViewText(R.id.read_info, if (r.total > 0) "Page ${r.page + 1} of ${r.total} · $pct%" else "Tap to read")
            views.setProgressBar(R.id.read_progress, 100, pct, false)
            thumb(r.file)?.let { views.setImageViewBitmap(R.id.read_cover, it) } ?: views.setImageViewResource(R.id.read_cover, R.drawable.ic_widget_book)
            val open = Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.fromFile(r.file))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            views.setOnClickPendingIntent(R.id.read_row, PendingIntent.getActivity(ctx, 1, open, flags))
        } else {
            views.setTextViewText(R.id.read_title, "Nothing to continue")
            views.setTextViewText(R.id.read_info, "Open a PDF to start")
            views.setProgressBar(R.id.read_progress, 100, 0, false)
            views.setImageViewResource(R.id.read_cover, R.drawable.ic_widget_book)
            views.setOnClickPendingIntent(R.id.read_row, openApp)
        }

        // Continue Listening
        val l = listening(ctx, prefs)
        if (l != null) {
            val total = l.durations.sum()
            val done = if (l.place.finished) total else l.durations.take(l.place.chapter).sum() + l.place.positionMs
            val playing = AudiobookService.isPlaying && AudiobookService.playingFolder == l.book.folder
            views.setTextViewText(R.id.listen_title, l.book.title)
            views.setTextViewText(R.id.listen_info, "Chapter ${l.place.chapter + 1} of ${l.book.chapters.size}" +
                if (total > 0) " · ${formatTime((total - done).coerceAtLeast(0))} left" else "")
            views.setProgressBar(R.id.listen_progress, 100, if (total > 0) (done * 100 / total).toInt() else 0, false)
            val cover = File(l.book.folder, ".cover.jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path, BitmapFactory.Options().apply { inSampleSize = 4 }) }
            cover?.let { views.setImageViewBitmap(R.id.listen_cover, it) } ?: views.setImageViewResource(R.id.listen_cover, R.drawable.ic_widget_headphones)
            // the button: Pause while listening, Resume when you've started, else Play
            views.setImageViewResource(R.id.listen_button_icon, if (playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
            views.setTextViewText(R.id.listen_button_text, when { playing -> "Pause"; l.place.started -> "Resume"; else -> "Play" })
            val toggle = Intent(ctx, ContinueWidget::class.java).setAction(ACTION_TOGGLE).putExtra(EXTRA_AUDIOBOOK, l.book.folder.absolutePath)
            views.setOnClickPendingIntent(R.id.listen_button, PendingIntent.getBroadcast(ctx, 2, toggle, flags))
            val openPlayer = Intent(ctx, MainActivity::class.java).putExtra(EXTRA_AUDIOBOOK, l.book.folder.absolutePath)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            views.setOnClickPendingIntent(R.id.listen_row, PendingIntent.getActivity(ctx, 3, openPlayer, flags))
        } else {
            views.setTextViewText(R.id.listen_title, "No audiobook yet")
            views.setTextViewText(R.id.listen_info, "Make one from a PDF: ⋮ › Make audiobook")
            views.setProgressBar(R.id.listen_progress, 100, 0, false)
            views.setImageViewResource(R.id.listen_cover, R.drawable.ic_widget_headphones)
            views.setImageViewResource(R.id.listen_button_icon, R.drawable.ic_widget_play)
            views.setTextViewText(R.id.listen_button_text, "Open")
            views.setOnClickPendingIntent(R.id.listen_button, openApp)
            views.setOnClickPendingIntent(R.id.listen_row, openApp)
        }
        AppWidgetManager.getInstance(ctx).updateAppWidget(ids, views)
    }

    private fun thumb(f: File): Bitmap? = runCatching { runBlocking { Thumbs.load(f, 160) } }.getOrNull()

    /** The widget's play/pause/resume button: controls the audiobook player without opening the app. */
    internal fun toggle(ctx: Context, folderPath: String, done: () -> Unit) {
        val app = ctx.applicationContext
        val folder = File(folderPath)
        val f = MediaController.Builder(app, SessionToken(app, ComponentName(app, AudiobookService::class.java))).buildAsync()
        f.addListener({
            val c = runCatching { f.get() }.getOrNull()
            if (c != null) {
                if (AudiobookService.parse(c.currentMediaItem)?.first == folder) {
                    if (c.isPlaying) c.pause() else { if (c.playbackState == Player.STATE_ENDED) c.seekTo(0, 0); c.play() }
                } else {
                    val p = AudiobookProgress.place(folder)
                    val items = AudiobookProgress.chapters(folder).indices.map { MediaItem.Builder().setMediaId(AudiobookService.mediaId(folder, it)).build() }
                    if (items.isNotEmpty()) {
                        if (p.finished || p.chapter >= items.size) c.setMediaItems(items, 0, 0) else c.setMediaItems(items, p.chapter, p.positionMs)
                        c.setPlaybackSpeed(AudiobookService.speed(app)); c.prepare(); c.play()
                    }
                }
            }
            // let the command reach the player before letting go of the connection
            main.postDelayed({ MediaController.releaseFuture(f); refresh(app); done() }, 1500)
        }, ContextCompat.getMainExecutor(app))
    }

    internal fun isToggle(intent: Intent) = intent.action == ACTION_TOGGLE
}

class ContinueWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) = Widgets.refresh(context)

    override fun onReceive(context: Context, intent: Intent) {
        if (Widgets.isToggle(intent)) {
            val path = intent.getStringExtra(Widgets.EXTRA_AUDIOBOOK) ?: return
            val result = goAsync()
            Widgets.toggle(context, path) { result.finish() }
            return
        }
        super.onReceive(context, intent)
    }
}
