package net.bi4vmr.tool.base.launcher.compose

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.core.view.WindowCompat

/**
 * 测试界面：Compose 版桌面图标拖拽排序。
 *
 * 与 View 版 [net.bi4vmr.tool.base.TestUIWorkspaceKT] 使用同一套数据库和加载逻辑，
 * 两边的桌面布局可以互相读取。
 */
class TestUIWorkspaceCompose : AppCompatActivity() {

    private val controller: LauncherController by lazy { LauncherController(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        controller.load()

        setContent {
            MaterialTheme {
                LauncherScreen(controller = controller)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // 界面进入后台时结束拖拽，避免拖拽状态残留。
        controller.cancelDrag()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.close()
    }
}
