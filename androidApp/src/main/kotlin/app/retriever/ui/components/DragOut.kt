// Adapted from androidx compose foundation draganddrop/DragAndDropSource.kt and AndroidDragAndDropSource.android.kt
// (Apache-2.0, Copyright The Android Open Source Project). Modified for Retriever: the drag starts when the finger moves
// after a long press, not at the long press, so a long press alone still opens the element's menu.

package app.retriever.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropSourceModifierNode
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draw.CacheDrawModifierNode
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize

/**
 * Lets [transfer]'s data be dragged into another app (split screen, a desktop window): a finger held, then moved, or a
 * mouse pressed, then moved. A move before the long press is a scroll. Taps and long presses stay with the element's own
 * handlers: this only watches the Initial pass.
 */
internal fun Modifier.dragOut(transfer: (Offset) -> DragAndDropTransferData?): Modifier = this then DragOutElement(transfer)

private data class DragOutElement(val transfer: (Offset) -> DragAndDropTransferData?) : ModifierNodeElement<DragOutNode>() {
    override fun create() = DragOutNode(transfer)

    override fun update(node: DragOutNode) {
        node.transfer = transfer
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "dragOut"
    }
}

private class DragOutNode(var transfer: (Offset) -> DragAndDropTransferData?) :
    DelegatingNode(),
    LayoutAwareModifierNode {
    private var size = IntSize.Zero

    /** The element as last drawn, which the drag carries under the finger. */
    private var picture: GraphicsLayer? = null

    init {
        delegate(
            CacheDrawModifierNode {
                val layer = obtainGraphicsLayer().apply { record { drawContent() } }
                picture = layer
                onDrawWithContent { drawLayer(layer) }
            },
        )
    }

    private val source = delegate(
        DragAndDropSourceModifierNode { at ->
            val layer = picture ?: return@DragAndDropSourceModifierNode
            val data = transfer(at) ?: return@DragAndDropSourceModifierNode
            startDragAndDropTransfer(data, size.toSize()) { drawLayer(layer) }
        },
    )

    init {
        delegate(
            SuspendingPointerInputModifierNode {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val heldAt = down.uptimeMillis + if (down.type == PointerType.Mouse) 0 else viewConfiguration.longPressTimeoutMillis
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                        if (change == null || !change.pressed) break
                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            // Where the element was picked up: Compose starts nothing for a point outside it.
                            if (change.uptimeMillis >= heldAt) source.requestDragAndDropTransfer(down.position)
                            break
                        }
                    }
                }
            },
        )
    }

    override fun onRemeasured(size: IntSize) {
        this.size = size
        source.onRemeasured(size)
    }

    override fun onPlaced(coordinates: LayoutCoordinates) = source.onPlaced(coordinates)
}
