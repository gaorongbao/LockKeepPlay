# 锁屏续播 (LockKeepPlay)

<p align="center">
  <b>让 HyperOS 上贴边 / 迷你小窗的应用在锁屏后继续播放的 LSPosed 模块</b>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-HyperOS%20%7C%20Android%2016%2B-brightgreen.svg" alt="Platform" />
  <img src="https://img.shields.io/badge/Framework-LSPosed%20(API%20102)-blue.svg" alt="LSPosed" />
  <img src="https://img.shields.io/badge/License-GPL--3.0-lightgrey.svg" alt="License" />
</p>

---

## 📖 简介

HyperOS 上把视频应用收成贴边 / 迷你小窗后，一按电源键锁屏，视频就会暂停。原因有两条独立链路：

1. **系统侧**：灭屏流程会 `startPausing` 掉前台 activity，小窗应用因此收到 `onPause` 而停播；
2. **应用侧**：部分应用（如抖音）自己注册了 `SCREEN_OFF` 广播，灭屏时主动暂停。

本模块只做一件事：**让正开着小窗的应用锁屏后不停播**。通过三层互相独立的修复覆盖这两条链路。

---

## 🧱 三层实现

| 层 | 进程 | 钩子 | 作用 |
|---|---|---|---|
| `FreeformSleepPauseSkipper` | system_server | `TaskFragment.startPausing` | 灭屏流程中不暂停 freeform（小窗）activity |
| `BroadcastSuppressor` | system_server | `IIntentReceiver.performReceive` | 不把 `SCREEN_OFF` 投递给正开着小窗的应用 |
| `FreeformLockAudio` | SystemUI | `SCREEN_OFF` 广播 + MediaSession | 万一还是被暂停，灭屏 1.5s 后对「刚被锁屏暂停」的会话补发 `play()` |

前两层是「不让它停」，第三层是兜底「停了就续上」。

### 关键设计

- **只认 freeform 窗口**：拦截条件都要求目标处于 freeform 窗口模式（`windowingMode == 5`），全屏应用完全不受影响。
- **宁欠勿违**：补播层只续播「暂停时刻落在灭屏瞬间窗口内」的会话，用户提前手动暂停的绝不拉起；读不到暂停时间也一律不续播。
- **窗口名单是缓存**：锁屏瞬间 ROM 会把小窗任务从 freeform 列表藏掉，现查必得空集，所以名单跟着任务事件（`onTaskAppeared` / `onTaskVanished` / `onTaskModeChanged`）走。
- **闹钟类应用排除**：见 `lightopen/FreeformExclusions.kt`，时钟/闹钟的生命周期一律交回系统。

---

## 📦 安装

1. 安装 APK；
2. 在 **LSPosed** 中启用本模块，作用域勾选 **系统框架（system）** 与 **com.android.systemui**；
3. **重启手机**（system_server 侧的钩子需要重启生效）。

无需任何设置：模块专为这一件事存在，想关闭就在 LSPosed 里停用。

> 若与其它模块同时修改同一套系统行为，请只保留一个，避免重复挂钩。

---

## 🔍 日志

日志 TAG 为 `KeepPlay`，可用下面的命令观察各层命中情况：

```bash
adb logcat -s KeepPlay
```

常见关键字：

- `FREEFORM_SLEEP_PROBE` — 第 1 层拦截灭屏暂停
- `BCAST_*` — 第 2 层广播拦截
- `LOCK_AUDIO_*` — 第 3 层补播链路

---

## 🚧 构建

```bash
./gradlew assembleRelease
```

产物在 `app/build/outputs/apk/release/app-release.apk`。

---

## 📄 开源许可

本项目基于 GPL-3.0 License 开源。
