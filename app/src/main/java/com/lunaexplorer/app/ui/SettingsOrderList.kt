package com.lunaexplorer.app.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DragIndicator
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

private class SettingsOrderViewport(val scroll: ScrollState) {
    var coordinates: LayoutCoordinates? = null
}

private val LocalSettingsOrderViewport = compositionLocalOf<SettingsOrderViewport?> { null }

@Composable
internal fun SettingsScrollPane(scroll: ScrollState, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val viewport = remember(scroll) { SettingsOrderViewport(scroll) }
    Box(modifier.fillMaxWidth().onGloballyPositioned { viewport.coordinates = it }) {
        Column(Modifier.fillMaxWidth().fastVerticalScroll(scroll).padding(horizontal = 20.dp)) {
            CompositionLocalProvider(LocalSettingsOrderViewport provides viewport) { content() }
        }
    }
}

@Composable
internal fun <T : Any> SettingsOrderList(
    choices: List<T>,
    shown: List<T>,
    title: (T) -> String,
    icon: (T) -> ImageVector?,
    onChange: (List<T>) -> Unit,
    emptyLabel: String = "No actions shown",
    shownHeader: (@Composable (List<T>, Int) -> Unit)? = null,
    availableHeader: (@Composable (List<T>, Int) -> Unit)? = null,
    shownFooter: (@Composable () -> Unit)? = null,
    shownExtra: (@Composable (T) -> Unit)? = null,
    availableAction: (@Composable (T) -> Unit)? = null,
    onMove: ((Int, Int) -> Unit)? = null,
) {
    val viewport = LocalSettingsOrderViewport.current
    val scroll = viewport?.scroll
    val rows = remember { mutableMapOf<T, LayoutCoordinates>() }
    var drag by remember(shown, viewport) { mutableStateOf<OrderDrag?>(null) }
    fun rowCenter(index: Int): Float? = rows[shown[index]]?.takeIf { it.isAttached }?.let {
        it.localToRoot(Offset(0f, it.size.height / 2f)).y
    }
    fun destination(active: OrderDrag): Int {
        val center = active.startCenter + active.pointer - active.startPointer
        var target = active.index
        while (target > 0 && (rowCenter(target - 1) ?: Float.NEGATIVE_INFINITY) >= center) target--
        while (target < shown.lastIndex && (rowCenter(target + 1) ?: Float.POSITIVE_INFINITY) <= center) target++
        return target
    }
    fun move(from: Int, to: Int) {
        if (from == to) return
        if (onMove != null) onMove(from, to)
        else onChange(shown.toMutableList().apply { add(to, removeAt(from)) })
    }

    val density = LocalDensity.current
    LaunchedEffect(drag != null, viewport, shown) {
        if (drag == null || viewport == null) return@LaunchedEffect
        var previous = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val active = drag ?: break
            val bounds = viewport.coordinates?.takeIf { it.isAttached }?.boundsInRoot()
            val delta = if (bounds == null) 0f else with(density) {
                val edge = 64.dp.toPx().coerceAtMost(bounds.height / 3f)
                val top = bounds.top + edge
                val bottom = bounds.bottom - edge
                val strength = when {
                    edge <= 0f -> 0f
                    active.pointer < top && (rowCenter(0) ?: top) < top -> (active.pointer - top) / edge
                    active.pointer > bottom && (rowCenter(shown.lastIndex) ?: bottom) > bottom -> (active.pointer - bottom) / edge
                    else -> 0f
                }.coerceIn(-1f, 1f)
                val elapsed = ((now - previous) / 1_000_000_000f).coerceAtMost(.05f)
                700.dp.toPx() * elapsed * strength
            }
            previous = now
            if (delta != 0f) viewport.scroll.scrollBy(delta)
        }
    }

    SettingsSectionHeading("Shown", divider = false)
    if (shown.isEmpty()) Text(emptyLabel, style = MaterialTheme.typography.bodyMedium)
    val active = drag
    val scrollY = if (active != null) scroll?.value ?: 0 else 0
    val target = active?.let(::destination)
    shown.forEachIndexed { index, item ->
        shownHeader?.invoke(shown, index)
        key(item) {
            val label = title(item)
            val offset = active?.takeIf { it.index == index }?.offset(scrollY)
            val dragging = offset != null
            Box(Modifier.fillMaxWidth().zIndex(if (dragging) 1f else 0f).onGloballyPositioned { rows[item] = it }) {
                Surface(
                    modifier = if (offset != null) Modifier.graphicsLayer { translationY = offset } else Modifier,
                    shape = MaterialTheme.shapes.small,
                    color = if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
                    shadowElevation = if (dragging) 6.dp else 0.dp,
                ) {
                    SettingsOrderRow(label, icon(item), leading = {
                        SettingsOrderHandle(label, index > 0, index < shown.lastIndex,
                            onStep = { move(index, index + it) },
                            onStart = { pointer ->
                                if (drag == null) rowCenter(index)?.let {
                                    drag = OrderDrag(index, it, pointer, pointer, scroll?.value ?: 0)
                                }
                            },
                            onDrag = { pointer ->
                                drag?.takeIf { it.index == index }?.let { drag = it.copy(pointer = pointer) }
                            },
                            onEnd = { commit ->
                                drag?.takeIf { it.index == index }?.let { current ->
                                    drag = null
                                    if (commit) move(index, destination(current))
                                }
                            })
                    }) {
                        shownExtra?.invoke(item)
                        ToolIcon(Icons.Outlined.Close, "Remove $label") { onChange(shown - item) }
                    }
                }
                if (target == index && !dragging) {
                    HorizontalDivider(Modifier.align(if (index < active.index) Alignment.TopCenter else Alignment.BottomCenter),
                        thickness = 2.dp, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }

    shownFooter?.invoke()

    val available = choices.filterNot { it in shown }
    if (available.isNotEmpty()) {
        SettingsSectionHeading("Available")
        available.forEachIndexed { index, item ->
            availableHeader?.invoke(available, index)
            key(item) {
                val label = title(item)
                SettingsOrderRow(label, icon(item)) {
                    if (availableAction != null) availableAction(item)
                    else ToolIcon(Icons.Outlined.Add, "Add $label") { onChange(shown + item) }
                }
            }
        }
    }
}

private data class OrderDrag(val index: Int, val startCenter: Float, val startPointer: Float, val pointer: Float, val startScroll: Int) {
    fun offset(scroll: Int): Float = pointer - startPointer + scroll - startScroll
}

@Composable
private fun SettingsOrderRow(label: String, icon: ImageVector?, leading: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        leading?.invoke()
        if (icon != null) {
            Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
        }
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        trailing()
    }
}

@Composable
private fun SettingsOrderHandle(label: String, canMoveUp: Boolean, canMoveDown: Boolean, onStep: (Int) -> Unit,
    onStart: (Float) -> Unit, onDrag: (Float) -> Unit, onEnd: (Boolean) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val start by rememberUpdatedState(onStart)
    val update by rememberUpdatedState(onDrag)
    val finish by rememberUpdatedState(onEnd)
    val enabled = canMoveUp || canMoveDown
    val gesture = if (enabled) Modifier.pointerInput(Unit) {
        fun rootY(position: Offset): Float? = coordinates?.takeIf { it.isAttached }?.localToRoot(position)?.y
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val originalY = rootY(down.position) ?: return@awaitEachGesture
            val first = awaitVerticalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                ?: return@awaitEachGesture
            start(originalY)
            var dropped = false
            try {
                rootY(first.position)?.let(update)
                dropped = verticalDrag(first.id) { change ->
                    rootY(change.position)?.let(update)
                    change.consume()
                }
            } finally {
                finish(dropped)
            }
        }
    } else Modifier
    Box(gesture.onGloballyPositioned { coordinates = it }) {
        IconButton(onClick = { menu = true }, enabled = enabled, modifier = Modifier.semantics {
            customActions = buildList {
                if (canMoveUp) add(CustomAccessibilityAction("Move up") { onStep(-1); true })
                if (canMoveDown) add(CustomAccessibilityAction("Move down") { onStep(1); true })
            }
        }) {
            Icon(Icons.Outlined.DragIndicator, "Reorder $label", Modifier.size(21.dp))
        }
        FastDropdownMenu(menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Move up") }, enabled = canMoveUp, onClick = {
                menu = false
                onStep(-1)
            })
            DropdownMenuItem(text = { Text("Move down") }, enabled = canMoveDown, onClick = {
                menu = false
                onStep(1)
            })
        }
    }
}
