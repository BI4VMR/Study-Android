package net.bi4vmr.tool.base.launcher.compose

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import net.bi4vmr.tool.base.launcher.ItemInfo
import net.bi4vmr.tool.base.launcher.LauncherModel

/**
 * Compose 版桌面中的一个图标。
 *
 * [info] 中保留数据库主键、组件名和原始位置，[icon] 是已经转换成 Compose 可绘制格式的图标。
 * 同一个图标在分页/挤位动画中通过 [ItemInfo.id] 保持稳定的组合身份。
 */
data class LauncherEntry(
    val info: ItemInfo,
    val icon: ImageBitmap?,
)

/**
 * 拖拽状态。
 *
 * 与 View 版 `DragLayer` 中的字段一一对应：
 * - [position]：拖拽 Ghost 左上角（根容器坐标）；
 * - [finger]：手指位置（根容器坐标）；
 * - [targetPage]：当前悬停页，[HOTSEAT_PAGE] 表示 Dock；
 * - [baseline] / [baselineHotseat]：进入目标容器时的快照，用于反复计算挤位和回退；
 * - [edge]：-1 左边缘、1 右边缘、0 无。
 */
class DragState(
    val entry: LauncherEntry,
    val sourcePage: Int,
    val sourceIndex: Int,
    val touchOffset: Offset,
    val ghostSize: Size,
) {
    var position by mutableStateOf(Offset.Zero)
    var finger by mutableStateOf(Offset.Zero)
    var targetPage by mutableIntStateOf(sourcePage)
    var hoverIndex by mutableIntStateOf(-1)
    var edge by mutableIntStateOf(0)

    var baseline: List<LauncherEntry?>? = null
    var baselineHotseat: List<LauncherEntry?>? = null

    var appliedPage by mutableIntStateOf(Int.MIN_VALUE)
    var appliedIndex by mutableIntStateOf(-1)

    /**
     * 松手后落点已经确定。
     *
     * 这个标记用于阻止延迟的挤位、边缘翻页等协程在落位动画期间继续修改布局。
     */
    var dropPending: Boolean = false
        internal set

    val ghostCenter: Offset
        get() = position + Offset(ghostSize.width / 2f, ghostSize.height / 2f)
}

/** 松手后的落点。 */
data class DropResult(
    val drag: DragState,
    val page: Int,
    val index: Int,
)

/**
 * Compose 版桌面状态与数据控制器。
 *
 * 负责：
 * 1. 复用 [LauncherModel] 加载应用与数据库位置；
 * 2. 维护每页固定槽位的状态；
 * 3. 处理拖拽开始/悬停挤位/松手落位；
 * 4. 拖拽结束后回写数据库。
 */
class LauncherController(context: Context) {

    companion object {
        const val COUNT_X: Int = 6
        const val COUNT_Y: Int = 2
        const val HOTSEAT_COUNT: Int = 4

        /** Dock 使用 -1 作为伪页码。 */
        const val HOTSEAT_PAGE: Int = -1
    }

    private val appContext: Context = context.applicationContext
    private val model = LauncherModel(appContext, COUNT_X, COUNT_Y, HOTSEAT_COUNT)
    private val iconSizePx: Int =
        (48 * appContext.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    /** 每页固定 COUNT_X * COUNT_Y 个槽位，null 表示空格。 */
    var pages by mutableStateOf<List<List<LauncherEntry?>>>(emptyList())
        private set

    var hotseat by mutableStateOf<List<LauncherEntry?>>(List(HOTSEAT_COUNT) { null })
        private set

    var drag by mutableStateOf<DragState?>(null)
        private set

    var loaded by mutableStateOf(false)
        private set

    private var closed: Boolean = false

    fun load() {
        model.load { items ->
            if (!closed) applyLoaded(items)
        }
    }

    fun close() {
        closed = true
        model.close()
    }

    /* ----- 拖拽流程 ----- */

    /**
     * 从某个槽位开始拖拽。
     *
     * @param page 页码，[HOTSEAT_PAGE] 表示 Dock。
     * @param index 页内槽位下标。
     * @param finger 手指在根容器中的位置。
     * @param cellRect 被拖图标所在格子的根容器坐标。
     * @param ghostSize Ghost 的尺寸，通常等于格子尺寸。
     */
    fun startDrag(
        page: Int,
        index: Int,
        finger: Offset,
        cellRect: Rect,
        ghostSize: Size,
    ): Boolean {
        if (drag != null) return false
        val entry = entryAt(page, index) ?: return false

        // 先把图标从槽位移除，源格子变为空位；这样挤位算法可以从空位把其它图标推过来。
        if (page == HOTSEAT_PAGE) {
            hotseat = hotseat.toMutableList().also { it[index] = null }
        } else {
            pages = pages.replaceAt(page, pages[page].toMutableList().also { it[index] = null })
        }
        ensureTrailingEmptyPage()

        val state = DragState(
            entry = entry,
            sourcePage = page,
            sourceIndex = index,
            touchOffset = finger - cellRect.topLeft,
            ghostSize = ghostSize,
        ).apply {
            position = cellRect.topLeft
            this.finger = finger
            targetPage = page
            hoverIndex = index
        }

        if (page == HOTSEAT_PAGE) {
            state.baselineHotseat = hotseat
        } else {
            state.baseline = pages[page]
        }

        drag = state
        return true
    }

    /** 更新手指/ Ghost 位置。 */
    fun onFinger(finger: Offset) {
        val state = drag ?: return
        state.finger = finger
        state.position = finger - state.touchOffset
    }

    /**
     * 更新悬停目标。
     *
     * 切换目标页时先回退上一页的预览，再记录新页面的快照。这样在目标格之间来回移动时，
     * 挤位始终基于"进入该页时"的布局计算，不会叠加。
     */
    fun updateTarget(page: Int, index: Int) {
        val state = drag ?: return
        if (state.dropPending) return
        if (page != HOTSEAT_PAGE && page !in pages.indices) return

        if (page != state.targetPage) {
            revertPreview(state)
            state.targetPage = page
            state.hoverIndex = -1
            state.appliedIndex = -1
            state.appliedPage = Int.MIN_VALUE
            if (page == HOTSEAT_PAGE) {
                state.baselineHotseat = hotseat
            } else {
                state.baseline = pages[page]
            }
        }

        if (index != state.hoverIndex) {
            state.hoverIndex = index
        }
    }

    /** 没有有效目标时回退当前预览，但保留目标页快照，方便手指重新进入。 */
    fun clearTarget() {
        val state = drag ?: return
        if (state.dropPending) return
        if (state.hoverIndex != -1) {
            revertPreview(state)
            state.hoverIndex = -1
            state.appliedIndex = -1
            state.appliedPage = Int.MIN_VALUE
        }
    }

    /** 根据基准快照计算并应用挤位预览。 */
    fun applyPreview(index: Int) {
        val state = drag ?: return
        if (state.dropPending) return
        if (index < 0) return
        if (state.appliedPage == state.targetPage && state.appliedIndex == index) return

        if (state.targetPage == HOTSEAT_PAGE) {
            val baseline = state.baselineHotseat ?: return
            val next = reorder(baseline, index) ?: return
            hotseat = next
        } else {
            if (state.targetPage !in pages.indices) return
            val baseline = state.baseline ?: return
            val next = reorder(baseline, index) ?: return
            pages = pages.replaceAt(state.targetPage, next)
        }

        state.appliedPage = state.targetPage
        state.appliedIndex = index
    }

    fun setEdge(edge: Int) {
        drag?.let {
            if (!it.dropPending && it.edge != edge) it.edge = edge
        }
    }

    /**
     * 计算最终落点。
     *
     * 如果目标格已被占满、无法腾出空位，则回退预览并落回原位置。
     */
    fun prepareDrop(): DropResult? {
        val state = drag ?: return null
        if (state.dropPending) return null
        val index = state.hoverIndex

        val result = if (index >= 0) {
            applyPreview(index)
            if (entryAt(state.targetPage, index) == null) {
                DropResult(state, state.targetPage, index)
            } else {
                revertPreview(state)
                DropResult(state, state.sourcePage, state.sourceIndex)
            }
        } else {
            // 目标无效或容器已满：回退预览，落回拖拽起点。
            revertPreview(state)
            DropResult(state, state.sourcePage, state.sourceIndex)
        }

        // 从此刻起，延迟执行的挤位/翻页逻辑不得再修改布局。
        state.dropPending = true
        return result
    }

    /** 完成落位，清理空页并保存布局。 */
    fun commitDrop(result: DropResult) {
        val state = result.drag
        if (drag !== state) return

        place(state.entry, result.page, result.index)
        drag = null
        stripEmptyPages()
        save()
    }

    /** 拖拽被取消（例如 Activity 进入后台）：回到起点并保存。 */
    fun cancelDrag() {
        val state = drag ?: return
        revertPreview(state)
        place(state.entry, state.sourcePage, state.sourceIndex)
        drag = null
        stripEmptyPages()
        save()
    }

    /* ----- 内部实现 ----- */

    private fun applyLoaded(items: List<ItemInfo>) {
        val desktop = items.filter { it.container == ItemInfo.CONTAINER_DESKTOP }
        val pageCount = ((desktop.maxOfOrNull { it.screen } ?: 0) + 1).coerceAtLeast(1)
        val pageList: MutableList<MutableList<LauncherEntry?>> =
            MutableList(pageCount) { emptyPage().toMutableList() }
        val hotseatList = MutableList<LauncherEntry?>(HOTSEAT_COUNT) { null }

        items.forEach { info ->
            val entry = LauncherEntry(
                info = info,
                icon = info.icon?.toBitmap(iconSizePx, iconSizePx)?.asImageBitmap(),
            )
            if (info.container == ItemInfo.CONTAINER_HOTSEAT) {
                if (info.cellX in 0 until HOTSEAT_COUNT) {
                    hotseatList[info.cellX] = entry
                }
            } else {
                val page = info.screen
                val index = info.cellY * COUNT_X + info.cellX
                if (page in pageList.indices && index in 0 until COUNT_X * COUNT_Y) {
                    pageList[page][index] = entry
                }
            }
        }

        pages = pageList
        hotseat = hotseatList
        // 与 View 版 bindItems -> saveLayout 一致：加载后立即合并空页，避免出现空白页。
        stripEmptyPages()
        loaded = true
    }

    private fun entryAt(page: Int, index: Int): LauncherEntry? = when {
        page == HOTSEAT_PAGE -> hotseat.getOrNull(index)
        else -> pages.getOrNull(page)?.getOrNull(index)
    }

    private fun place(entry: LauncherEntry, page: Int, index: Int) {
        if (page == HOTSEAT_PAGE) {
            if (index in hotseat.indices) {
                hotseat = hotseat.toMutableList().also { it[index] = entry }
            }
        } else if (page in pages.indices && index in pages[page].indices) {
            pages = pages.replaceAt(
                page,
                pages[page].toMutableList().also { it[index] = entry },
            )
        }
    }

    private fun ensureTrailingEmptyPage() {
        if (pages.isEmpty()) {
            pages = listOf(emptyPage())
        } else if (pages.last().any { it != null }) {
            pages = pages.toMutableList().also { it.add(emptyPage()) }
        }
    }

    private fun stripEmptyPages() {
        if (pages.size <= 1) return
        val next = pages.toMutableList()
        for (i in next.lastIndex downTo 0) {
            if (next.size > 1 && next[i].all { it == null }) {
                next.removeAt(i)
            }
        }
        pages = next
    }

    private fun revertPreview(state: DragState) {
        if (state.targetPage == HOTSEAT_PAGE) {
            state.baselineHotseat?.let { hotseat = it }
        } else if (state.targetPage in pages.indices) {
            state.baseline?.let { pages = pages.replaceAt(state.targetPage, it) }
        }
    }

    /**
     * 与 View 版 `CellLayout.reorderFor` 完全一致的线性挤位算法。
     *
     * 以基准快照为输入，在 [target] 处腾出空位；目标格为空时直接返回基准布局。
     * 没有空位时返回 null，表示该容器已满。
     */
    private fun reorder(
        baseline: List<LauncherEntry?>,
        target: Int,
    ): List<LauncherEntry?>? {
        if (target !in baseline.indices) return null
        val grid = baseline.toMutableList()
        if (grid[target] == null) return grid

        val total = grid.size
        var empty = -1
        for (distance in 1 until total) {
            val right = target + distance
            val left = target - distance
            if (right < total && grid[right] == null) {
                empty = right
                break
            }
            if (left >= 0 && grid[left] == null) {
                empty = left
                break
            }
        }
        if (empty == -1) return null

        if (empty > target) {
            for (i in empty downTo target + 1) grid[i] = grid[i - 1]
        } else {
            for (i in empty until target) grid[i] = grid[i + 1]
        }
        grid[target] = null
        return grid
    }

    private fun save() {
        if (closed) return
        val items = ArrayList<ItemInfo>()

        pages.forEachIndexed { page, slots ->
            slots.forEachIndexed { index, entry ->
                entry ?: return@forEachIndexed
                val info = entry.info
                info.container = ItemInfo.CONTAINER_DESKTOP
                info.screen = page
                info.cellX = index % COUNT_X
                info.cellY = index / COUNT_X
                items += info
            }
        }

        hotseat.forEachIndexed { index, entry ->
            entry ?: return@forEachIndexed
            val info = entry.info
            info.container = ItemInfo.CONTAINER_HOTSEAT
            info.screen = 0
            info.cellX = index
            info.cellY = 0
            items += info
        }

        model.savePositions(items)
    }

    private fun emptyPage(): List<LauncherEntry?> =
        List(COUNT_X * COUNT_Y) { null }
}

private fun <T> List<T>.replaceAt(index: Int, value: T): List<T> =
    toMutableList().also { it[index] = value }
