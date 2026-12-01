package net.bi4vmr.study.hidhost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.bi4vmr.study.MainActivity
import net.bi4vmr.study.R

/**
 * 保持车机 HID Host 自动连接的前台服务。
 *
 * 服务常驻后，[HidHostManager] 会监听蓝牙状态、配对状态和 HID 连接状态，
 * 在设备断开时主动重连，避免车机休眠或蓝牙重启后键鼠失效。
 *
 * @since 1.0.0
 * @author bi4vmr@outlook.com
 */
class HidHostService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification(HidHostManager.state.value))

        HidHostManager.start(this)

        // 通知内容跟随连接状态变化
        stateJob = scope.launch {
            HidHostManager.state.collectLatest { state ->
                updateNotification(state)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // 服务被重新拉起时恢复自动连接
        HidHostManager.start(this)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stateJob?.cancel()
        scope.cancel()
        HidHostManager.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(state: HostState) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(state))
        }
    }

    private fun buildNotification(state: HostState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, HidHostService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hidhost)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(notificationText(state))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, getString(R.string.notification_stop), stopIntent)
            .build()
    }

    private fun notificationText(state: HostState): String {
        val name = state.targetName ?: state.targetAddress ?: "HID 设备"
        return when {
            state.connectionState == BluetoothProfile.STATE_CONNECTED -> "已连接：$name"
            state.connectionState == BluetoothProfile.STATE_CONNECTING -> "正在连接：$name"
            !state.proxyReady -> "正在初始化 HID Host…"
            state.targetAddress == null -> getString(R.string.notification_text)
            else -> "等待自动连接：$name"
        }
    }

    companion object {
        private const val CHANNEL_ID = "hid_host_foreground"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_STOP = "net.bi4vmr.study.action.STOP_HID_HOST"

        /** 启动服务的便捷方法。 */
        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, HidHostService::class.java)
            )
        }

        /** 停止服务。 */
        fun stop(context: Context) {
            context.stopService(Intent(context, HidHostService::class.java))
        }
    }
}
