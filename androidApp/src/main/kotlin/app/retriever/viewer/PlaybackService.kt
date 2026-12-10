// Adapted from androidx/media demos/session_service DemoPlaybackService.kt (Apache-2.0). Modified for Retriever: the
// player and its session belong to the player route (PlayerViewModel), so the service only hosts the playing recording's
// session for its notification and lock-screen controls, and stops with the task.

package app.retriever.viewer

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import app.retriever.MainActivity
import app.retriever.R
import com.google.common.util.concurrent.ListenableFuture
import java.util.UUID

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build().apply { setSmallIcon(R.drawable.ic_notification) })
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = playing

    // The player lives with the app's screens, which go with the task: so does the sound.
    override fun onTaskRemoved(rootIntent: Intent?) = pauseAllPlayersAndStopSelf()

    internal companion object {
        /** The recording whose route bound this service ([BackgroundPlayback]); main thread only. */
        var playing: MediaSession? = null
    }
}

/** [player]'s session while it may play on in the background: [start] when it plays, [end] when it's done. */
internal class BackgroundPlayback(private val app: Context, private val player: Player) {
    private var session: MediaSession? = null

    /** Keeps [PlaybackService] bound while [session] lives; nothing else uses the controller. */
    private var binding: ListenableFuture<MediaController>? = null

    fun start() {
        if (session != null) return
        // Unique: a step to the next recording builds its session before the last route lets go of its own.
        val s = MediaSession.Builder(app, player)
            .setId(UUID.randomUUID().toString())
            .setSessionActivity(
                PendingIntent.getActivity(
                    app,
                    OPEN_PLAYER,
                    // The open activity comes back as it was, the player on top, as from the launcher.
                    Intent(app, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
        session = s
        PlaybackService.playing = s
        binding = MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync()
    }

    fun end() {
        binding?.let(MediaController::releaseFuture)
        binding = null
        session?.let {
            if (PlaybackService.playing === it) PlaybackService.playing = null
            it.release()
            // Releasing takes the notification away; this ends the service Media3 started for it.
            app.stopService(Intent(app, PlaybackService::class.java))
        }
        session = null
    }

    private companion object {
        /** Request code apart from the indexing notifications' (0 to 2), which also open MainActivity. */
        const val OPEN_PLAYER = 3
    }
}
