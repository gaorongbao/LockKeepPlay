package com.repl.keepplay.xposed

import android.content.Context
import android.util.Log
import com.repl.keepplay.launch.FreeformLockAudio
import com.repl.keepplay.launch.WindowTracker
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SystemUI 进程的锁屏续播装配（从 MeiWindow 的 SystemUiHookInstaller 抽出的最小集合）：
 * hook SystemUI Application 的 onCreate 拿 Context，装 [WindowTracker]（窗口名单）+
 * [FreeformLockAudio]（灭屏补播）。
 *
 * 热重载语义与 MeiWindow 相同：Application.onCreate 不会二次触发，[reinstall] 直接用
 * 上一代移交的 Context 重建；方法 hook（WindowTracker 的三个任务事件钩子）换代即失效，
 * 必须在这里重新注册。
 */
class SystemUiAudioInstaller(private val module: XposedModule) {

    private val bound = AtomicBoolean(false)
    private var tracker: WindowTracker? = null
    private var lockAudio: FreeformLockAudio? = null

    @Volatile
    private var appContext: Context? = null

    fun install(classLoader: ClassLoader) {
        // 窗口名单是方法 hook（换代即没），先装 —— 就算 Application 钩子失败也能在日志看到。
        runCatching {
            WindowTracker(module).also { tracker = it }.installHooks(classLoader)
        }.onFailure { module.log(Log.WARN, TAG, "KEEPPLAY_TRACKER_INSTALL_FAILED", it) }

        var installed = false
        for ((index, candidate) in APPLICATION_CLASS_CANDIDATES.withIndex()) {
            try {
                val applicationClass = classLoader.loadClass(candidate)
                val onCreate = applicationClass.getDeclaredMethod("onCreate")
                module
                    .hook(onCreate)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("$ID.app_oncreate.$index")
                    .intercept { chain ->
                        val context = chain.thisObject as? Context
                        if (context != null && appContext == null) appContext = context
                        val result = chain.proceed()
                        if (context != null && bound.compareAndSet(false, true)) {
                            start(context)
                        }
                        result
                    }
                module.log(Log.INFO, TAG, "KEEPPLAY_APP_HOOK_INSTALLED $candidate")
                installed = true
                break
            } catch (exception: ReflectiveOperationException) {
                module.log(Log.WARN, TAG, "KEEPPLAY_APP_TARGET_UNAVAILABLE $candidate", exception)
            } catch (exception: LinkageError) {
                module.log(Log.WARN, TAG, "KEEPPLAY_APP_TARGET_LINKAGE_FAILED $candidate", exception)
            }
        }
        if (!installed) module.log(Log.ERROR, TAG, "KEEPPLAY_NO_APPLICATION_HOOKABLE")
    }

    /** Hot reload 重建入口：onCreate 已跑过（钩不到了），直接用移交的 Context 重启运行时。 */
    fun reinstall(context: Context, classLoader: ClassLoader?) {
        runCatching {
            WindowTracker(module).also { tracker = it }.installHooks(classLoader ?: javaClass.classLoader)
        }.onFailure { module.log(Log.WARN, TAG, "KEEPPLAY_TRACKER_REINSTALL_FAILED", it) }
        bound.set(false)
        appContext = context
        start(context)
    }

    fun capturedContext(): Context? = appContext

    fun dispose() {
        runCatching { lockAudio?.dispose() }
        lockAudio = null
        tracker = null
        bound.set(false)
        module.log(Log.INFO, TAG, "KEEPPLAY_DISPOSED_FOR_HOT_RELOAD")
    }

    private fun start(context: Context) {
        val t = tracker
        if (t == null) {
            module.log(Log.WARN, TAG, "KEEPPLAY_START_NO_TRACKER")
            return
        }
        val audio = FreeformLockAudio(
            context,
            { t.currentWindowPackages() },
            { },
        ) { priority, message, error ->
            module.log(priority, TAG, message, error)
        }
        lockAudio = audio
        audio.start()
        module.log(Log.INFO, TAG, "KEEPPLAY_READY")
    }

    private companion object {
        const val TAG = "KeepPlay"
        const val ID = "keepplay.systemui"

        /** AOSP first, HyperOS 17 impl second（与 MeiWindow 同款候选表）。 */
        val APPLICATION_CLASS_CANDIDATES = listOf(
            "com.android.systemui.SystemUIApplication",
            "com.android.systemui.application.impl.SystemUIApplicationImpl",
        )
    }
}
