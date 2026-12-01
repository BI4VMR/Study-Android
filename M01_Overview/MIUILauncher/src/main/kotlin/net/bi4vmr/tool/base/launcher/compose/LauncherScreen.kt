package net.bi4vmr.tool.base.launcher.compose

import android.content.Context
import android.content.pm.LauncherApps
import android.graphics.Rect as AndroidRect
import android.os.Process
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * Compose 版桌面。
 *
 * 结构对应 View 版：
 * ```
 * LauncherScreen (DragLayer)
 *  ├─ HorizontalPager (Workspace)
 *  │   └─ PageGrid (CellLayout)
 *  ├─ PageIndicator
 *  ├─ HotseatBar (Dock)
 *  └─ DragGhost
 * ```
 */
@Composable
fun LauncherScreen(controller: LauncherController) {
    val pagerState = rememberPagerState(pageCount = { controller.pages.size.coerceAtLeast(1) })
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val pagePaddingPx = with(density) { 8.dp.toPx() }
    val hotseatPaddingPx = with(density) { 8.dp.toPx() }
    val edgeWidthPx = with(density) { 24.dp.toPx() }

    var geometry by remember {
        mutableStateOf(
            LauncherGeometry(
                pagePadding = pagePaddingPx,
                hotseatPadding = hotseatPaddingPx,
            ),
        )
    }
    val geometryState = rememberUpdatedState(geometry)

    // 拖拽落位动画期间，Ghost 使用这个位置；null 表示仍在跟手。
    var dropPosition by remember { mutableStateOf<Offset?>(null) }

    // 页面数量减少后，保证 Pager 的当前页仍在有效范围内。
    LaunchedEffect(controller.pages.size) {
        val last = controller.pages.lastIndex.coerceAtLeast(0)
        if (pagerState.currentPage > last) pagerState.scrollToPage(last)
    }

    // 悬停 150ms 后再挤位，避免在图标之间快速划过时布局闪烁。
    val drag = controller.drag
    LaunchedEffect(drag?.targetPage, drag?.hoverIndex) {
        val state = controller.drag ?: return@LaunchedEffect
        if (state.dropPending) return@LaunchedEffect
        val index = state.hoverIndex
        if (index < 0) return@LaunchedEffect
        delay(150)
        // 等待期间可能已经松手或切换了目标，不能再修改布局。
        if (controller.drag !== state || state.dropPending) return@LaunchedEffect
        controller.applyPreview(index)
    }

    // 手指停在左右边缘时自动翻页；翻页完成后重新计算悬停格。
    // key 使用 DragState 本身，避免 edge/currentPage 变化时取消正在执行的翻页动画。
    LaunchedEffect(drag) {
        if (drag == null) return@LaunchedEffect

        while (true) {
            delay(600)

            val current = controller.drag ?: return@LaunchedEffect
            if (current.dropPending) return@LaunchedEffect
            val direction = current.edge
            if (direction == 0) continue

            val target = pagerState.currentPage + direction
            if (target !in controller.pages.indices || target == pagerState.currentPage) {
                continue
            }

            pagerState.animateScrollToPage(target)

            val after = controller.drag ?: return@LaunchedEffect
            if (after !== current || after.dropPending) return@LaunchedEffect
            val targetCell = targetAt(
                finger = after.finger,
                ghostCenter = after.ghostCenter,
                geometry = geometryState.value,
                pages = controller.pages,
                continuousPage = pagerState.currentPage + pagerState.currentPageOffsetFraction,
            )
            if (targetCell != null) {
                controller.updateTarget(targetCell.page, targetCell.index)
            } else {
                controller.clearTarget()
            }
        }
    }

    BackHandler(enabled = pagerState.currentPage != 0 && controller.drag == null) {
        scope.launch { pagerState.animateScrollToPage(0) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(controller, pagerState) {
                awaitEachGesture {
                    if (!controller.loaded) return@awaitEachGesture

                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial,
                    )
                    val g = geometryState.value
                    val continuousPage =
                        pagerState.currentPage + pagerState.currentPageOffsetFraction
                    val hit = hitTest(
                        position = down.position,
                        geometry = g,
                        pages = controller.pages,
                        hotseat = controller.hotseat,
                        continuousPage = continuousPage,
                    ) ?: return@awaitEachGesture

                    // 先观察长按；如果用户是在滑动，不消费事件，交给 Pager 正常翻页。
                    val longPressed = awaitLongPress(
                        down = down,
                        timeoutMillis = viewConfiguration.longPressTimeoutMillis,
                        slop = viewConfiguration.touchSlop,
                    )
                    if (!longPressed) return@awaitEachGesture

                    val cellRect = if (hit.page == LauncherController.HOTSEAT_PAGE) {
                        g.hotseatCellRect(hit.index)
                    } else {
                        g.pageCellRect(hit.page, hit.index, continuousPage)
                    }
                    val ghostSize = if (hit.page == LauncherController.HOTSEAT_PAGE) {
                        Size(g.hotseatCellW, g.hotseatCellH)
                    } else {
                        Size(g.pageCellW, g.pageCellH)
                    }

                    if (!controller.startDrag(
                            page = hit.page,
                            index = hit.index,
                            finger = down.position,
                            cellRect = cellRect,
                            ghostSize = ghostSize,
                        )
                    ) {
                        return@awaitEachGesture
                    }

                    // 从这一刻开始消费事件，避免图标点击和 Pager 滑动同时触发。
                    down.consume()
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    dropPosition = null

                    // 如果 Pager 还处于惯性滑动中，先吸附到最近页，避免拖拽过程中页面继续滚动。
                    scope.launch {
                        val nearest = (pagerState.currentPage +
                                pagerState.currentPageOffsetFraction)
                            .roundToInt()
                            .coerceIn(0, controller.pages.lastIndex.coerceAtLeast(0))
                        pagerState.scrollToPage(nearest)
                    }

                    fun updateAt(finger: Offset) {
                        controller.onFinger(finger)
                        val state = controller.drag ?: return
                        val gg = geometryState.value
                        val target = targetAt(
                            finger = finger,
                            ghostCenter = state.ghostCenter,
                            geometry = gg,
                            pages = controller.pages,
                            continuousPage =
                                pagerState.currentPage + pagerState.currentPageOffsetFraction,
                        )
                        if (target != null) {
                            controller.updateTarget(target.page, target.index)
                        } else {
                            controller.clearTarget()
                        }
                        controller.setEdge(
                            edgeAt(
                                finger = finger,
                                geometry = gg,
                                target = target,
                                currentPage = pagerState.currentPage,
                                pageCount = controller.pages.size,
                                edgeWidth = edgeWidthPx,
                            ),
                        )
                    }

                    updateAt(down.position)
                    dragUntilUp(down.id) { updateAt(it) }
                    controller.setEdge(0)

                    val result = controller.prepareDrop() ?: return@awaitEachGesture
                    val finalGeometry = geometryState.value
                    val targetRect = if (result.page == LauncherController.HOTSEAT_PAGE) {
                        finalGeometry.hotseatCellRect(result.index)
                    } else {
                        finalGeometry.pageCellRect(
                            page = result.page,
                            index = result.index,
                            continuousPage =
                                pagerState.currentPage + pagerState.currentPageOffsetFraction,
                        )
                    }
                    val start = controller.drag?.position ?: targetRect.topLeft
                    val end = Offset(
                        x = targetRect.center.x - ghostSize.width / 2f,
                        y = targetRect.center.y - ghostSize.height / 2f,
                    )

                    // 落位动画放到组合作用域中执行，避免在受限的 pointerInput 协程里调用 Animatable。
                    dropPosition = start
                    scope.launch {
                        Animatable(start, Offset.VectorConverter)
                            .animateTo(end, tween(200, easing = FastOutSlowInEasing)) {
                                dropPosition = value
                            }
                        controller.commitDrop(result)
                        dropPosition = null
                    }
                }
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding(),
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = controller.drag == null,
                beyondViewportPageCount = 2,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .onGloballyPositioned {
                        geometry = geometry.copy(workspace = it.boundsInRoot())
                    },
                key = { it },
            ) { page ->
                PageGrid(
                    slots = controller.pages.getOrNull(page).orEmpty(),
                    onLaunch = { launchApp(context, it) },
                )
            }

            PageIndicator(
                pageCount = controller.pages.size.coerceAtLeast(1),
                progress = pagerState.currentPage + pagerState.currentPageOffsetFraction,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(24.dp),
            )

            HotseatBar(
                slots = controller.hotseat,
                onLaunch = { launchApp(context, it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(96.dp)
                    .onGloballyPositioned {
                        geometry = geometry.copy(hotseat = it.boundsInRoot())
                    },
            )
        }

        // 拖拽中的图标浮层。它不依赖 Pager 页面是否被回收，因此跨页拖拽时不会被取消。
        val state = controller.drag
        if (state != null) {
            DragGhost(
                entry = state.entry,
                position = dropPosition ?: state.position,
                size = state.ghostSize,
                showTitle = state.sourcePage != LauncherController.HOTSEAT_PAGE,
                dropping = dropPosition != null,
            )
        }

        if (!controller.loaded) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.25f)),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = Color.White)
            }
        }
    }
}

/* ----- 页面与 Dock ----- */

@Composable
private fun PageGrid(
    slots: List<LauncherEntry?>,
    onLaunch: (LauncherEntry) -> Unit,
) {
    val density = LocalDensity.current
    val padding = 8.dp

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val cellW = (maxWidth - padding * 2f) / LauncherController.COUNT_X.toFloat()
        val cellH = (maxHeight - padding * 2f) / LauncherController.COUNT_Y.toFloat()

        slots.forEachIndexed { index, entry ->
            entry ?: return@forEachIndexed
            key(entry.info.id) {
                val target = with(density) {
                    IntOffset(
                        x = (padding + cellW * (index % LauncherController.COUNT_X).toFloat())
                            .roundToPx(),
                        y = (padding + cellH * (index / LauncherController.COUNT_X).toFloat())
                            .roundToPx(),
                    )
                }
                val offset by animateIntOffsetAsState(
                    targetValue = target,
                    animationSpec = tween(200),
                    label = "pageCell",
                )
                LauncherIconCell(
                    entry = entry,
                    showTitle = true,
                    onLaunch = onLaunch,
                    modifier = Modifier
                        .offset { offset }
                        .size(cellW, cellH),
                )
            }
        }
    }
}

@Composable
private fun HotseatBar(
    slots: List<LauncherEntry?>,
    onLaunch: (LauncherEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val padding = 8.dp

    BoxWithConstraints(modifier = modifier) {
        val cellW = (maxWidth - padding * 2f) /
                LauncherController.HOTSEAT_COUNT.toFloat()

        slots.forEachIndexed { index, entry ->
            entry ?: return@forEachIndexed
            key(entry.info.id) {
                val target = with(density) {
                    IntOffset(
                        x = (padding + cellW * index.toFloat()).roundToPx(),
                        y = 0,
                    )
                }
                val offset by animateIntOffsetAsState(
                    targetValue = target,
                    animationSpec = tween(200),
                    label = "hotseatCell",
                )
                LauncherIconCell(
                    entry = entry,
                    showTitle = false,
                    onLaunch = onLaunch,
                    modifier = Modifier
                        .offset { offset }
                        .width(cellW)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun LauncherIconCell(
    entry: LauncherEntry,
    showTitle: Boolean,
    onLaunch: (LauncherEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable { onLaunch(entry) }
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val iconModifier = Modifier.size(if (showTitle) 50.dp else 52.dp)
            if (entry.icon != null) {
                Image(
                    bitmap = entry.icon,
                    contentDescription = entry.info.title,
                    modifier = iconModifier,
                    contentScale = ContentScale.Fit,
                )
            } else {
                Box(
                    modifier = iconModifier
                        .clip(CircleShape)
                        .background(Color(0xFF607D8B)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = entry.info.title.take(1),
                        color = Color.White,
                        fontSize = 20.sp,
                    )
                }
            }

            if (showTitle) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = entry.info.title,
                    modifier = Modifier.fillMaxWidth(),
                    color = Color.White,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    style = TextStyle(
                        shadow = Shadow(
                            color = Color.Black.copy(alpha = 0.8f),
                            offset = Offset(0f, 1f),
                            blurRadius = 2f,
                        ),
                    ),
                )
            }
        }
    }
}

@Composable
private fun PageIndicator(
    pageCount: Int,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    androidx.compose.foundation.Canvas(modifier = modifier) {
        if (pageCount <= 0) return@Canvas
        val gap = 12.dp.toPx()
        val radius = 3.dp.toPx()
        val totalWidth = (pageCount - 1) * gap
        val startX = (size.width - totalWidth) / 2f
        val centerY = size.height / 2f

        for (i in 0 until pageCount) {
            drawCircle(
                color = Color.White.copy(alpha = 0.4f),
                radius = radius,
                center = Offset(startX + i * gap, centerY),
            )
        }

        val p = progress.coerceIn(0f, (pageCount - 1).toFloat())
        drawCircle(
            color = Color.White,
            radius = radius * 1.3f,
            center = Offset(startX + p * gap, centerY),
        )
    }
}

@Composable
private fun DragGhost(
    entry: LauncherEntry,
    position: Offset,
    size: Size,
    showTitle: Boolean,
    dropping: Boolean,
) {
    val density = LocalDensity.current
    val width: Dp = with(density) { size.width.toDp() }
    val height: Dp = with(density) { size.height.toDp() }
    // 拖拽时略微放大，落位时恢复原始大小。
    val scale by animateFloatAsState(
        targetValue = if (dropping) 1f else 1.08f,
        animationSpec = tween(200),
        label = "ghostScale",
    )

    Box(
        modifier = Modifier
            .offset { position.round() }
            .size(width, height)
            .zIndex(10f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = 0.9f
            }
            .shadow(8.dp, RoundedCornerShape(12.dp))
            .background(Color.Black.copy(alpha = 0.12f), RoundedCornerShape(12.dp)),
    ) {
        LauncherIconCell(
            entry = entry,
            showTitle = showTitle,
            onLaunch = {},
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/* ----- 手势 ----- */

/**
 * 等待长按。
 *
 * 在 [PointerEventPass.Initial] 阶段观察事件，不消费事件；如果用户在长按前滑动，
 * 直接返回 false，让 Pager 正常翻页。
 */
private suspend fun AwaitPointerEventScope.awaitLongPress(
    down: PointerInputChange,
    timeoutMillis: Long,
    slop: Float,
): Boolean {
    var canceled = false
    val completed = withTimeoutOrNull(timeoutMillis) {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null || !change.pressed) {
                canceled = true
                return@withTimeoutOrNull Unit
            }
            if ((change.position - down.position).getDistance() > slop) {
                canceled = true
                return@withTimeoutOrNull Unit
            }
        }
    }
    return completed == null && !canceled
}

/** 消费并跟踪拖拽事件，直到手指抬起或触摸序列被取消。 */
private suspend fun AwaitPointerEventScope.dragUntilUp(
    pointerId: PointerId,
    onMove: (Offset) -> Unit,
) {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == pointerId } ?: return
        change.consume()
        onMove(change.position)
        if (!change.pressed) return
    }
}

/* ----- 几何计算 ----- */

private data class CellHit(val page: Int, val index: Int)

private data class LauncherGeometry(
    val workspace: Rect = Rect.Zero,
    val hotseat: Rect = Rect.Zero,
    val pagePadding: Float = 0f,
    val hotseatPadding: Float = 0f,
) {
    val pageCellW: Float
        get() = ((workspace.width - pagePadding * 2f) /
                LauncherController.COUNT_X.toFloat()).coerceAtLeast(1f)

    val pageCellH: Float
        get() = ((workspace.height - pagePadding * 2f) /
                LauncherController.COUNT_Y.toFloat()).coerceAtLeast(1f)

    val hotseatCellW: Float
        get() = ((hotseat.width - hotseatPadding * 2f) /
                LauncherController.HOTSEAT_COUNT.toFloat()).coerceAtLeast(1f)

    val hotseatCellH: Float
        get() = hotseat.height.coerceAtLeast(1f)

    fun pageCellRect(page: Int, index: Int, continuousPage: Float): Rect {
        val pageLeft = workspace.left +
                (page - continuousPage) * workspace.width +
                pagePadding
        val column = index % LauncherController.COUNT_X
        val row = index / LauncherController.COUNT_X
        val left = pageLeft + column * pageCellW
        val top = workspace.top + pagePadding + row * pageCellH
        return Rect(
            left = left,
            top = top,
            right = left + pageCellW,
            bottom = top + pageCellH,
        )
    }

    fun hotseatCellRect(index: Int): Rect {
        val left = hotseat.left + hotseatPadding + index * hotseatCellW
        return Rect(
            left = left,
            top = hotseat.top,
            right = left + hotseatCellW,
            bottom = hotseat.bottom,
        )
    }

    fun hotseatIndexAt(position: Offset, clamp: Boolean = false): Int? {
        val column = ((position.x - hotseat.left - hotseatPadding) / hotseatCellW)
            .toInt()
        return when {
            clamp -> column.coerceIn(0, LauncherController.HOTSEAT_COUNT - 1)
            column in 0 until LauncherController.HOTSEAT_COUNT -> column
            else -> null
        }
    }

    fun pageIndexAt(
        position: Offset,
        page: Int,
        continuousPage: Float,
        clamp: Boolean = false,
    ): Int? {
        val pageLeft = workspace.left +
                (page - continuousPage) * workspace.width +
                pagePadding
        val column = ((position.x - pageLeft) / pageCellW).toInt()
        val row = ((position.y - workspace.top - pagePadding) / pageCellH).toInt()

        return when {
            clamp -> row.coerceIn(0, LauncherController.COUNT_Y - 1) *
                    LauncherController.COUNT_X +
                    column.coerceIn(0, LauncherController.COUNT_X - 1)
            column in 0 until LauncherController.COUNT_X &&
                    row in 0 until LauncherController.COUNT_Y ->
                row * LauncherController.COUNT_X + column
            else -> null
        }
    }
}

private fun hitTest(
    position: Offset,
    geometry: LauncherGeometry,
    pages: List<List<LauncherEntry?>>,
    hotseat: List<LauncherEntry?>,
    continuousPage: Float,
): CellHit? {
    if (geometry.hotseat.contains(position)) {
        val index = geometry.hotseatIndexAt(position) ?: return null
        return if (hotseat.getOrNull(index) != null) {
            CellHit(LauncherController.HOTSEAT_PAGE, index)
        } else {
            null
        }
    }

    if (!geometry.workspace.contains(position) || pages.isEmpty()) return null
    val page = continuousPage.roundToInt().coerceIn(0, pages.lastIndex)
    val index = geometry.pageIndexAt(position, page, continuousPage) ?: return null
    return if (pages.getOrNull(page)?.getOrNull(index) != null) {
        CellHit(page, index)
    } else {
        null
    }
}

private fun targetAt(
    finger: Offset,
    ghostCenter: Offset,
    geometry: LauncherGeometry,
    pages: List<List<LauncherEntry?>>,
    continuousPage: Float,
): CellHit? {
    if (geometry.hotseat.contains(finger)) {
        val index = geometry.hotseatIndexAt(ghostCenter, clamp = true)
            ?: geometry.hotseatIndexAt(finger, clamp = true)
            ?: return null
        return CellHit(LauncherController.HOTSEAT_PAGE, index)
    }

    if (!geometry.workspace.contains(finger) || pages.isEmpty()) return null
    val page = continuousPage.roundToInt().coerceIn(0, pages.lastIndex)
    val index = geometry.pageIndexAt(
        position = ghostCenter,
        page = page,
        continuousPage = continuousPage,
        clamp = true,
    ) ?: return null
    return CellHit(page, index)
}

private fun edgeAt(
    finger: Offset,
    geometry: LauncherGeometry,
    target: CellHit?,
    currentPage: Int,
    pageCount: Int,
    edgeWidth: Float,
): Int {
    if (target == null || target.page == LauncherController.HOTSEAT_PAGE) return 0
    return when {
        finger.x < geometry.workspace.left + edgeWidth && currentPage > 0 -> -1
        finger.x > geometry.workspace.right - edgeWidth && currentPage < pageCount - 1 -> 1
        else -> 0
    }
}

/* ----- 启动应用 ----- */

private fun launchApp(context: Context, entry: LauncherEntry) {
    val bounds = AndroidRect(0, 0, 0, 0)
    try {
        context.getSystemService(LauncherApps::class.java).startMainActivity(
            entry.info.component,
            Process.myUserHandle(),
            bounds,
            null,
        )
    } catch (e: Exception) {
        Toast.makeText(context, "无法启动：${entry.info.title}", Toast.LENGTH_SHORT).show()
    }
}
