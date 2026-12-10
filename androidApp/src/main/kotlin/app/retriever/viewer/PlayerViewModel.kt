package app.retriever.viewer

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import app.retriever.nav.PlayerRoute
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the player screen shows: the picture and controls, or a plain failure with a way out. */
sealed interface PlayerUi {
    data object Ready : PlayerUi

    data object Failed : PlayerUi
}

/**
 * Owns the one [ExoPlayer] of a player route, so the screen only attaches a view.
 * Media3 handles audio focus and the headphones-unplugged pause itself (its docs say not to write that by hand).
 * A recording, once played, gets a media session hosted by [PlaybackService] ([BackgroundPlayback]): it plays on after
 * the app is left, with a notification and lock-screen controls. A video goes on only in picture-in-picture (PlayerScreen).
 */
class PlayerViewModel(context: Context, private val handle: SavedStateHandle, val route: PlayerRoute) : ViewModel() {

    internal val audio = route.mime.startsWith("audio/")

    private val _ui = MutableStateFlow<PlayerUi>(PlayerUi.Ready)
    val ui: StateFlow<PlayerUi> = _ui

    internal val listener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            _ui.value = PlayerUi.Failed
            background.end()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying && audio) background.start()
        }

        // An ended (or failed) recording has nothing left to control: its notification and the service go until it plays again.
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) background.end()
        }
    }

    val player: ExoPlayer = ExoPlayer.Builder(context.applicationContext)
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setHandleAudioBecomingNoisy(true)
        // The screen may turn off while a recording plays; Media3 holds the lock only while it plays.
        .setWakeMode(if (audio) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NONE)
        .build()
        .apply {
            // The notification and lock screen show the file's name, not tags inside it. The app's name is the second line:
            // without an artist, Android 17's media controls print "null" there.
            val app = context.applicationInfo.loadLabel(context.packageManager)
            setMediaItem(MediaItem.Builder().setUri(route.uri).setMediaMetadata(MediaMetadata.Builder().setTitle(route.title).setArtist(app).build()).build())
            // A saved position (a recreated entry after the process died) beats where the search hit pointed.
            seekTo(handle[POSITION] ?: route.startMs)
            prepare()
            // A video tapped in a list plays at once, as in Google Photos. A recording, or a step to the next file (no
            // origin), waits paused for Play: those must not start sound by themselves. Not again after a restore.
            playWhenReady = route.origin.isNotEmpty() && route.mime.startsWith("video/") && handle.get<Long>(POSITION) == null
        }

    private val background = BackgroundPlayback(context.applicationContext, player)

    init {
        player.addListener(listener)
    }

    /**
     * Leaving the app: a recording plays on (its session keeps it going). A video, unless picture-in-picture kept the
     * activity started, pauses and keeps the place; stopping also gives the decoders and buffers back (Media3: free them
     * for other apps). The item and the position stay for [onStart].
     */
    fun onStop() {
        handle[POSITION] = player.currentPosition
        if (audio) return
        player.pause()
        player.stop()
    }

    /** Back in front: load the item again, still paused where it was. Not after a failure, which keeps its message. */
    fun onStart() {
        if (player.playbackState == Player.STATE_IDLE && _ui.value == PlayerUi.Ready) player.prepare()
    }

    override fun onCleared() {
        background.end()
        player.release()
    }

    private companion object {
        const val POSITION = "position"
    }
}
