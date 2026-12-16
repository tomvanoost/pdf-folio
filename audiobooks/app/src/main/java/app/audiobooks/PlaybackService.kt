package app.audiobooks

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** Plays a book's chapters one after another, also with the screen off, and keeps saving where you are. */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private val handler = Handler(Looper.getMainLooper())
    private val saver = object : Runnable {
        override fun run() {
            if (player.isPlaying) save()
            handler.postDelayed(this, 5_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Library.init(this)
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) = save()
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = save()
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    val (id, index) = parse(player.currentMediaItem) ?: return
                    Library.fixDuration(id, index, player.duration.takeIf { it != C.TIME_UNSET } ?: return)
                }
                if (state == Player.STATE_ENDED) save()
            }
        })
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(open)
            .setCallback(object : MediaSession.Callback {
                // Items arrive from the screen with only their id: fill in the file and the titles here.
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> =
                    Futures.immediateFuture(mediaItems.map { resolve(it) }.toMutableList())
            })
            .build()
        handler.post(saver)
    }

    private fun resolve(item: MediaItem): MediaItem {
        val (id, index) = parse(item) ?: return item
        val book = Library.get(id) ?: return item
        val file = Library.chapterFile(book, index)
        return item.buildUpon()
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(book.chapters[index].title)
                    .setArtist(book.title)
                    .setAlbumTitle(book.title)
                    .setArtworkUri(Library.coverFile(book)?.let { Uri.fromFile(it) })
                    .build()
            )
            .build()
    }

    private fun save() {
        val (id, index) = parse(player.currentMediaItem) ?: return
        val ended = player.playbackState == Player.STATE_ENDED
        Library.saveProgress(id, index, player.currentPosition, finished = ended)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            save()
            stopSelf()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        save()
        session?.release()
        player.release()
        session = null
        super.onDestroy()
    }

    companion object {
        fun mediaId(bookId: String, index: Int) = "$bookId|$index"
        fun parse(item: MediaItem?): Pair<String, Int>? {
            val parts = item?.mediaId?.split('|') ?: return null
            if (parts.size != 2) return null
            return parts[0] to (parts[1].toIntOrNull() ?: return null)
        }
    }
}
