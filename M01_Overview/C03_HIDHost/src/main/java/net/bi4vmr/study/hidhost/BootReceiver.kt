package net.bi4vmr.study.hidhost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机自启接收器。
 *
 * 车机启动后蓝牙可能还没就绪，服务内部会等待蓝牙开启并自动重连。
 * 是否允许自启可以在应用界面中关闭。
 *
 * @since 1.0.0
 * @author bi4vmr@outlook.com
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!HidHostManager.isAutoStart(context)) return

        runCatching { HidHostService.start(context) }
    }
}
