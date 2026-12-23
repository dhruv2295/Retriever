package app.retriever.viewer

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.retriever.R
import app.retriever.core.Retriever
import app.retriever.core.SourceFile
import app.retriever.core.Words
import app.retriever.files.FileAction
import app.retriever.files.FileActionItems
import app.retriever.files.FileActions
import app.retriever.nav.Route
import app.retriever.starred.StarButton
import app.retriever.starred.Starring
import app.retriever.ui.components.PressMenu
import app.retriever.ui.tabular
import org.koin.compose.koinInject
import org.koin.mp.KoinPlatform

/** Compact widths (a phone) keep Share and the overflow in the bar and let Star live in the overflow, so the filename keeps its room. */
private const val STAR_IN_BAR_DP = 600

internal fun starFitsInBar(screenWidthDp: Int) = screenWidthDp >= STAR_IN_BAR_DP

/** A viewer shown beside its list: [toggle] gives it the whole window, or the list its pane back. */
class PaneExpand(val expanded: Boolean, val toggle: () -> Unit)

/** A viewer's own on/off choice (a reader's Wrap lines): in the bar where Star fits or the file has no menu, else first in the menu. */
internal class BarSwitch(val label: String, @param:DrawableRes val icon: Int, val on: Boolean, val flip: () -> Unit)

/**
 * Every viewer's bar: Back (or [navigationIcon]), the filename over an optional [subtitle], then the viewer's own
 * [extraActions], Share, Star and the file menu. [onBack] also closes the viewer when its file is deleted or renamed away.
 * [onSubtitleClick] makes the subtitle a button, said as [subtitleClickLabel]. [similar] adds Find similar: in the bar
 * where Star fits there too, else in the menu; a [switch] sits the same way.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ViewerTopBar(
    title: String,
    uri: String,
    stars: Starring,
    onBack: () -> Unit,
    subtitle: String? = null,
    colors: TopAppBarColors = TopAppBarDefaults.topAppBarColors(),
    navigationIcon: @Composable () -> Unit = {
        IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = Words.strings.back) }
    },
    /** Set for a document or PDF beside its list; null when the viewer has the window anyway. */
    pane: PaneExpand? = null,
    onSubtitleClick: (() -> Unit)? = null,
    subtitleClickLabel: String? = null,
    similar: (() -> Unit)? = null,
    switch: BarSwitch? = null,
    extraActions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = {
            Column {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                subtitle?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = onSubtitleClick?.let { click ->
                            Modifier.clickable(onClickLabel = subtitleClickLabel, role = Role.Button, onClick = click)
                        } ?: Modifier,
                    )
                }
            }
        },
        navigationIcon = navigationIcon,
        actions = {
            extraActions()
            pane?.let { pane ->
                IconButton(onClick = pane.toggle) {
                    if (pane.expanded) {
                        Icon(painterResource(R.drawable.ic_close_fullscreen), contentDescription = Words.strings.showBesideList)
                    } else {
                        Icon(painterResource(R.drawable.ic_open_in_full), contentDescription = Words.strings.fullScreen)
                    }
                }
            }
            ViewerActions(uri, stars, onBack, similar, switch)
        },
        colors = colors,
    )
}

@Composable
private fun SwitchButton(switch: BarSwitch) = IconToggleButton(
    checked = switch.on,
    onCheckedChange = { switch.flip() },
    // A filled circle while on: the theme's primary alone is too close to the other icons to read as on.
    colors = IconButtonDefaults.iconToggleButtonColors(
        checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
        checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ),
) {
    Icon(painterResource(switch.icon), contentDescription = switch.label)
}

@Composable
private fun RowScope.ViewerActions(uri: String, stars: Starring, onDeleted: () -> Unit, similar: (() -> Unit)?, switch: BarSwitch?) {
    val retriever = remember { KoinPlatform.getKoinOrNull()?.getOrNull<Retriever>() }
    val host: FileActions = koinInject()
    var file by remember(uri) { mutableStateOf<SourceFile?>(null) }
    // A file another app opened with Retriever has no row: no share, star or menu, so Find similar sits in the bar.
    var outside by remember(uri) { mutableStateOf(false) }
    LaunchedEffect(uri) {
        file = retriever?.storedFile(uri)?.file
        outside = file == null
    }
    val wide = starFitsInBar(with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp().value.toInt() })
    if (switch != null && (outside || wide)) SwitchButton(switch)
    if (outside) {
        similar?.let { IconButton(onClick = it) { Icon(painterResource(R.drawable.ic_image_search), contentDescription = Words.strings.findSimilar) } }
        return
    }
    val starred by stars.starred.collectAsStateWithLifecycle()
    val on = uri in starred
    IconButton(enabled = file != null, onClick = { file?.let { host.select(it, FileAction.SHARE) {} } }) {
        Icon(painterResource(R.drawable.ic_share), contentDescription = Words.strings.share)
    }
    if (wide && similar != null) {
        IconButton(onClick = similar) { Icon(painterResource(R.drawable.ic_image_search), contentDescription = Words.strings.findSimilar) }
    }
    if (wide) StarButton(on) { stars.toggle(uri) }
    PressMenu(content = { open ->
        IconButton(enabled = file != null, onClick = open) { Icon(painterResource(R.drawable.ic_more_vert), contentDescription = Words.strings.moreOptions) }
    }) { dismiss ->
        val shown = file ?: return@PressMenu
        if (switch != null && !wide) {
            DropdownMenuItem(
                text = { Text(switch.label) },
                leadingIcon = { Icon(painterResource(switch.icon), contentDescription = null) },
                trailingIcon = { if (switch.on) Icon(painterResource(R.drawable.ic_check), contentDescription = null) },
                modifier = Modifier.semantics {
                    role = Role.Checkbox
                    toggleableState = ToggleableState(switch.on)
                },
                onClick = {
                    dismiss()
                    switch.flip()
                },
            )
            HorizontalDivider()
        }
        FileActionItems(shown, dismiss, starred = on, onStar = { stars.set(uri, it) }, onDeleted = onDeleted, similar = similar.takeUnless { wide })
    }
}

/** Previous and next file as visible buttons around "2 of 5", under the viewer; nothing when the list holds no neighbour. */
@Composable
internal fun ViewerStepBar(uri: String, onOpen: (Route) -> Unit) {
    val queue: ViewerQueue = koinInject()
    val near = remember(uri) { queue.neighbors(uri) }
    val label = near.label ?: return
    val step = { to: SourceFile? -> to?.let { Opener.routeFor(it) }?.let(onOpen) }
    BottomAppBar {
        IconButton(enabled = near.previous != null, onClick = { step(near.previous) }) {
            Icon(painterResource(R.drawable.ic_skip_previous), contentDescription = Words.strings.previousFile)
        }
        Spacer(Modifier.weight(1f))
        Text(label, style = MaterialTheme.typography.labelLarge.tabular())
        Spacer(Modifier.weight(1f))
        IconButton(enabled = near.next != null, onClick = { step(near.next) }) {
            Icon(painterResource(R.drawable.ic_skip_next), contentDescription = Words.strings.nextFile)
        }
    }
}
