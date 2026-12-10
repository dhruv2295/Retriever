// Adapted from the Compose picture-in-picture guide, developer.android.com/develop/ui/compose/system/picture-in-picture
// (its code samples: Apache-2.0). Modified for Retriever: the params follow the video's own shape inside the player's
// bounds, and a screen that leaves turns auto-enter off unless a newer player screen has set it since.

package app.retriever.viewer

import android.app.PictureInPictureParams
import android.os.Build
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import kotlin.math.min
import kotlin.math.roundToInt

/** The platform's limits on a picture-in-picture window's shape (PictureInPictureParams.Builder.setAspectRatio). */
private const val MIN_RATIO = 0.4185f
private const val MAX_RATIO = 2.39f

/** The player screen that last set the activity's params; only it may turn them off as it leaves. */
private var pipOwner: Any? = null

/** Whether the activity shows in a picture-in-picture window now. */
@Composable
internal fun rememberIsInPipMode(): Boolean {
    val activity = LocalActivity.current as? ComponentActivity
    var pip by remember { mutableStateOf(activity?.isInPictureInPictureMode == true) }
    DisposableEffect(activity) {
        val observer = Consumer<PictureInPictureModeChangedInfo> { pip = it.isInPictureInPictureMode }
        activity?.addOnPictureInPictureModeChangedListener(observer)
        onDispose { activity?.removeOnPictureInPictureModeChangedListener(observer) }
    }
    return pip
}

/**
 * While [enter], leaving the app (Home, Recents, another app) moves the activity into a picture-in-picture window of the
 * video's shape ([ratio], width over height), growing from [bounds] (the player's, in the window). Android 12 and later
 * enter by themselves; Android 11 is asked on the user-leave hint.
 */
@Composable
internal fun AutoEnterPip(enter: Boolean, ratio: Float?, bounds: Rect?) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    val on = enter && ratio != null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val owner = remember { Any() }
        LaunchedEffect(on, ratio, bounds) {
            pipOwner = owner
            activity.setPictureInPictureParams(pipParams(on, ratio, bounds))
        }
        DisposableEffect(activity) {
            onDispose {
                if (pipOwner === owner) {
                    pipOwner = null
                    activity.setPictureInPictureParams(PictureInPictureParams.Builder().setAutoEnterEnabled(false).build())
                }
            }
        }
    } else {
        val params by rememberUpdatedState(pipParams(on, ratio, bounds).takeIf { on })
        DisposableEffect(activity) {
            val leave = Runnable { params?.let(activity::enterPictureInPictureMode) }
            activity.addOnUserLeaveHintListener(leave)
            onDispose { activity.removeOnUserLeaveHintListener(leave) }
        }
    }
}

private fun pipParams(autoEnter: Boolean, ratio: Float?, bounds: Rect?): PictureInPictureParams = PictureInPictureParams.Builder().apply {
    if (ratio != null) {
        val shape = ratio.coerceIn(MIN_RATIO, MAX_RATIO)
        setAspectRatio(Rational((shape * 10_000).toInt(), 10_000))
        // The picture inside the player's bounds, as the player fits it: a hint of another shape is ignored.
        bounds?.takeIf { it.width > 0 && it.height > 0 }?.let {
            val w = min(it.width, it.height * shape)
            val h = w / shape
            setSourceRectHint(
                android.graphics.Rect(
                    (it.center.x - w / 2).roundToInt(),
                    (it.center.y - h / 2).roundToInt(),
                    (it.center.x + w / 2).roundToInt(),
                    (it.center.y + h / 2).roundToInt(),
                ),
            )
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAutoEnterEnabled(autoEnter)
}.build()
