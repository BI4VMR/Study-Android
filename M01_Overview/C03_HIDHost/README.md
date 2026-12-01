# C03_HIDHost：车机端 HID 自动连接

车机作为 **HID Host（主机）**，监听蓝牙状态与配对状态，自动连接已配对的 HID 键鼠设备
（对应 `M01_Overview/C02_BTHID` 中的手机端）。

## 为什么需要它

车机的蓝牙栈不会自动重连 HID 设备：

- 蓝牙栈启用时只加载已配对 HID 设备的描述符，不会主动发起连接；
- `BluetoothHidHost.connect()` 是一次性请求，失败即回到 `DISCONNECTED`，没有自动重试；
- HID Device 是被动端，手机侧无法主动发起连接。

因此必须有组件常驻，并在设备断开时重新调用 `connect()`。

## 关于系统设置里的“输入设备”开关

这个开关**不代表是否已连接**，它对应的是连接策略（policy）：

- AOSP `HidProfile.isEnabled()` 的实现是
  `getConnectionPolicy(device) != CONNECTION_POLICY_FORBIDDEN`，即“没有禁止”就显示为开；
- 配对完成后策略通常是 `ALLOWED`（100），所以开关看起来是开的，但 HID 链路可能根本没建立；
- 只有把开关从开拨到关、再拨回开时，`setEnabled(true)` 才会写入
  `setConnectionPolicy(ALLOWED)`，而 `HidHostService.setConnectionPolicy(ALLOWED)`
  内部会调用一次 `connect()`，所以“开关一次”才真正连上；
- 如果开关本来就是开的，再点一下只会关闭它，`setEnabled(true)` 在策略已经大于等于
  `ALLOWED` 时不会做任何事。

所以本服务不依赖这个开关的状态，而是轮询真实的 `getConnectionState()` 并直接调用
`connect()`。如果用户在系统设置中主动关闭“输入设备”（策略变为 `FORBIDDEN`），
本服务会尊重该选择并暂停自动连接，界面会显示“已关闭”，并提供“启用输入设备”按钮。

## 权限要求（重要）

`BluetoothHidHost.connect()` 在 `HidHostService` 中强制校验：

```java
enforceBluetoothPrivilegedPermission(service);   // android.permission.BLUETOOTH_PRIVILEGED
```

`BLUETOOTH_PRIVILEGED` 是 `signature|privileged` 权限，**普通安装的应用无法获得**，
必须在 `priv-app` 中运行并加入白名单。

> 该权限不要求 platform 签名：只要是 priv-app，并且白名单中包含该权限即可。

### 安装到 priv-app（userdebug / root）

> **重要：先放白名单，再重启。**
> 如果 APK 已进入 `priv-app` 但白名单缺失，在 `ro.control_privapp_permissions=enforce`
> 的设备上可能直接导致开机失败（system_server 启动时校验不通过）。
> 不确定时可以把 `ro.control_privapp_permissions` 临时设为 `log`。

```bash
adb root
adb remount

# 1. 推送 APK
adb shell mkdir -p /system/priv-app/HidHost
adb push M01_Overview/C03_HIDHost/build/outputs/apk/debug/C03_HIDHost-debug.apk \
    /system/priv-app/HidHost/HidHost.apk

# 2. 推送权限白名单
adb push privapp-permissions-hidhost.xml /system/etc/permissions/
adb shell chmod 644 /system/etc/permissions/privapp-permissions-hidhost.xml

# 3. 重启生效
adb reboot
```

`privapp-permissions-hidhost.xml` 内容：

```xml
<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <privapp-permissions package="net.bi4vmr.study.overview.hidhost">
        <permission name="android.permission.BLUETOOTH_PRIVILEGED" />
    </privapp-permissions>
</permissions>
```

### 多用户

如果车机的当前用户不是 `u0`（例如 `f2cb3f4d` 为 `u11`），需要确保应用在该用户下可用：

```bash
adb shell pm install-existing --user 11 net.bi4vmr.study.overview.hidhost
adb shell am start --user 11 -n \
    net.bi4vmr.study.overview.hidhost/net.bi4vmr.study.MainActivity
```

`HidHostService` 会校验调用者必须是 active user，否则会报
`Not allowed for non-active user`。

### 确认权限是否生效

```bash
adb shell dumpsys package net.bi4vmr.study.overview.hidhost | grep -i -A3 privileged
```

应能看到 `android.permission.BLUETOOTH_PRIVILEGED: granted=true`。
也可以在应用界面查看：如果顶部没有“缺少 BLUETOOTH_PRIVILEGED”的提示，说明权限已生效。

## 使用

1. 在系统蓝牙设置中与手机完成配对；
2. 打开应用，点击“刷新”，在已配对设备中选择目标；
3. 点击“启动服务”；
4. 服务会常驻，并在以下时机尝试连接：
   - 蓝牙开启；
   - 配对完成；
   - HID 连接断开；
   - 周期检查（2 秒一次，失败后指数退避）；
5. 可以点击“检测 HID”通过 SDP 查询对端是否声明 HID 服务（`0x1124`），
   未检测到也可以直接连接尝试。

## 备注

- `BluetoothHidHost` 是 `@SystemApi`，代码中通过反射调用，避免依赖隐藏 SDK；
- 如果系统不支持或调用被拒绝，界面会直接显示原因；
- 开机自启由 `BootReceiver` 实现，可在界面中关闭。
