package net.bi4vmr.study

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Compose页面内拖拽测试（非系统拖放）：长按图片拖动至目标区域，目标区域显示遮罩，松手后触发动作。
 */
class DragDropTestActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    DragDropScreen()
                }
            }
        }
    }
}

/**
 * 拖拽状态，所有坐标均基于Compose根布局。
 */
private class DragState {
    // 是否正在拖拽
    var isDragging by mutableStateOf(false)

    // 拖拽浮层左上角位置
    var dragOffset by mutableStateOf(Offset.Zero)

    // 手指当前位置
    var pointerPosition by mutableStateOf(Offset.Zero)

    // 各目标区域的边界
    val targetBounds = mutableStateMapOf<String, Rect>()

    // 手指当前所在的目标区域
    val hoveredTarget: String?
        get() = if (!isDragging) null
        else targetBounds.entries.firstOrNull { it.value.contains(pointerPosition) }?.key
}

private const val TARGET_A = "目标区域 A"
private const val TARGET_B = "目标区域 B"

@Composable
private fun DragDropScreen() {
    val context = LocalContext.current
    val dragState = remember { DragState() }

    val onDrop: (String) -> Unit = { target ->
        Toast.makeText(context, "图片已放置到：$target", Toast.LENGTH_SHORT).show()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(32.dp)
        ) {
            Text(text = "长按图片并拖动到下方区域", fontSize = 18.sp)

            DragSource(dragState = dragState, onDrop = onDrop)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                DropTargetArea(TARGET_A, dragState, Modifier.weight(1f))
                DropTargetArea(TARGET_B, dragState, Modifier.weight(1f))
            }
        }

        // 拖拽浮层：放在根布局最上层，跟随手指移动
        if (dragState.isDragging) {
            Image(
                painter = painterResource(R.drawable.ic_funny_256),
                contentDescription = null,
                modifier = Modifier
                    .offset {
                        IntOffset(
                            dragState.dragOffset.x.roundToInt(),
                            dragState.dragOffset.y.roundToInt()
                        )
                    }
                    .size(120.dp)
                    .graphicsLayer {
                        scaleX = 1.1F
                        scaleY = 1.1F
                        alpha = 0.8F
                    }
            )
        }
    }
}

/**
 * 被拖拽区域：长按后开始拖拽，拖拽期间原位置半透明显示。
 */
@Composable
private fun DragSource(dragState: DragState, onDrop: (String) -> Unit) {
    // 本组件在根布局中的位置
    var originInRoot by remember { mutableStateOf(Offset.Zero) }

    Image(
        painter = painterResource(R.drawable.ic_funny_256),
        contentDescription = "拖拽图片",
        modifier = Modifier
            .size(120.dp)
            .alpha(if (dragState.isDragging) 0.3F else 1F)
            .onGloballyPositioned { originInRoot = it.positionInRoot() }
            .pointerInput(Unit) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { touch ->
                        dragState.isDragging = true
                        dragState.dragOffset = originInRoot
                        dragState.pointerPosition = originInRoot + touch
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        dragState.dragOffset += dragAmount
                        dragState.pointerPosition += dragAmount
                    },
                    onDragEnd = {
                        dragState.hoveredTarget?.let(onDrop)
                        dragState.isDragging = false
                    },
                    onDragCancel = {
                        dragState.isDragging = false
                    }
                )
            }
    )
}

/**
 * 目标区域：上报自身边界，手指悬停在区域内时显示遮罩。
 */
@Composable
private fun DropTargetArea(
    title: String,
    dragState: DragState,
    modifier: Modifier = Modifier
) {
    val isHovering = dragState.hoveredTarget == title
    val shape = RoundedCornerShape(12.dp)

    Box(
        modifier = modifier
            .size(160.dp)
            .border(2.dp, Color.Gray, shape)
            .onGloballyPositioned { dragState.targetBounds[title] = it.boundsInRoot() },
        contentAlignment = Alignment.Center
    ) {
        Text(text = title)

        // 遮罩层
        if (isHovering) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(Color(0x802196F3), shape),
                contentAlignment = Alignment.Center
            ) {
                Text(text = "松手放置", color = Color.White, fontSize = 18.sp)
            }
        }
    }
}
