package net.bi4vmr.study.hid

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 蓝牙 HID Device（从设备）管理器。
 *
 * 手机注册为蓝牙键盘 + 鼠标后，主机（Android TV、PC、另一台手机、车机）会将其识别为
 * 普通键鼠设备：方向键用于遥控，触摸板拖动用于移动鼠标指针。
 *
 * 说明：
 * 1. 蓝牙 HID Device 从 Android 9.0（API 28）开始提供，普通应用无需 Root。
 * 2. 同一时刻系统只允许一个应用注册为 HID Device。
 * 3. 注册时应用需要处于前台（前台服务也满足条件）。
 *
 * @since 1.0.0
 * @author bi4vmr@outlook.com
 */
@SuppressLint("MissingPermission")
object HidDeviceManager {

    /** 按键按下后保持的时长，避免主机来不及处理。 */
    private const val KEY_PRESS_DURATION_MS: Long = 40L

    /** 注册超时时间，超时后提示系统可能不支持 HID Device。 */
    private const val REGISTER_TIMEOUT_MS: Long = 5_000L

    /** 允许被发现的时间（秒）。 */
    private const val DISCOVERABLE_DURATION_SECONDS: Int = 120

    /** 键盘输入报告的字节数。 */
    private const val KEYBOARD_REPORT_SIZE: Int = 8

    /** 键盘报告 ID。 */
    private const val REPORT_ID_KEYBOARD: Int = 1

    /** 鼠标报告 ID。 */
    private const val REPORT_ID_MOUSE: Int = 2

    /** 鼠标输入报告字节数：按键、X、Y、滚轮。 */
    private const val MOUSE_REPORT_SIZE: Int = 4

    /** 单次鼠标报告允许的最大位移。 */
    private const val MAX_MOUSE_STEP: Int = 127

    /** 鼠标位移合并发送间隔，约 60Hz。 */
    private const val MOUSE_SEND_INTERVAL_MS: Long = 16L

    /** 鼠标按键按下后保持的时长。 */
    private const val MOUSE_CLICK_DURATION_MS: Long = 40L

    private val _state = MutableStateFlow(HidState())
    val state: StateFlow<HidState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sendMutex = Mutex()

    private var appContext: Context? = null
    private var adapter: BluetoothAdapter? = null
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var proxyRequested: Boolean = false
    private var appRegistered: Boolean = false
    private var registerInFlight: Boolean = false

    /** 鼠标位移累积器，避免每个触摸事件都触发一次 Binder 调用。 */
    private val mouseLock = Any()
    private var pendingMouseX: Float = 0f
    private var pendingMouseY: Float = 0f
    private var mouseSenderRunning: Boolean = false

    /** 当前按下的鼠标按键位掩码。 */
    private var mouseButtons: Int = 0

    /** 上一次已发送的鼠标按键位掩码，用于检测按键状态变化。 */
    private var lastSentMouseButtons: Int = 0

    /** 触摸板灵敏度，主机移动距离 = 手指位移 × 灵敏度。 */
    @Volatile
    private var mouseSensitivity: Float = 1.0f

    /**
     * 初始化管理器，通常在服务创建时调用。
     */
    fun init(context: Context) {
        if (appContext != null) {
            retry()
            return
        }

        appContext = context.applicationContext
        val btAdapter = context.getSystemService(BluetoothManager::class.java).adapter
        if (btAdapter == null) {
            _state.value = HidState(
                phase = HidPhase.UNSUPPORTED,
                detail = "本机没有可用的蓝牙适配器"
            )
            return
        }

        adapter = btAdapter
        retry()
    }

    /**
     * 重新检查状态并尝试注册。
     */
    fun retry() {
        val btAdapter = adapter ?: return
        val enabled = runCatching { btAdapter.isEnabled }.getOrDefault(false)
        if (!enabled) {
            _state.value = HidState(
                phase = HidPhase.ERROR,
                bluetoothEnabled = false,
                detail = "蓝牙未开启，请先开启蓝牙"
            )
            return
        }

        if (appRegistered || registerInFlight) {
            _state.update { it.copy(bluetoothEnabled = true) }
            return
        }

        _state.update {
            it.copy(
                phase = HidPhase.REGISTERING,
                bluetoothEnabled = true,
                detail = "正在连接系统蓝牙服务…"
            )
        }

        if (hidDevice == null) {
            bindProfile(btAdapter)
            watchRegisterTimeout()
        } else {
            register()
        }
    }

    /**
     * 发送一次方向键（按下 + 抬起）。
     */
    fun sendArrow(arrow: Arrow) {
        val service = hidDevice
        val device = connectedDevice
        if (service == null || device == null) {
            _state.update { it.copy(detail = "尚未连接主机，请先在目标设备上完成配对") }
            return
        }

        scope.launch {
            sendMutex.withLock {
                // 第 1 字节为修饰键，第 2 字节保留，第 3~8 字节为按键 Usage。
                val down = ByteArray(KEYBOARD_REPORT_SIZE)
                down[2] = arrow.usage.toByte()
                service.sendReport(device, REPORT_ID_KEYBOARD, down)
                delay(KEY_PRESS_DURATION_MS)
                service.sendReport(device, REPORT_ID_KEYBOARD, ByteArray(KEYBOARD_REPORT_SIZE))
            }
        }
    }

    /**
     * 移动鼠标指针。
     *
     * 触摸板产生的位移会先累积，再按约 60Hz 的频率合并发送，避免高频 Binder 调用。
     *
     * @param dx 手指水平位移（像素）。
     * @param dy 手指垂直位移（像素）。
     */
    fun moveMouse(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return

        synchronized(mouseLock) {
            pendingMouseX += dx * mouseSensitivity
            pendingMouseY += dy * mouseSensitivity
            if (!mouseSenderRunning) {
                mouseSenderRunning = true
                scope.launch { runMouseLoop() }
            }
        }
    }

    /**
     * 设置鼠标按键状态。
     *
     * @param button 鼠标按键。
     * @param pressed `true` 表示按下，`false` 表示抬起。
     */
    fun pressMouseButton(button: MouseButton, pressed: Boolean) {
        synchronized(mouseLock) {
            mouseButtons = if (pressed) {
                mouseButtons or button.mask
            } else {
                mouseButtons and button.mask.inv()
            }
            if (!mouseSenderRunning) {
                mouseSenderRunning = true
                scope.launch { runMouseLoop() }
            }
        }
    }

    /**
     * 单击鼠标按键（按下 + 抬起）。
     */
    fun clickMouseButton(button: MouseButton) {
        scope.launch {
            pressMouseButton(button, true)
            delay(MOUSE_CLICK_DURATION_MS)
            pressMouseButton(button, false)
        }
    }

    /**
     * 设置触摸板灵敏度。
     *
     * @param value 建议范围 0.3 ~ 2.0。
     */
    fun setMouseSensitivity(value: Float) {
        mouseSensitivity = value.coerceIn(0.1f, 5.0f)
    }

    private suspend fun runMouseLoop() {
        while (true) {
            val buttons: Int
            val stepX: Int
            val stepY: Int
            synchronized(mouseLock) {
                val intX = pendingMouseX.toInt()
                val intY = pendingMouseY.toInt()
                val buttonsChanged = mouseButtons != lastSentMouseButtons
                // 既没有待发送位移，也没有按键状态变化时结束发送循环
                if (intX == 0 && intY == 0 && !buttonsChanged) {
                    mouseSenderRunning = false
                    return
                }

                stepX = intX.coerceIn(-MAX_MOUSE_STEP, MAX_MOUSE_STEP)
                stepY = intY.coerceIn(-MAX_MOUSE_STEP, MAX_MOUSE_STEP)
                pendingMouseX -= stepX
                pendingMouseY -= stepY
                buttons = mouseButtons
                lastSentMouseButtons = buttons
            }

            sendMouseReport(buttons, stepX, stepY, 0)
            delay(MOUSE_SEND_INTERVAL_MS)
        }
    }

    private suspend fun sendMouseReport(buttons: Int, dx: Int, dy: Int, wheel: Int) {
        val service = hidDevice ?: return
        val device = connectedDevice ?: return
        val report = byteArrayOf(
            buttons.toByte(),
            dx.toByte(),
            dy.toByte(),
            wheel.toByte()
        )
        sendMutex.withLock {
            service.sendReport(device, REPORT_ID_MOUSE, report)
        }
    }

    /** 清空未发送的鼠标位移与按键状态。 */
    private fun resetMouseState() {
        synchronized(mouseLock) {
            pendingMouseX = 0f
            pendingMouseY = 0f
            mouseButtons = 0
            lastSentMouseButtons = 0
        }
    }

    /**
     * 请求系统将本机蓝牙设为“可被发现”，以便主机搜索配对。
     */
    fun requestDiscoverable(context: Context) {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_DURATION_SECONDS)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                _state.update { state -> state.copy(detail = "无法打开蓝牙可发现设置：${it.localizedMessage}") }
            }
    }

    /**
     * 获取本机蓝牙名称（主机搜索时显示的名称）。
     */
    fun bluetoothName(): String? = runCatching { adapter?.name }.getOrNull()

    /**
     * 注销 HID 应用并释放代理，通常在服务销毁时调用。
     */
    fun release() {
        val service = hidDevice
        connectedDevice = null
        appRegistered = false
        registerInFlight = false

        if (service != null) {
            runCatching { service.unregisterApp() }
            runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, service) }
        }

        hidDevice = null
        proxyRequested = false
        _state.value = HidState(
            phase = HidPhase.IDLE,
            bluetoothEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        )
    }

    private fun bindProfile(btAdapter: BluetoothAdapter) {
        if (proxyRequested) return
        val context = appContext ?: return
        proxyRequested = true

        val requested = btAdapter.getProfileProxy(context, serviceListener, BluetoothProfile.HID_DEVICE)
        if (!requested) {
            proxyRequested = false
            _state.update {
                it.copy(
                    phase = HidPhase.ERROR,
                    detail = "无法获取 HID Device 服务，可能已被厂商裁剪"
                )
            }
        }
    }

    private fun register() {
        if (appRegistered || registerInFlight) return
        val service = hidDevice ?: return
        val context = appContext ?: return
        registerInFlight = true

        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Test HID",
            "Bluetooth HID Keyboard & Mouse",
            "bi4vmr",
            BluetoothHidDevice.SUBCLASS1_COMBO,
            COMBO_REPORT_DESCRIPTOR
        )

        val registered = service.registerApp(
            sdp,
            null,
            null,
            ContextCompat.getMainExecutor(context),
            callback
        )
        if (!registered) {
            registerInFlight = false
            _state.update {
                it.copy(
                    phase = HidPhase.ERROR,
                    detail = "注册失败：请确认蓝牙已开启，且没有其他应用占用 HID Device"
                )
            }
        }
    }

    private fun watchRegisterTimeout() {
        scope.launch {
            delay(REGISTER_TIMEOUT_MS)
            if (!appRegistered && _state.value.phase == HidPhase.REGISTERING) {
                _state.update {
                    it.copy(
                        phase = HidPhase.ERROR,
                        detail = "注册超时，系统可能未提供 HID Device 服务"
                    )
                }
            }
        }
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {

        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return

            hidDevice = proxy as BluetoothHidDevice
            register()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return

            hidDevice = null
            connectedDevice = null
            appRegistered = false
            registerInFlight = false
            proxyRequested = false
            _state.value = HidState(
                phase = HidPhase.ERROR,
                bluetoothEnabled = true,
                detail = "系统蓝牙服务已断开"
            )
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {

        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            appRegistered = registered
            registerInFlight = false

            if (registered) {
                // Android 在注册时会回传当前的“已插入”主机，但该值可能来自系统缓存，
                // 这里再用 HID Device 的实际连接状态确认一次，避免把无关设备当成已连接。
                val confirmed = pluggedDevice?.takeIf { device ->
                    runCatching {
                        hidDevice?.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED
                    }.getOrDefault(false)
                }
                connectedDevice = confirmed
                _state.update {
                    it.copy(
                        phase = if (confirmed != null) HidPhase.CONNECTED else HidPhase.REGISTERED,
                        deviceName = confirmed?.safeName(),
                        detail = ""
                    )
                }
            } else {
                connectedDevice = null
                _state.update {
                    it.copy(
                        phase = HidPhase.IDLE,
                        deviceName = null,
                        detail = "HID 应用已注销"
                    )
                }
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    _state.update {
                        it.copy(
                            phase = HidPhase.CONNECTED,
                            deviceName = device.safeName(),
                            detail = ""
                        )
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    connectedDevice = null
                    resetMouseState()
                    _state.update {
                        it.copy(
                            phase = HidPhase.REGISTERED,
                            deviceName = null,
                            detail = "主机已断开，等待重新连接"
                        )
                    }
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val service = hidDevice ?: return
            if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                service.replyReport(device, type, id, ByteArray(bufferSize.coerceAtLeast(1)))
            } else {
                service.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            // 主机下发的键盘 LED 状态等输出报告，暂不处理。
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            connectedDevice = null
            resetMouseState()
            _state.update {
                it.copy(
                    phase = HidPhase.REGISTERED,
                    deviceName = null,
                    detail = "主机已断开，等待重新连接"
                )
            }
        }
    }

    private fun BluetoothDevice.safeName(): String? =
        runCatching { name }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * 键盘 + 鼠标组合报告描述符。
     *
     * 键盘使用报告 ID 1，输入报告共 8 字节：
     * [0] 修饰键；[1] 保留；[2] ~ [7] 按键 Usage（这里只用第 1 个位置）。
     *
     * 鼠标使用报告 ID 2，输入报告共 4 字节：
     * [0] 按键位掩码（bit0 左键、bit1 右键、bit2 中键）；
     * [1] X 相对位移；[2] Y 相对位移；[3] 滚轮。
     */
    private val COMBO_REPORT_DESCRIPTOR: ByteArray = byteArrayOf(
        // ---- 键盘 Collection ----
        0x05, 0x01,                     // Usage Page (Generic Desktop)
        0x09, 0x06,                     // Usage (Keyboard)
        0xA1.toByte(), 0x01,            // Collection (Application)
        0x85.toByte(), REPORT_ID_KEYBOARD.toByte(), //   Report ID (1)
        0x05, 0x07,                     //   Usage Page (Keyboard/Keypad)
        0x19, 0xE0.toByte(),            //   Usage Minimum (0xE0)
        0x29, 0xE7.toByte(),            //   Usage Maximum (0xE7)
        0x15, 0x00,                     //   Logical Minimum (0)
        0x25, 0x01,                     //   Logical Maximum (1)
        0x75, 0x01,                     //   Report Size (1)
        0x95.toByte(), 0x08,           //   Report Count (8)
        0x81.toByte(), 0x02,           //   Input (Data, Var, Abs)
        0x95.toByte(), 0x01,           //   Report Count (1)
        0x75, 0x08,                     //   Report Size (8)
        0x81.toByte(), 0x01,           //   Input (Const)
        0x95.toByte(), 0x06,           //   Report Count (6)
        0x75, 0x08,                     //   Report Size (8)
        0x15, 0x00,                     //   Logical Minimum (0)
        0x25, 0x65,                     //   Logical Maximum (101)
        0x05, 0x07,                     //   Usage Page (Keyboard)
        0x19, 0x00,                     //   Usage Minimum (0)
        0x29, 0x65,                     //   Usage Maximum (101)
        0x81.toByte(), 0x00,           //   Input (Data, Array)
        0xC0.toByte(),                  // End Collection

        // ---- 鼠标 Collection ----
        0x05, 0x01,                     // Usage Page (Generic Desktop)
        0x09, 0x02,                     // Usage (Mouse)
        0xA1.toByte(), 0x01,            // Collection (Application)
        0x85.toByte(), REPORT_ID_MOUSE.toByte(), //   Report ID (2)
        0x09, 0x01,                     //   Usage (Pointer)
        0xA1.toByte(), 0x00,            //   Collection (Physical)
        0x05, 0x09,                     //     Usage Page (Button)
        0x19, 0x01,                     //     Usage Minimum (1)
        0x29, 0x05,                     //     Usage Maximum (5)
        0x15, 0x00,                     //     Logical Minimum (0)
        0x25, 0x01,                     //     Logical Maximum (1)
        0x95.toByte(), 0x05,           //     Report Count (5)
        0x75, 0x01,                     //     Report Size (1)
        0x81.toByte(), 0x02,           //     Input (Data, Var, Abs)
        0x95.toByte(), 0x01,           //     Report Count (1)
        0x75, 0x03,                     //     Report Size (3)
        0x81.toByte(), 0x01,           //     Input (Const)
        0x05, 0x01,                     //     Usage Page (Generic Desktop)
        0x09, 0x30,                     //     Usage (X)
        0x09, 0x31,                     //     Usage (Y)
        0x09, 0x38,                     //     Usage (Wheel)
        0x15, 0x81.toByte(),            //     Logical Minimum (-127)
        0x25, 0x7F,                     //     Logical Maximum (127)
        0x75, 0x08,                     //     Report Size (8)
        0x95.toByte(), 0x03,           //     Report Count (3)
        0x81.toByte(), 0x06,           //     Input (Data, Var, Rel)
        0xC0.toByte(),                  //   End Collection
        0xC0.toByte()                   // End Collection
    )
}

/**
 * HID 管理器状态。
 */
data class HidState(
    /** 当前阶段。 */
    val phase: HidPhase = HidPhase.IDLE,
    /** 蓝牙是否已开启。 */
    val bluetoothEnabled: Boolean = false,
    /** 已连接的主机名称。 */
    val deviceName: String? = null,
    /** 附加提示信息。 */
    val detail: String = ""
)

/**
 * HID 管理器所处阶段。
 */
enum class HidPhase {
    /** 本机不支持蓝牙 HID Device。 */
    UNSUPPORTED,

    /** 空闲 / 已注销。 */
    IDLE,

    /** 正在注册。 */
    REGISTERING,

    /** 注册成功，等待主机连接。 */
    REGISTERED,

    /** 已与主机建立连接。 */
    CONNECTED,

    /** 发生错误。 */
    ERROR
}

/**
 * 方向键及其对应的 HID 键盘 Usage。
 */
enum class Arrow(val usage: Int) {
    UP(0x52),
    DOWN(0x51),
    LEFT(0x50),
    RIGHT(0x4F)
}

/**
 * 鼠标按键及其对应的 HID 报告位掩码。
 */
enum class MouseButton(val mask: Int) {
    LEFT(0x01),
    RIGHT(0x02),
    MIDDLE(0x04)
}
