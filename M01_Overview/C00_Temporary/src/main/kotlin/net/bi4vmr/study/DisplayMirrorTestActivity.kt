package net.bi4vmr.study

import android.app.Activity
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.ViewGroup

/**
 * DisplayMirrorView 测试页面。
 *
 * 可通过 Intent 参数 [EXTRA_DISPLAY_ID] 指定目标显示器，未指定时选择第一个非默认显示器。
 */
class DisplayMirrorTestActivity : Activity() {

    companion object {
        private val TAG = DisplayMirrorTestActivity::class.java.simpleName
        const val EXTRA_DISPLAY_ID = "display_id"
    }

    private lateinit var mirrorView: DisplayMirrorView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mirrorView = DisplayMirrorView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setAllowInput(true)
        }
        setContentView(mirrorView)
    }

    override fun onStart() {
        super.onStart()
        val displayID = resolveDisplayID()
        Log.i(TAG, "start mirror, displayId = $displayID")
        if (displayID >= 0) mirrorView.start(displayID)
    }

    override fun onStop() {
        mirrorView.stop()
        super.onStop()
    }

    private fun resolveDisplayID(): Int {
        val extra = intent.getIntExtra(EXTRA_DISPLAY_ID, -1)
        if (extra >= 0) return extra
        val displayManager = getSystemService(DisplayManager::class.java)
        return displayManager.displays
            .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.displayId != display?.displayId }
            ?.displayId ?: -1
    }
}
