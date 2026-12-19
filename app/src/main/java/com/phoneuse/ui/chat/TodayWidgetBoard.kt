package com.phoneuse.ui.chat

import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.phoneuse.i18n.Lang
import com.phoneuse.i18n.tr
import com.phoneuse.today.TodayCorner
import com.phoneuse.today.TodayKind
import com.phoneuse.today.TodayLayout
import com.phoneuse.today.TodaySlot
import com.phoneuse.today.TodayTile
import com.phoneuse.today.kind
import com.phoneuse.today.previewMove
import com.phoneuse.today.previewPlacement
import com.phoneuse.today.rowPartner
import com.phoneuse.ui.theme.pu
import kotlin.math.abs
import kotlin.math.roundToInt

/** Opening the editor can clamp the scroll position by several rows under a stationary finger.
 * Wait for real finger movement in the window before tracking the board, including edge scrolling. */
internal class TodayDragGesture(private val down: Offset, private val downInWindow: Offset, private val touchSlop: Float) {
    private var started = false

    fun delta(position: Offset, inWindow: Offset): Offset? {
        if (!started && (inWindow - downInWindow).getDistance() <= touchSlop) return null
        started = true
        return position - down
    }
}

private data class TileDrag(
    val before: TodayLayout,
    val origin: TodaySlot,
    val corner: TodayCorner?,
    val down: Offset,
    val fingerInWindow: Offset,
    val delta: Offset,
)

private class WidgetGrid(val column: Float, val row: Float, val gap: Float, val rtl: Boolean) {
    fun bounds(slot: TodaySlot): Rect {
        val x = (if (rtl) TodayLayout.COLUMNS - slot.col - slot.width else slot.col) * column
        val y = slot.row * row
        return Rect(x, y, x + slot.width * column - gap, y + slot.height * row - gap)
    }

    fun cornerAt(slot: TodaySlot, point: Offset, reach: Float): TodayCorner? {
        val area = bounds(slot)
        val left = when {
            point.x <= area.left + reach -> !rtl
            point.x >= area.right - reach -> rtl
            else -> return null
        }
        val top = when {
            point.y <= area.top + reach -> true
            point.y >= area.bottom - reach -> false
            else -> return null
        }
        return TodayCorner.entries.first { it.left == left && it.top == top }
    }

    fun landing(drag: TileDrag): TodaySlot {
        val slot = drag.origin
        val horizontal = drag.delta.x * (if (rtl) -1 else 1) / column
        val dx = horizontal.roundToInt()
        val dy = (drag.delta.y / row).roundToInt()
        drag.corner?.let { return slot.resized(it, dx, dy) }
        val row = (slot.row + dy).coerceIn(0, TodayLayout.MAX_ROWS - slot.height)
        val column = (slot.col + dx).coerceIn(0, TodayLayout.COLUMNS - slot.width)
        // In a full row the useful horizontal stops are the two tile positions. Crossing the
        // midpoint swaps the pair without first sending the neighbor to a different row.
        val neighbor = if (row == slot.row) drag.before.rowPartner(slot) else null
        val landingColumn = when {
            neighbor == null -> column
            abs(slot.col + horizontal - neighbor.col) <= abs(horizontal) -> neighbor.col
            else -> slot.col
        }
        return slot.copy(col = landingColumn, row = row)
    }

    fun floatingBounds(drag: TileDrag): Rect {
        val start = bounds(drag.origin)
        val corner = drag.corner ?: return start.translate(drag.delta)
        val dx = drag.delta.x
        val dy = drag.delta.y
        val left = corner.left != rtl
        val minWidth = TodayLayout.MIN_WIDTH * column - gap
        val minHeight = row - gap
        val boardRight = TodayLayout.COLUMNS * column - gap
        val boardBottom = TodayLayout.MAX_ROWS * row - gap
        return Rect(
            if (left) (start.left + dx).coerceIn(0f, (start.right - minWidth).coerceAtLeast(0f)) else start.left,
            if (corner.top) (start.top + dy).coerceIn(0f, (start.bottom - minHeight).coerceAtLeast(0f)) else start.top,
            if (left) start.right else (start.right + dx).coerceIn((start.left + minWidth).coerceAtMost(boardRight), boardRight),
            if (corner.top) start.bottom else (start.bottom + dy).coerceIn((start.top + minHeight).coerceAtMost(boardBottom), boardBottom),
        )
    }
}

@Composable
internal fun TodayWidgetBoard(
    tiles: List<TodayTile>,
    actions: TodayTileActions,
    layout: TodayLayout,
    scrollState: ScrollState,
    editing: Boolean,
    selected: TodayKind?,
    onSelect: (TodayKind?) -> Unit,
    onStartEditing: (TodayKind?) -> Unit,
    onPlace: (TodayLayout, TodayLayout) -> Unit,
    revealKind: TodayKind? = null,
    onRevealed: () -> Unit = {},
) {
    val byKind = tiles.associateBy { it.kind }
    val rows = if (editing) TodayLayout.MAX_ROWS else layout.slots.maxOfOrNull { it.row + it.height } ?: 0
    val gap = 8.dp
    val rowStep = todayWidgetRowHeight + gap
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptics = LocalHapticFeedback.current
    val blue = todaySelectionColor
    val colors = pu
    val shape = RoundedCornerShape(18.dp)
    var drag by remember { mutableStateOf<TileDrag?>(null) }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val currentLayout by rememberUpdatedState(layout)
    val currentEditing by rememberUpdatedState(editing)
    val currentSelected by rememberUpdatedState(selected)
    val edit by rememberUpdatedState(onStartEditing)
    val select by rememberUpdatedState(onSelect)
    val commit by rememberUpdatedState(onPlace)

    // The detector stays on this board from the initial down through release. Tile faces and
    // editing controls may recompose without interrupting the finger that picked the tile up.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val grid = with(density) {
            WidgetGrid((maxWidth + gap).toPx() / TodayLayout.COLUMNS, rowStep.toPx(), gap.toPx(), rtl)
        }
        val currentGrid by rememberUpdatedState(grid)
        val edge = with(density) { 44.dp.toPx() }
        val speed = with(density) { 600.dp.toPx() }
        LaunchedEffect(drag?.origin?.kind, scrollState) {
            if (drag == null) return@LaunchedEffect
            var lastTime = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                val seconds = ((now - lastTime) / 1_000_000_000f).coerceAtMost(.04f)
                lastTime = now
                val active = drag ?: break
                val coords = coordinates?.takeIf { it.isAttached } ?: break
                val clip = coords.boundsInWindow()
                val y = active.fingerInWindow.y
                if (active.delta.getDistance() >= density.density * 8 && clip.height > 0) {
                    val scroll = when {
                        y < clip.top + edge -> -((clip.top + edge - y) / edge).coerceIn(0f, 1f)
                        y > clip.bottom - edge -> ((y - clip.bottom + edge) / edge).coerceIn(0f, 1f)
                        else -> 0f
                    }
                    if (scroll != 0f) scrollState.scrollBy(scroll * speed * seconds)
                }
                // If the scroll offset or viewport changed under a stationary finger, keep the
                // floating tile and its snapped outline in sync with the finger on screen.
                val live = drag ?: break
                if (coords.isAttached) {
                    val delta = coords.windowToLocal(live.fingerInWindow) - live.down
                    if (delta != live.delta) drag = live.copy(delta = delta)
                }
            }
        }

        val active = drag
        val target = active?.let(grid::landing)
        val preview = remember(active?.before, active?.origin, target) {
            if (active != null && target != null) active.before.previewPlacement(active.origin, target) else null
        }
        val height = if (rows == 0) 0.dp else rowStep * rows - gap
        Box(
            Modifier.fillMaxWidth().height(height)
                .onGloballyPositioned { coordinates = it }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        val coords = coordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                        val before = currentLayout
                        val slot = before.slots.firstOrNull { currentGrid.bounds(it).contains(down.position) }
                            ?: return@awaitEachGesture
                        val alreadySelected = currentEditing && currentSelected == slot.kind
                        val corner = if (alreadySelected) currentGrid.cornerAt(slot, down.position, 26.dp.toPx()) else null
                        val gesture = TodayDragGesture(down.position, coords.localToWindow(down.position), viewConfiguration.touchSlop)
                        fun dragAt(position: Offset): TileDrag? {
                            val inWindow = coords.localToWindow(position)
                            val delta = gesture.delta(position, inWindow) ?: return null
                            return TileDrag(before, slot, corner, down.position, inWindow, delta)
                        }
                        var start: TileDrag? = null
                        if (corner == null) {
                            // A quick tap or swipe on an unselected tile still belongs to its
                            // contents or the parent scroll container. Claim the stream on hold.
                            val moved = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                do {
                                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                                        ?: return@withTimeoutOrNull false
                                    if (!change.pressed || change.isConsumed || !coords.isAttached) return@withTimeoutOrNull false
                                    start = dragAt(change.position)
                                    if (start != null && alreadySelected) change.consume()
                                } while (start == null)
                                alreadySelected
                            }
                            if (moved == false) return@awaitEachGesture
                            if (moved == null) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        } else {
                            down.consume()
                        }
                        if (currentEditing) select(slot.kind) else edit(slot.kind)
                        drag = start
                        try {
                            while (true) {
                                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                                if (change.id != down.id || change.isConsumed || !coords.isAttached) break
                                val updated = dragAt(change.position)
                                change.consume()
                                if (!change.pressed) {
                                    if (updated == null) break
                                    val landed = currentGrid.landing(updated)
                                    if (landed != slot) updated.before.previewPlacement(slot, landed)?.let { commit(updated.before, it) }
                                    break
                                }
                                drag = updated
                            }
                        } finally {
                            drag = null
                        }
                    }
                },
            contentAlignment = AbsoluteAlignment.TopLeft,
        ) {
            if (editing) {
                Canvas(Modifier.fillMaxSize()) {
                    val mark = colors.textSub.copy(alpha = .45f)
                    for (r in 0..rows) for (c in 0..TodayLayout.COLUMNS) {
                        val x = (c * grid.column - grid.gap / 2).coerceIn(2.dp.toPx(), size.width - 2.dp.toPx())
                        val y = (r * grid.row - grid.gap / 2).coerceIn(2.dp.toPx(), size.height - 2.dp.toPx())
                        drawCircle(mark, 1.6.dp.toPx(), Offset(x, y))
                    }
                }
            }
            fun frame(bounds: Rect, position: () -> IntOffset = { bounds.topLeft.round() }): Modifier = with(density) {
                Modifier.absoluteOffset { position() }
                    .size(bounds.width.toDp(), bounds.height.toDp())
            }
            for (slot in layout.slots) key(slot.kind) {
                val picked = active?.takeIf { it.origin.kind == slot.kind }
                val face = if (picked?.corner != null) target ?: slot else slot
                val arranged = preview?.slots?.find { it.kind == slot.kind } ?: slot
                val resting = grid.bounds(arranged)
                val animatedPosition = animateIntOffsetAsState(resting.topLeft.round(), tween(150), label = "Today tile position")
                val rect = if (picked == null) resting else grid.floatingBounds(picked)
                val requester = remember { BringIntoViewRequester() }
                val revealed by rememberUpdatedState(onRevealed)
                LaunchedEffect(revealKind == slot.kind) {
                    if (revealKind == slot.kind) {
                        requester.bringIntoView()
                        revealed()
                    }
                }
                val surface = frame(rect) { if (picked == null) animatedPosition.value else rect.topLeft.round() }
                    .bringIntoViewRequester(requester)
                    .zIndex(if (picked == null) 0f else 1f)
                    .then(if (picked == null) Modifier else Modifier.graphicsLayer {
                        shadowElevation = 8.dp.toPx()
                        this.shape = shape
                        alpha = .88f
                    })
                WidgetSurface(slot, face, byKind[slot.kind], actions, layout, editing, selected == slot.kind,
                    surface, showHandles = picked == null || picked.corner != null,
                    onSelect = { onSelect(slot.kind) }, onEdit = { onStartEditing(slot.kind) }, onPlace = onPlace)
            }
            if (target != null) {
                val outline = if (preview != null) blue else colors.danger
                Box(frame(grid.bounds(target)).zIndex(2f)
                    .background(outline.copy(alpha = .08f), shape).border(2.dp, outline, shape))
            }
        }
    }
}

@Composable
private fun WidgetSurface(
    slot: TodaySlot, face: TodaySlot, tile: TodayTile?, actions: TodayTileActions, layout: TodayLayout,
    editing: Boolean, isSelected: Boolean, modifier: Modifier, showHandles: Boolean,
    onSelect: () -> Unit, onEdit: () -> Unit, onPlace: (TodayLayout, TodayLayout) -> Unit,
) {
    val name = slot.kind.displayName()
    val noData = tr("No data today", "오늘 표시할 정보 없음")
    val describe = tr("$name, row ${slot.row + 1}, column ${slot.col + 1}, ${face.width} × ${face.height}",
        "$name, ${slot.row + 1}행 ${slot.col + 1}열, ${face.width} × ${face.height}")
    val shape = RoundedCornerShape(18.dp)
    val colors = pu
    val selection = todaySelectionColor
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val commit by rememberUpdatedState(onPlace)
    val accessible = if (!editing) Modifier.semantics(mergeDescendants = tile == null) {
        onLongClick(tr("Edit widget", "위젯 편집")) { onEdit(); true }
    } else {
        val moves = remember(layout, slot, direction) {
            mapOf(
                Key.DirectionUp to layout.previewMove(slot, rowStep = -1, colStep = 0),
                Key.DirectionDown to layout.previewMove(slot, rowStep = 1, colStep = 0),
                Key.DirectionLeft to layout.previewMove(slot, rowStep = 0, colStep = -direction),
                Key.DirectionRight to layout.previewMove(slot, rowStep = 0, colStep = direction),
            )
        }
        val options = remember(layout, slot, moves, Lang.korean) {
            buildList {
                fun action(label: String, after: TodayLayout?) {
                    if (after != null) add(CustomAccessibilityAction(label) { commit(layout, after); true })
                }
                fun resize(label: String, vararg candidates: TodaySlot) {
                    val after = candidates.firstNotNullOfOrNull { candidate ->
                        if (candidate == slot) null else layout.previewPlacement(slot, candidate)
                    }
                    action(label, after)
                }
                action(tr("Move up", "위로 이동"), moves[Key.DirectionUp])
                action(tr("Move down", "아래로 이동"), moves[Key.DirectionDown])
                action(tr("Move left", "왼쪽으로 이동"), moves[Key.DirectionLeft])
                action(tr("Move right", "오른쪽으로 이동"), moves[Key.DirectionRight])
                resize(tr("Wider", "너비 늘리기"), slot.resized(TodayCorner.BOTTOM_RIGHT, 1, 0), slot.resized(TodayCorner.BOTTOM_LEFT, -1, 0))
                resize(tr("Narrower", "너비 줄이기"), slot.resized(TodayCorner.BOTTOM_RIGHT, -1, 0))
                resize(tr("Taller", "높이 늘리기"), slot.resized(TodayCorner.BOTTOM_RIGHT, 0, 1), slot.resized(TodayCorner.TOP_RIGHT, 0, -1))
                resize(tr("Shorter", "높이 줄이기"), slot.resized(TodayCorner.BOTTOM_RIGHT, 0, -1))
            }
        }
        Modifier.onPreviewKeyEvent {
            if (!isSelected || !it.isAltPressed || it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val after = moves[it.key] ?: return@onPreviewKeyEvent false
            commit(layout, after)
            true
        }.clickable(role = Role.Button, onClickLabel = tr("Select widget", "위젯 선택"), onClick = onSelect)
            .semantics {
                contentDescription = if (tile == null) "$describe, $noData" else describe
                selected = isSelected
                customActions = options
            }
    }
    val border = if (editing && isSelected && showHandles) Modifier.border(2.dp, selection, shape)
        .cornerGrips(selection) else Modifier
    Box(modifier.then(accessible).then(border)) {
        Box(Modifier.fillMaxSize().then(if (editing) Modifier.clearAndSetSemantics {} else Modifier)) {
            if (tile != null) TodayTileFace(tile, if (editing) null else actions, face.width, face.height, Modifier.fillMaxSize())
            else Column(Modifier.fillMaxSize().clip(shape).background(colors.surface)
                .border(1.dp, colors.line, shape).padding(14.dp)) {
                Text(name, fontSize = 14.sp, color = colors.text)
                Text(noData, fontSize = 12.sp, color = colors.textSub)
            }
        }
    }
}

private fun Modifier.cornerGrips(color: Color) = drawWithContent {
    drawContent()
    val inset = 6.dp.toPx()
    val length = 8.dp.toPx()
    for (edge in TodayCorner.entries) {
        val left = edge.left
        val top = edge.top
        val corner = Offset(if (left) inset else size.width - inset, if (top) inset else size.height - inset)
        drawLine(color, corner, corner + Offset(if (left) length else -length, 0f), 4.dp.toPx(), StrokeCap.Round)
        drawLine(color, corner, corner + Offset(0f, if (top) length else -length), 4.dp.toPx(), StrokeCap.Round)
    }
}
