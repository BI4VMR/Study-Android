package net.bi4vmr.study.hidhost

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 车机端 HID Host（主机）管理器。
 *
 * 车机重复休眠、重启蓝牙后，HID Host 不会自动重新连接已配对的键鼠设备，
 * 必须由某个组件主动调用 [BluetoothHidHost.connect]。本管理器通过前台服务常驻，
 * 监听配对/连接状态并周期重试，保持与目标设备的连接。
 *
 * 注意：`BluetoothHidHost` 是 `@SystemApi`，且 `connect()` 需要
 * `BLUETOOTH_PRIVILEGED` 权限。普通应用无法调用，必须将本应用安装到
 * priv-app 并加入 privapp-permissions 白名单。这里通过反射调用，避免编译期
 * 依赖隐藏的 SDK 接口。
 *
 * @since 1.0.0
 * @author bi4vmr@outlook.com
 */
@SuppressLint("MissingPermission")
object HidHostManager {

    private const val TAG = "HidHostMgr"

    /** [BluetoothProfile.HID_HOST] 的值，该常量属于 @SystemApi，公开 SDK 中不可用。 */
    const val PROFILE_HID_HOST: Int = 4

    /** 连接 HID 设备所需的高权限，普通应用无法获得。 */
    private const val PERM_BLUETOOTH_PRIVILEGED = "android.permission.BLUETOOTH_PRIVILEGED"

    /** [BluetoothProfile.CONNECTION_POLICY_FORBIDDEN]。 */
    private const val CONNECTION_POLICY_FORBIDDEN: Int = 0

    /** [BluetoothProfile.CONNECTION_POLICY_ALLOWED]。 */
    private const val CONNECTION_POLICY_ALLOWED: Int = 100

    /** HID 服务的 SDP UUID：00001124-0000-1000-8000-00805F9B34FB。 */
    private val HID_UUID: UUID = UUID.fromString("00001124-0000-1000-8000-00805F9B34FB")

    /** HID Host 连接状态广播，与 [BluetoothHidHost.ACTION_CONNECTION_STATE_CHANGED] 一致。 */
    private const val ACTION_HID_STATE_CHANGED =
        "android.bluetooth.input.profile.action.CONNECTION_STATE_CHANGED"

    /** 周期检查间隔。 */
    private const val WATCHDOG_INTERVAL_MS: Long = 2_000L

    /** 连接请求未被接受时的基础重试间隔。 */
    private const val RETRY_BASE_MS: Long = 3_000L

    /** 卡在 CONNECTING 状态的最长时间，超过后主动复位。 */
    private const val CONNECTING_TIMEOUT_MS: Long = 25_000L

    /** SDP 查询的超时时间。 */
    private const val SDP_TIMEOUT_MS: Long = 10_000L

    private const val PREF_NAME = "hid_host"
    private const val KEY_TARGET = "target_address"
    private const val KEY_AUTO_START = "auto_start"

    private val _state = MutableStateFlow(HostState())
    val state: StateFlow<HostState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()

    private var appContext: Context? = null
    private var adapter: BluetoothAdapter? = null
    private var proxy: Any? = null
    private var proxyRequested: Boolean = false
    private var receiverRegistered: Boolean = false

    /** 服务是否正在运行（只有运行时才会自动重试）。 */
    @Volatile
    private var running: Boolean = false

    private var loop: Job? = null

    /** 当前一次连接尝试的开始时间，用于识别长时间卡在 CONNECTING 的情况。 */
    private var connectingSince: Long = 0L

    /** 连续失败次数，用于指数退避。 */
    private var failureCount: Int = 0

    /** 下一次允许发起连接的时间点。 */
    private var nextAttemptAt: Long = 0L

    /** SDP 查询结果：地址 -> 是否声明了 HID 服务。 */
    private val sdpResults = ConcurrentHashMap<String, Boolean>()

    /** 正在进行的 SDP 查询：地址 -> 开始时间。 */
    private val sdpPending = ConcurrentHashMap<String, Long>()

    /**
     * 初始化上下文与蓝牙适配器，但不启动自动重试。
     *
     * 界面在未启动服务时也需要展示已配对设备，因此单独提供该入口。
     */
    fun init(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (appContext == null) {
                appContext = app
                adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
            }
        }
        refresh()
    }

    /**
     * 启动自动连接。
     *
     * 通常在 [HidHostService] 中被调用。
     */
    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (running) return

            appContext = app
            if (adapter == null) {
                adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
            }
            running = true
            _state.update {
                it.copy(
                    running = true,
                    permissionGranted = hasPermission(app, Manifest.permission.BLUETOOTH_CONNECT),
                    privileged = hasPermission(app, PERM_BLUETOOTH_PRIVILEGED)
                )
            }
        }

        registerReceiver(app)
        requestProxy(app)

        loop = scope.launch { watchdogLoop() }
        refresh()
    }

    /** 停止自动连接并释放代理。 */
    fun stop() {
        synchronized(lock) {
            running = false
            loop?.cancel()
            loop = null
        }
        unregisterReceiver()
        closeProxy()
        _state.update { it.copy(running = false, proxyReady = false) }
    }

    /** 重新读取已配对设备与连接状态。 */
    fun refresh() {
        val context = appContext ?: return
        val adapter = adapter ?: return

        val granted = hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
        val privileged = hasPermission(context, PERM_BLUETOOTH_PRIVILEGED)
        val bluetoothOn = granted && runCatching { adapter.isEnabled }.getOrDefault(false)

        val peers = if (bluetoothOn) {
            runCatching {
                adapter.bondedDevices.map { toPeerInfo(it) }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        expireSdpQueries()

        val targetAddress = prefs(context).getString(KEY_TARGET, null)
        val target = peers.firstOrNull { it.address.equals(targetAddress, true) }
        val connectionState = target?.connectionState ?: BluetoothProfile.STATE_DISCONNECTED

        // 连接策略对应系统设置中的“输入设备”开关：
        // 0 = 禁止（开关关闭），100 = 允许（开关打开），-1 = 未知
        val currentProxy = proxy
        val connectionPolicy = if (privileged && target != null && currentProxy != null) {
            val device = runCatching { adapter.getRemoteDevice(target.address) }.getOrNull()
            if (device != null) proxyGetPolicy(currentProxy, device) else -1
        } else {
            -1
        }

        if (connectionState == BluetoothProfile.STATE_CONNECTED && target != null) {
            // 连接成功即说明对方支持 HID，修正 SDP 的探测结果
            sdpResults[target.address] = true
        }

        synchronized(lock) {
            if (connectionState == BluetoothProfile.STATE_CONNECTING) {
                if (connectingSince == 0L) connectingSince = SystemClock.elapsedRealtime()
            } else {
                connectingSince = 0L
            }
        }

        _state.update {
            it.copy(
                permissionGranted = granted,
                privileged = privileged,
                bluetoothOn = bluetoothOn,
                peers = peers,
                targetAddress = targetAddress ?: it.targetAddress,
                targetName = target?.name ?: it.targetName,
                targetHidSupport = target?.hidSupport ?: it.targetHidSupport,
                connectionState = connectionState,
                connectionPolicy = connectionPolicy
            )
        }
    }

    /**
     * 选择自动连接的目标设备，并立即尝试连接一次。
     *
     * 目标地址会写入 SharedPreferences，服务重启后继续使用。
     */
    fun selectTarget(address: String) {
        val context = appContext ?: return
        prefs(context).edit { putString(KEY_TARGET, address) }

        sdpResults.remove(address)
        sdpPending.remove(address)
        synchronized(lock) {
            failureCount = 0
            nextAttemptAt = 0
        }

        _state.update {
            it.copy(
                targetAddress = address,
                targetHidSupport = HidSupport.UNKNOWN,
                message = "已选择目标设备：$address",
                error = null
            )
        }

        refresh()
        scope.launch {
            delay(300)
            tryConnect("选择目标设备")
        }
    }

    /** 清除已选择的目标设备。 */
    fun clearTarget() {
        val context = appContext ?: return
        prefs(context).edit { remove(KEY_TARGET) }
        _state.update {
            it.copy(targetAddress = null, targetName = null, message = "已清除目标设备")
        }
        refresh()
    }

    /**
     * 通过 SDP 查询目标设备是否声明了 HID 服务。
     *
     * 这是“对端是否支持 HID”的辅助判断，查询失败不影响手动连接。
     */
    fun detectHidSupport() {
        val context = appContext ?: return
        val device = targetDevice() ?: run {
            message("请先选择目标设备")
            return
        }
        if (!hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)) {
            message("缺少 BLUETOOTH_CONNECT 权限")
            return
        }

        // 优先使用配对时缓存的 UUID，避免额外建立 ACL
        val cached = runCatching { device.uuids }.getOrNull()
        if (cached?.any { it.uuid == HID_UUID } == true) {
            sdpResults[device.address] = true
            message("已从缓存 UUID 检测到 HID 服务")
            refresh()
            return
        }

        sdpPending[device.address] = SystemClock.elapsedRealtime()
        val started = runCatching { device.fetchUuidsWithSdp() }.getOrDefault(false)
        if (started) {
            message("正在通过 SDP 查询 HID 服务…")
        } else {
            sdpPending.remove(device.address)
            message("SDP 查询未能发起，请稍后重试")
        }
        refresh()
    }

    /** 立即尝试连接一次（忽略退避间隔，用于界面上的手动按钮）。 */
    fun connectNow() {
        if (!running) {
            message("请先启动服务")
            return
        }
        synchronized(lock) {
            failureCount = 0
            nextAttemptAt = 0
        }
        refresh()
        scope.launch { tryConnect("手动连接") }
    }

    /**
     * 打开系统设置中的“输入设备”开关（连接策略设为 ALLOWED）。
     *
     * 注意：[android.bluetooth.BluetoothHidHost.setConnectionPolicy] 在设置为
     * ALLOWED 时只会触发一次 connect()，后续仍然依赖服务自身的重试。
     */
    fun enableConnection() {
        val context = appContext ?: return
        if (!hasPermission(context, PERM_BLUETOOTH_PRIVILEGED)) {
            error("缺少 BLUETOOTH_PRIVILEGED：请将应用放入 priv-app 并加入权限白名单")
            return
        }
        val currentProxy = proxy ?: run {
            message("HID Host 代理尚未就绪")
            return
        }
        val device = targetDevice() ?: run {
            message("请先选择目标设备")
            return
        }

        scope.launch {
            val ok = proxySetPolicy(currentProxy, device, CONNECTION_POLICY_ALLOWED)
            Log.d(TAG, "setConnectionPolicy(ALLOWED) ok=$ok")
            if (ok) {
                synchronized(lock) {
                    failureCount = 0
                    nextAttemptAt = 0
                }
                _state.update {
                    it.copy(
                        connectionPolicy = CONNECTION_POLICY_ALLOWED,
                        message = "已启用输入设备，正在连接",
                        error = null
                    )
                }
            } else {
                error("启用输入设备失败")
            }
            refresh()
        }
    }

    /** 设置是否开机自启。 */
    fun setAutoStart(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_AUTO_START, enabled) }
    }

    /** 是否允许开机自启，默认开启。 */
    fun isAutoStart(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_AUTO_START, true)
    }

    /* ----- 内部逻辑 ----- */

    private suspend fun watchdogLoop() {
        var tick = 0L
        while (running) {
            runCatching { refresh() }
            // 每 4 秒检查一次连接，实际是否发起由状态机和退避决定
            if (tick % 2L == 0L) {
                runCatching { tryConnect("周期检查") }
            }
            delay(WATCHDOG_INTERVAL_MS)
            tick++
        }
    }

    private fun tryConnect(reason: String) {
        synchronized(lock) {
            if (!running) return

            val context = appContext ?: return
            if (!hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)) {
                message("缺少 BLUETOOTH_CONNECT 权限")
                return
            }
            if (!hasPermission(context, PERM_BLUETOOTH_PRIVILEGED)) {
                error("缺少 BLUETOOTH_PRIVILEGED：请将应用放入 priv-app 并加入权限白名单")
                return
            }

            val now = SystemClock.elapsedRealtime()
            if (now < nextAttemptAt) return

            val proxy = proxy ?: run {
                message("HID Host 代理尚未就绪，稍后再试")
                return
            }
            val device = targetDevice() ?: run {
                message("尚未选择目标设备")
                return
            }
            if (runCatching { device.bondState }.getOrDefault(BluetoothDevice.BOND_NONE) !=
                BluetoothDevice.BOND_BONDED
            ) {
                message("目标设备未配对")
                return
            }

            val current = proxyConnectionState(proxy, device)
            if (current != BluetoothProfile.STATE_DISCONNECTED) {
                // 长时间停留在 CONNECTING 时复位一次，避免状态机卡死
                if (current == BluetoothProfile.STATE_CONNECTING &&
                    connectingSince > 0L &&
                    now - connectingSince > CONNECTING_TIMEOUT_MS
                ) {
                    proxyDisconnect(proxy, device)
                    connectingSince = 0L
                    message("连接超时，已复位，准备重试")
                }
                return
            }

            // 连接策略对应系统设置里的“输入设备”开关。FORBIDDEN 表示用户主动关闭，
            // 此时不强行改回，避免与系统设置互相打架。
            if (proxyGetPolicy(proxy, device) == CONNECTION_POLICY_FORBIDDEN) {
                _state.update {
                    it.copy(
                        connectionPolicy = CONNECTION_POLICY_FORBIDDEN,
                        message = "系统设置中已关闭“输入设备”，已暂停自动连接"
                    )
                }
                return
            }

            val accepted = proxyConnect(proxy, device)
            Log.d(TAG, "connect(${device.address}) accepted=$accepted reason=$reason")
            if (accepted) {
                failureCount = 0
                nextAttemptAt = now + RETRY_BASE_MS
                _state.update {
                    it.copy(message = "已发起连接：${device.address}（$reason）", error = null)
                }
            } else {
                failureCount++
                val wait = backoffMs(failureCount)
                nextAttemptAt = now + wait
                _state.update {
                    it.copy(
                        message = "连接请求未被接受（$reason），${wait / 1000} 秒后重试"
                    )
                }
            }
        }
    }

    private fun backoffMs(failures: Int): Long = when {
        failures <= 2 -> 3_000L
        failures <= 4 -> 6_000L
        failures <= 6 -> 15_000L
        else -> 30_000L
    }

    private fun toPeerInfo(device: BluetoothDevice): PeerInfo {
        return PeerInfo(
            name = runCatching { device.name }.getOrNull().orEmpty()
                .ifBlank { device.address },
            address = device.address,
            isBonded = runCatching {
                device.bondState == BluetoothDevice.BOND_BONDED
            }.getOrDefault(false),
            hidSupport = hidSupportOf(device),
            connectionState = proxyConnectionState(proxy, device)
        )
    }

    private fun hidSupportOf(device: BluetoothDevice): HidSupport {
        val cached = runCatching {
            device.uuids?.any { it.uuid == HID_UUID } == true
        }.getOrDefault(false)
        if (cached) return HidSupport.SUPPORTED

        sdpResults[device.address]?.let { found ->
            return if (found) HidSupport.SUPPORTED else HidSupport.NOT_FOUND
        }

        // HID Host 中已有记录的设备，说明曾经成功建立过 HID 连接
        val known = runCatching {
            proxyKnownHidDevices().any { it.address == device.address }
        }.getOrDefault(false)
        if (known) return HidSupport.SUPPORTED

        return HidSupport.UNKNOWN
    }

    private fun expireSdpQueries() {
        val now = SystemClock.elapsedRealtime()
        sdpPending.entries.removeIf { entry ->
            val expired = now - entry.value > SDP_TIMEOUT_MS
            if (expired) {
                sdpResults[entry.key] = false
            }
            expired
        }
    }

    private fun targetDevice(): BluetoothDevice? {
        val context = appContext ?: return null
        val address = prefs(context).getString(KEY_TARGET, null) ?: return null
        return runCatching { adapter?.getRemoteDevice(address) }.getOrNull()
    }

    /* ----- 蓝牙代理 ----- */

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != PROFILE_HID_HOST) return
            Log.d(TAG, "HID Host proxy connected: ${proxy.javaClass.name}")
            HidHostManager.proxy = proxy
            proxyRequested = true
            _state.update { it.copy(proxyReady = true) }
            refresh()
            scope.launch { tryConnect("HID Host 代理就绪") }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != PROFILE_HID_HOST) return
            HidHostManager.proxy = null
            proxyRequested = false
            _state.update { it.copy(proxyReady = false) }
            // 蓝牙关闭后代理会失效，等待蓝牙重新开启
            scope.launch {
                delay(1_500)
                if (running) {
                    appContext?.let { requestProxy(it) }
                }
            }
        }
    }

    private fun requestProxy(context: Context) {
        val adapter = adapter ?: return
        if (proxy != null || proxyRequested) return

        proxyRequested = runCatching {
            adapter.getProfileProxy(context, serviceListener, PROFILE_HID_HOST)
        }.getOrElse { e ->
            error("获取 HID Host 代理失败：${e.javaClass.simpleName}")
            false
        }
    }

    private fun closeProxy() {
        val adapter = adapter ?: return
        val current = proxy ?: return
        runCatching {
            adapter.closeProfileProxy(PROFILE_HID_HOST, current as BluetoothProfile)
        }
        proxy = null
        proxyRequested = false
    }

    /* ----- 广播接收 ----- */

    private val receiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val btState = intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR
                    )
                    when (btState) {
                        BluetoothAdapter.STATE_ON -> {
                            synchronized(lock) {
                                failureCount = 0
                                nextAttemptAt = 0
                            }
                            requestProxy(context)
                        }

                        BluetoothAdapter.STATE_OFF -> {
                            // 蓝牙关闭后代理必然失效，清理后等待再次开启
                            closeProxy()
                            _state.update { it.copy(proxyReady = false) }
                        }
                    }
                    refresh()
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device = IntentCompat.getParcelableExtra(
                        intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
                    )
                    refresh()
                    if (device?.bondState == BluetoothDevice.BOND_BONDED) {
                        scope.launch { tryConnect("配对完成") }
                    }
                }

                BluetoothDevice.ACTION_UUID -> {
                    val device = IntentCompat.getParcelableExtra(
                        intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
                    ) ?: return
                    val uuids = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                        ?.filterIsInstance<ParcelUuid>()
                    val hasHid = uuids?.any { it.uuid == HID_UUID } == true
                    sdpResults[device.address] = hasHid
                    sdpPending.remove(device.address)
                    _state.update {
                        it.copy(
                            message = if (hasHid) {
                                "SDP：对端声明了 HID 服务"
                            } else {
                                "SDP：未检测到 HID 服务（仍可尝试连接）"
                            }
                        )
                    }
                    refresh()
                }

                ACTION_HID_STATE_CHANGED -> refresh()
            }
        }
    }

    private fun registerReceiver(context: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_UUID)
            addAction(ACTION_HID_STATE_CHANGED)
        }
        runCatching {
            // 蓝牙广播由蓝牙进程（非本应用）发送，必须使用 EXPORTED；
            // 这些 action 都是受保护广播，其他应用无法伪造。
            ContextCompat.registerReceiver(
                context, receiver, filter, ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        }
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        runCatching { appContext?.unregisterReceiver(receiver) }
        receiverRegistered = false
    }

    /* ----- 反射调用 BluetoothHidHost ----- */

    private fun proxyConnect(proxy: Any, device: BluetoothDevice): Boolean {
        return invoke(proxy, "connect", arrayOf(device), arrayOf(BluetoothDevice::class.java))
            as? Boolean ?: false
    }

    private fun proxyDisconnect(proxy: Any, device: BluetoothDevice) {
        invoke(proxy, "disconnect", arrayOf(device), arrayOf(BluetoothDevice::class.java))
    }

    private fun proxyConnectionState(proxy: Any?, device: BluetoothDevice): Int {
        if (proxy == null) return BluetoothProfile.STATE_DISCONNECTED
        return invoke(
            proxy, "getConnectionState", arrayOf(device), arrayOf(BluetoothDevice::class.java)
        ) as? Int ?: BluetoothProfile.STATE_DISCONNECTED
    }

    private fun proxyGetPolicy(proxy: Any, device: BluetoothDevice): Int {
        return invoke(
            proxy, "getConnectionPolicy", arrayOf(device), arrayOf(BluetoothDevice::class.java)
        ) as? Int ?: -1
    }

    private fun proxySetPolicy(proxy: Any, device: BluetoothDevice, policy: Int): Boolean {
        return invoke(
            proxy,
            "setConnectionPolicy",
            arrayOf(device, policy),
            arrayOf(BluetoothDevice::class.java, Integer.TYPE)
        ) as? Boolean ?: false
    }

    private fun proxyKnownHidDevices(): List<BluetoothDevice> {
        val proxy = proxy ?: return emptyList()
        val states = intArrayOf(
            BluetoothProfile.STATE_DISCONNECTED,
            BluetoothProfile.STATE_CONNECTING,
            BluetoothProfile.STATE_CONNECTED,
            BluetoothProfile.STATE_DISCONNECTING
        )
        val result = invoke(
            proxy, "getDevicesMatchingConnectionStates", arrayOf(states), arrayOf(IntArray::class.java)
        )
        return (result as? List<*>)?.filterIsInstance<BluetoothDevice>() ?: emptyList()
    }

    private fun invoke(
        target: Any,
        method: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        return try {
            target.javaClass.getMethod(method, *types).invoke(target, *args)
        } catch (e: Throwable) {
            onReflectError(method, e)
            null
        }
    }

    private fun onReflectError(method: String, e: Throwable) {
        val cause = (e as? InvocationTargetException)?.cause ?: e
        Log.w(TAG, "reflect $method() failed", cause)
        when (cause) {
            is SecurityException -> error(
                "调用 $method() 被拒绝：${cause.message}\n" +
                    "需要 BLUETOOTH_PRIVILEGED（priv-app + 权限白名单）"
            )

            is NoSuchMethodException -> error("当前系统不支持 HID Host 的 $method()")
            else -> error("$method() 调用失败：${cause.javaClass.simpleName}: ${cause.message}")
        }
    }

    /* ----- 工具方法 ----- */

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun hasPermission(context: Context, permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun message(text: String) {
        _state.update { it.copy(message = text) }
    }

    private fun error(text: String) {
        _state.update { it.copy(error = text) }
    }
}

/** 对端是否声明 HID 服务的探测结果。 */
enum class HidSupport {
    /** 尚未探测。 */
    UNKNOWN,

    /** 已确认支持 HID。 */
    SUPPORTED,

    /** SDP 未找到 HID 服务，可能对端未注册 HID。 */
    NOT_FOUND,
}

/** 已配对设备信息。 */
data class PeerInfo(
    val name: String,
    val address: String,
    val isBonded: Boolean,
    val hidSupport: HidSupport,
    val connectionState: Int,
)

/** 车机端 HID Host 的运行状态。 */
data class HostState(
    val running: Boolean = false,
    val permissionGranted: Boolean = false,
    val privileged: Boolean = false,
    val bluetoothOn: Boolean = false,
    val proxyReady: Boolean = false,
    val targetAddress: String? = null,
    val targetName: String? = null,
    val targetHidSupport: HidSupport = HidSupport.UNKNOWN,
    val connectionState: Int = BluetoothProfile.STATE_DISCONNECTED,
    /** 连接策略：0 = 禁止（系统开关关闭），100 = 允许（系统开关打开），-1 = 未知。 */
    val connectionPolicy: Int = -1,
    val peers: List<PeerInfo> = emptyList(),
    val message: String = "",
    val error: String? = null,
)
