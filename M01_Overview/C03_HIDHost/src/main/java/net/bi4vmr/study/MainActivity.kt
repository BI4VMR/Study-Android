package net.bi4vmr.study

import android.Manifest
import android.bluetooth.BluetoothProfile
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import net.bi4vmr.study.hidhost.HidHostManager
import net.bi4vmr.study.hidhost.HidHostService
import net.bi4vmr.study.hidhost.HidSupport
import net.bi4vmr.study.hidhost.HostState
import net.bi4vmr.study.hidhost.PeerInfo

/**
 * 车机端入口：启动常驻服务，自动连接已配对的蓝牙 HID 键鼠设备。
 *
 * @since 1.0.0
 * @author bi4vmr@outlook.com
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 根据主题设置状态栏、导航栏图标颜色
        val darkMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !darkMode
            isAppearanceLightNavigationBars = !darkMode
        }

        setContent {
            AppTheme {
                HidHostScreen()
            }
        }
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
        content = content
    )
}

@Composable
private fun HidHostScreen() {
    val context = LocalContext.current
    val state by HidHostManager.state.collectAsState()

    val requiredPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    var permissionGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        )
    }
    var autoStart by remember { mutableStateOf(HidHostManager.isAutoStart(context)) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        permissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            grants[Manifest.permission.BLUETOOTH_CONNECT] == true ||
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT)

        if (permissionGranted) {
            HidHostManager.init(context)
        }
    }

    LaunchedEffect(Unit) {
        HidHostManager.init(context)
        if (!permissionGranted) {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            Text(
                text = "车机 HID 自动连接",
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "监听配对与连接状态，自动重连蓝牙键盘/鼠标",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(16.dp))
            StatusCard(state)

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {
                        if (permissionGranted) {
                            HidHostService.start(context)
                        } else {
                            permissionLauncher.launch(requiredPermissions)
                        }
                    }
                ) {
                    Text(if (state.running) "服务运行中" else "启动服务")
                }
                OutlinedButton(
                    onClick = { HidHostService.stop(context) },
                    enabled = state.running
                ) {
                    Text("停止服务")
                }
                OutlinedButton(onClick = { HidHostManager.refresh() }) {
                    Text("刷新")
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "开机自启",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.weight(1f))
                Switch(
                    checked = autoStart,
                    onCheckedChange = {
                        autoStart = it
                        HidHostManager.setAutoStart(context, it)
                    }
                )
            }

            if (!state.privileged) {
                Spacer(Modifier.height(12.dp))
                PrivilegeWarning()
            }

            Spacer(Modifier.height(16.dp))
            TargetCard(state)

            Spacer(Modifier.height(16.dp))
            PeerCard(state)

            state.error?.let { error ->
                Spacer(Modifier.height(12.dp))
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Spacer(Modifier.height(16.dp))
            UsageCard()

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun StatusCard(state: HostState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "运行状态",
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(Modifier.height(10.dp))

            StatusRow("服务", if (state.running) "运行中" else "已停止")
            StatusRow("蓝牙", if (state.bluetoothOn) "已开启" else "未开启")
            StatusRow("HID 代理", if (state.proxyReady) "已就绪" else "未就绪")
            StatusRow("目标设备", state.targetAddress ?: "未选择")
            StatusRow("HID 声明", hidSupportText(state.targetHidSupport))
            StatusRow(
                "连接状态",
                connectionText(state.connectionState),
                if (state.connectionState == BluetoothProfile.STATE_CONNECTED) {
                    MaterialTheme.colorScheme.primary
                } else {
                    Color.Unspecified
                }
            )

            if (state.message.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = state.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String, valueColor: Color = Color.Unspecified) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = valueColor
        )
    }
}

@Composable
private fun PrivilegeWarning() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "缺少 BLUETOOTH_PRIVILEGED",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "connect() 需要签名/特权权限，普通安装会失败。\n" +
                    "请将 APK 放入 /system/priv-app，并在 /system/etc/permissions " +
                    "中添加 privapp-permissions 白名单（见模块 README）。",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun TargetCard(state: HostState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "目标设备",
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(Modifier.height(8.dp))

            if (state.targetAddress == null) {
                Text(
                    text = "尚未选择目标设备，请在下方已配对列表中选择。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    text = state.targetName ?: "未知设备",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = state.targetAddress,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "HID 声明：${hidSupportText(state.targetHidSupport)}",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "系统开关（输入设备）：${policyText(state.connectionPolicy)}",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { HidHostManager.detectHidSupport() },
                    enabled = state.targetAddress != null
                ) {
                    Text("检测 HID")
                }
                if (state.connectionPolicy == 0) {
                    FilledTonalButton(
                        onClick = { HidHostManager.enableConnection() },
                        enabled = state.targetAddress != null
                    ) {
                        Text("启用输入设备")
                    }
                } else {
                    FilledTonalButton(
                        onClick = { HidHostManager.connectNow() },
                        enabled = state.targetAddress != null
                    ) {
                        Text("立即连接")
                    }
                }
                if (state.targetAddress != null) {
                    OutlinedButton(onClick = { HidHostManager.clearTarget() }) {
                        Text("清除")
                    }
                }
            }
        }
    }
}

@Composable
private fun PeerCard(state: HostState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "已配对设备",
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(Modifier.height(8.dp))

            if (state.peers.isEmpty()) {
                Text(
                    text = if (state.bluetoothOn) {
                        "没有已配对设备，请先在系统蓝牙设置中配对。"
                    } else {
                        "蓝牙未开启，或未授予 BLUETOOTH_CONNECT 权限。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                state.peers.forEach { peer ->
                    PeerRow(peer, peer.address == state.targetAddress)
                }
            }
        }
    }
}

@Composable
private fun PeerRow(peer: PeerInfo, selected: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = peer.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
            )
            Text(
                text = peer.address,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "${hidSupportText(peer.hidSupport)} · ${connectionText(peer.connectionState)}",
                style = MaterialTheme.typography.bodySmall,
                color = if (peer.hidSupport == HidSupport.SUPPORTED) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }

        if (selected) {
            Text(
                text = "当前目标",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        } else {
            FilledTonalButton(onClick = { HidHostManager.selectTarget(peer.address) }) {
                Text("设为目标")
            }
        }
    }
}

@Composable
private fun UsageCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "使用说明",
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "1. 在系统蓝牙设置中与手机（HID 键鼠）完成配对。\n" +
                    "2. 回到本页，点击“刷新”，在已配对列表中选择目标设备。\n" +
                    "3. 点击“启动服务”，服务会常驻并在断开后自动重连。\n" +
                    "4. 首次可点“检测 HID”通过 SDP 查询对端是否声明了 HID 服务；" +
                    "未检测到也可以直接连接尝试。\n" +
                    "5. 目标设备是 HID Device（从设备），只能由车机侧发起连接，所以必须依赖本服务。",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

private fun connectionText(value: Int): String = when (value) {
    BluetoothProfile.STATE_DISCONNECTED -> "未连接"
    BluetoothProfile.STATE_CONNECTING -> "连接中"
    BluetoothProfile.STATE_CONNECTED -> "已连接"
    BluetoothProfile.STATE_DISCONNECTING -> "断开中"
    else -> "未知($value)"
}

private fun hidSupportText(value: HidSupport): String = when (value) {
    HidSupport.UNKNOWN -> "未检测"
    HidSupport.SUPPORTED -> "支持 HID"
    HidSupport.NOT_FOUND -> "未发现 HID 服务"
}

private fun policyText(value: Int): String = when (value) {
    0 -> "已关闭（不会自动连接）"
    100 -> "已开启"
    else -> "未知"
}
