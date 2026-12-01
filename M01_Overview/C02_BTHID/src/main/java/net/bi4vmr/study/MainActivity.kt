package net.bi4vmr.study

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import net.bi4vmr.study.hid.Arrow
import net.bi4vmr.study.hid.HidDeviceManager
import net.bi4vmr.study.hid.HidForegroundService
import net.bi4vmr.study.hid.HidPhase
import net.bi4vmr.study.hid.MouseButton

/**
 * 实验入口：将手机注册为蓝牙键盘 + 鼠标，通过方向键和触摸板遥控目标设备。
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
                HidScreen()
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
private fun HidScreen() {
    val context = LocalContext.current
    val state by HidDeviceManager.state.collectAsState()

    // 需要动态申请的权限：Android 12+ 的蓝牙权限、Android 13+ 的通知权限
    val requiredPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun startHidService() {
        ContextCompat.startForegroundService(
            context,
            Intent(context, HidForegroundService::class.java)
        )
    }

    var btPermissionGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        btPermissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            grants[Manifest.permission.BLUETOOTH_CONNECT] == true ||
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT)

        if (btPermissionGranted) {
            startHidService()
        }
    }

    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // 用户操作蓝牙开关后，重新尝试注册
        HidDeviceManager.retry()
    }

    LaunchedEffect(Unit) {
        if (btPermissionGranted) {
            startHidService()
        } else {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    val statusText = when (state.phase) {
        HidPhase.UNSUPPORTED -> "本机不支持蓝牙 HID Device"
        HidPhase.IDLE -> "尚未注册"
        HidPhase.REGISTERING -> "正在注册 HID 服务…"
        HidPhase.REGISTERED -> "已注册，等待主机连接"
        HidPhase.CONNECTED -> "已连接：${state.deviceName ?: "未知主机"}"
        HidPhase.ERROR -> "发生错误"
    }

    val statusColor = when (state.phase) {
        HidPhase.CONNECTED -> MaterialTheme.colorScheme.primary
        HidPhase.ERROR, HidPhase.UNSUPPORTED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    // 蓝牙名称变化不频繁，状态变化时刷新一次即可
    val bluetoothName = remember(state.phase, state.bluetoothEnabled) {
        HidDeviceManager.bluetoothName()
    }

    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "蓝牙 HID 键鼠",
                style = MaterialTheme.typography.headlineSmall
            )

            Spacer(Modifier.height(12.dp))
            Text(
                text = statusText,
                color = statusColor,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center
            )

            if (state.detail.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(Modifier.height(28.dp))
            DPad(enabled = state.phase == HidPhase.CONNECTED) {
                HidDeviceManager.sendArrow(it)
            }

            Spacer(Modifier.height(28.dp))
            MousePad(enabled = state.phase == HidPhase.CONNECTED)

            Spacer(Modifier.height(28.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { HidDeviceManager.requestDiscoverable(context) }) {
                    Text("允许被发现")
                }
                OutlinedButton(onClick = { HidDeviceManager.retry() }) {
                    Text("重新注册")
                }
            }

            if (!btPermissionGranted) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permissionLauncher.launch(requiredPermissions) }) {
                    Text("授予蓝牙权限")
                }
            }

            if (btPermissionGranted && !state.bluetoothEnabled) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = {
                    runCatching {
                        enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    }
                }) {
                    Text("开启蓝牙")
                }
            }

            Spacer(Modifier.height(28.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "使用步骤",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "1. 保持本页在前台，等待状态变为“已注册”。\n" +
                            "2. 点“允许被发现”，让手机蓝牙可见 120 秒。\n" +
                            "3. 在电视 / 电脑 / 另一台手机的蓝牙设置中搜索并配对「${bluetoothName ?: "本机"}」。\n" +
                            "4. 连接成功后，用方向键遥控，或在触摸板上拖动移动鼠标。\n" +
                            "5. 轻点触摸板等于左键单击；触摸板下方的按钮可单击左键/右键。\n" +
                            "注意：本版本新增了鼠标功能，若目标设备之前已与手机配对，请先删除配对记录后重新配对。",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun DPad(enabled: Boolean, onArrow: (Arrow) -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ArrowButton(label = "↑", enabled = enabled) { onArrow(Arrow.UP) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ArrowButton(label = "←", enabled = enabled) { onArrow(Arrow.LEFT) }
            Spacer(Modifier.size(72.dp))
            ArrowButton(label = "→", enabled = enabled) { onArrow(Arrow.RIGHT) }
        }
        ArrowButton(label = "↓", enabled = enabled) { onArrow(Arrow.DOWN) }
    }
}

@Composable
private fun ArrowButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(72.dp),
        contentPadding = PaddingValues(0.dp)
    ) {
        Text(text = label, fontSize = 30.sp)
    }
}

@Composable
private fun MousePad(enabled: Boolean) {
    var sensitivity by remember { mutableFloatStateOf(1.0f) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "触摸板",
            style = MaterialTheme.typography.titleMedium
        )

        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(16.dp)
                )
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var lastPosition = down.position

                        // 手指按下即按住左键，抬起即松开；原地轻点自然形成一次单击
                        HidDeviceManager.pressMouseButton(MouseButton.LEFT, true)
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break

                                val delta = change.position - lastPosition
                                lastPosition = change.position
                                HidDeviceManager.moveMouse(delta.x, delta.y)
                                change.consume()
                            }
                        } finally {
                            HidDeviceManager.pressMouseButton(MouseButton.LEFT, false)
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (enabled) {
                    "按住拖动移动鼠标\n轻点相当于左键单击"
                } else {
                    "连接主机后可使用触摸板"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = { HidDeviceManager.clickMouseButton(MouseButton.LEFT) },
                enabled = enabled
            ) {
                Text("左键")
            }
            OutlinedButton(
                onClick = { HidDeviceManager.clickMouseButton(MouseButton.RIGHT) },
                enabled = enabled
            ) {
                Text("右键")
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "灵敏度",
                style = MaterialTheme.typography.bodyMedium
            )
            Slider(
                value = sensitivity,
                onValueChange = {
                    sensitivity = it
                    HidDeviceManager.setMouseSensitivity(it)
                },
                valueRange = 0.3f..2.5f,
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .weight(1f)
            )
            Text(
                text = String.format(java.util.Locale.US, "%.1fx", sensitivity),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
