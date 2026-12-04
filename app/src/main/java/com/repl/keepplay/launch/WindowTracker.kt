package com.repl.keepplay.launch

import android.util.Log
import com.repl.keepplay.contactbar.FreeformTask
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap

/**
 * 「当前正开着小窗的包名」的独立记账 —— 从 MeiWindow 的 FlymeFreeformController 里抽出的
 * 最小集合（原版这一职责与遮罩/手势/静音等全部功能耦合在一张 windows 表上）。
 *
 * 数据源与原版一致：hook HyperOS `MiuiFreeformModeTaskRepository` 的三个任务事件
 * （WMShell 线程，先于主线程感知），维护 taskId → taskInfo。
 *
 * **为什么是缓存而不是现查**：锁屏瞬间 ROM 会把小窗任务从 freeform 列表里藏掉
 * （真机日志：亮屏 n=1 aweme，锁屏后 1.5s 现查 n=0），锁屏那一刻现查必得空集，
 * 续播就没有目标了。这份缓存跟着任务事件走，灭屏时读到的正是灭屏前那一瞬的名单。
 */
class WindowTracker(private val module: XposedModule) {

    private val windows = ConcurrentHashMap<Int, Any>()

    /** [windows] 的派生缓存，任意线程读写（[FreeformLockAudio] 在主线程读）。 */
    @Volatile
    private var lastWindowPackages: List<String> = emptyList()

    /** 当前开着小窗的包名 —— [FreeformLockAudio] 的唯一数据源。 */
    fun currentWindowPackages(): List<String> = lastWindowPackages

    fun installHooks(classLoader: ClassLoader) {
        val repoClass = runCatching {
            classLoader.loadClass(REPOSITORY_CLASS)
        }.getOrNull()
        if (repoClass == null) {
            module.log(Log.WARN, TAG, "KEEPPLAY_REPO_CLASS_MISSING $REPOSITORY_CLASS")
            return
        }
        var hooks = 0

        // onTaskAppeared(MiuiFreeformModeTaskInfo) —— 新小窗任务入账。
        repoClass.declaredMethods.filter { it.name == "onTaskAppeared" && it.parameterCount == 1 }.forEach { m ->
            runCatching {
                module.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("$ID.task_appeared")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val taskInfo = chain.args[0]
                        if (taskInfo != null && taskInfo !is Number) track(taskInfo)
                        result
                    }
                hooks++
            }
        }

        // onTaskVanished(int) —— 小窗关闭出账（名单必须跟着缩，否则会给已关闭的应用续播）。
        repoClass.declaredMethods.filter { it.name == "onTaskVanished" && it.parameterCount == 1 }.forEach { m ->
            runCatching {
                module.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("$ID.task_vanished")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val taskId = (chain.args[0] as? Number)?.toInt() ?: -1
                        if (taskId > 0 && windows.remove(taskId) != null) refresh()
                        result
                    }
                hooks++
            }
        }

        // onTaskModeChanged(info, old, new, ...) —— 迷你/贴边/普通互相转换，更新最新形态。
        repoClass.declaredMethods.filter { it.name == "onTaskModeChanged" && it.parameterCount >= 3 }.forEach { m ->
            runCatching {
                module.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("$ID.task_mode_changed")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val taskInfo = chain.args[0]
                        if (taskInfo != null && taskInfo !is Number) track(taskInfo)
                        result
                    }
                hooks++
            }
        }
        module.log(Log.INFO, TAG, "KEEPPLAY_TRACKER_HOOKS_INSTALLED n=$hooks")
    }

    private fun track(taskInfo: Any) {
        val taskId = taskIdOf(taskInfo)
        if (taskId <= 0) return
        if (windows.size > MAX_TRACKED_WINDOWS) windows.clear()
        windows[taskId] = taskInfo
        refresh()
    }

    private fun refresh() {
        val packages = LinkedHashSet<String>()
        for (info in windows.values) {
            if (FreeformTask.isExiting(info)) continue
            val packageName = FreeformTask.packageName(info) ?: continue
            if (packageName.isNotEmpty()) packages.add(packageName)
        }
        lastWindowPackages = packages.toList()
    }

    private fun taskIdOf(taskInfo: Any): Int = runCatching {
        taskInfo.javaClass.getMethod("getTaskId").invoke(taskInfo) as Int
    }.getOrElse {
        runCatching {
            taskInfo.javaClass.getField("mTaskId").get(taskInfo) as Int
        }.getOrDefault(-1)
    }

    private companion object {
        const val TAG = "KeepPlay"
        const val ID = "keepplay.tracker"
        const val REPOSITORY_CLASS =
            "com.android.wm.shell.multitasking.miuifreeform.MiuiFreeformModeTaskRepository"
        const val MAX_TRACKED_WINDOWS = 64
    }
}
