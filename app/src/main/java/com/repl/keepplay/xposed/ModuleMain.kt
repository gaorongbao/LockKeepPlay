package com.repl.keepplay.xposed

import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * 「锁屏续播」(KeepPlay) —— 从 MeiWindow 解耦出来的独立 Xposed 模块，只做一件事：
 * 贴边/迷你小窗的应用锁屏后不停播。
 *
 * 三层（与 MeiWindow 内已验证的方案一致，类注释见各自文件）：
 *  1. [FreeformSleepPauseSkipper]（system_server）：灭屏不暂停 freeform 小窗 activity；
 *  2. [BroadcastSuppressor]（system_server）：吞掉开小窗应用的 SCREEN_OFF 广播（防抖音等自停）；
 *  3. [FreeformLockAudio]（SystemUI）：灭屏 +1.5s 对「刚被锁屏暂停」的会话补发 play()，
 *     窗口名单来自 [WindowTracker]。
 *
 * 无设置、无开关：专为这一件事存在，想关就在 LSPosed 里停用本模块。
 * 作用域（scope.list）：system + com.android.systemui。
 */
class ModuleMain : XposedModule() {

    private var processName: String? = null
    private var systemUiInstaller: SystemUiAudioInstaller? = null
    private var systemUiClassLoader: ClassLoader? = null

    /** system_server 的 classloader（热重载后重建系统侧钩子要用）。 */
    private var systemServerClassLoader: ClassLoader? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        processName = param.processName
        if (param.processName == PROCESS_SYSTEM) {
            log(Log.INFO, TAG, "KEEPPLAY_LOADED_SYSTEM_SERVER")
            return
        }
        if (param.processName != PROCESS_SYSTEM_UI) {
            log(Log.WARN, TAG, "KEEPPLAY_SKIPPED_UNEXPECTED_PROCESS")
            return
        }
        // FreeformLockAudio 反射 @hide 的 AudioPlaybackConfiguration.getClientUid/getPlayerState。
        // 空字符串前缀 = 全豁免（与 MeiWindow 同款用法）。
        val exempted = runCatching {
            org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("")
        }.getOrDefault(false)
        log(if (exempted) Log.INFO else Log.WARN, TAG, "KEEPPLAY_HIDDEN_API_EXEMPT=$exempted")
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        processName = PROCESS_SYSTEM
        systemServerClassLoader = param.classLoader
        installSystemServerHooks(param.classLoader)
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (processName != PROCESS_SYSTEM_UI || param.packageName != PROCESS_SYSTEM_UI) return
        systemUiClassLoader = param.classLoader
        SystemUiAudioInstaller(this).also { systemUiInstaller = it }.install(param.classLoader)
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        log(Log.INFO, TAG, "KEEPPLAY_HOT_RELOAD_ACCEPTED process=$processName")
        val context = runCatching { systemUiInstaller?.capturedContext() }.getOrNull()
        val loader = systemUiClassLoader ?: systemServerClassLoader
        runCatching {
            param.setSavedInstanceState(arrayOf(processName, context, loader))
        }.onFailure { log(Log.WARN, TAG, "KEEPPLAY_HOT_RELOAD_STATE_SAVE_FAILED", it) }
        runCatching { systemUiInstaller?.dispose() }
        systemUiInstaller = null
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        runCatching {
            var unhooked = 0
            for (handle in param.oldHookHandles) {
                if (handle.id?.startsWith(HOOK_ID_PREFIX) == true) {
                    runCatching { handle.unhook() }
                    unhooked++
                }
            }
            log(Log.INFO, TAG, "KEEPPLAY_HOT_RELOADED process=${param.processName} unhooked=$unhooked")
        }
        runCatching {
            val saved = param.savedInstanceState as? Array<*>
            if (saved != null) {
                if (saved.isNotEmpty()) processName = saved[0] as? String
                if (saved.size > 2) {
                    when (val loader = saved[2] as? ClassLoader) {
                        null -> Unit
                        else -> if (processName == PROCESS_SYSTEM_UI) systemUiClassLoader = loader
                            else systemServerClassLoader = loader
                    }
                }
            }
        }.onFailure { log(Log.WARN, TAG, "KEEPPLAY_HOT_RELOAD_STATE_RESTORE_FAILED", it) }
        if (processName == null) processName = param.processName

        if (processName == PROCESS_SYSTEM_UI) {
            runCatching {
                val ctx = runCatching { systemUiInstaller?.capturedContext() }.getOrNull() ?: systemContext()
                if (ctx == null) {
                    log(Log.WARN, TAG, "KEEPPLAY_HOT_RELOAD_NO_CONTEXT")
                    return@runCatching
                }
                SystemUiAudioInstaller(this).also { systemUiInstaller = it }
                    .reinstall(ctx, systemUiClassLoader)
            }.onFailure { log(Log.WARN, TAG, "KEEPPLAY_HOT_RELOAD_REINSTALL_FAILED", it) }
        }

        // system_server：onSystemServerStarting 不会因热重载再次触发，钩子在这里重建。
        if (processName == PROCESS_SYSTEM) {
            val effectiveLoader = systemServerClassLoader ?: ClassLoader.getSystemClassLoader()
            installSystemServerHooks(effectiveLoader)
        }
    }

    private fun installSystemServerHooks(classLoader: ClassLoader?) {
        runCatching { FreeformSleepPauseSkipper.install(this, classLoader) }
            .onFailure { log(Log.WARN, TAG, "KEEPPLAY_SLEEP_INSTALL_FAILED", it) }
        runCatching { BroadcastSuppressor.install(this, classLoader) }
            .onFailure { log(Log.WARN, TAG, "KEEPPLAY_BCAST_INSTALL_FAILED", it) }
    }

    /** Last-resort Context for a reloaded module instance (system Context is enough). */
    private fun systemContext(): android.content.Context? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = activityThread.getMethod("currentActivityThread").invoke(null)
        activityThread.getMethod("getSystemContext").invoke(current) as? android.content.Context
    }.getOrNull()

    private companion object {
        const val TAG = "KeepPlay"

        /** every hook this module registers is named with this prefix (unhook filter) */
        const val HOOK_ID_PREFIX = "keepplay."

        const val PROCESS_SYSTEM_UI = "com.android.systemui"
        const val PROCESS_SYSTEM = "system"
    }
}
