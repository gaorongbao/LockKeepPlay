package com.repl.keepplay.xposed

import android.util.Log
import com.repl.keepplay.lightopen.FreeformExclusions
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server 侧「灭屏不暂停 freeform 小窗」—— 锁屏续播的系统层统一方案。
 *
 * ## 为什么需要它
 *
 * 灭屏（`PowerManager` → `ActivityTaskManagerService.sleepIfNeededLocked`）会暂停当前前台
 * activity：`mSleeping = true` 后经 `checkReadyForSleepLocked` →
 * `RootWindowContainer.putTasksToSleep` → `Task.goToSleepIfPossible` →
 * `TaskFragment.sleepIfPossible` → **`startPausing(true, null, "sleep")`**（TaskFragment.java:681）。
 * 普通全屏应用收到 pause 后自然停播；被贴边钉成 freeform 小窗的应用也因此停播 ——
 * 这就是「锁屏续播」的系统层根因。
 *
 * 这一层是**唯一必需的修复**，且与目标应用是否被 LSPosed 注入无关：它在系统进程里统一
 * 处理所有开着小窗的应用，所以模块作用域只需要 `system` + `com.android.systemui`，
 * 不必把任何第三方应用挂进来。
 *
 * ## 钩子点
 *
 * 所有暂停路径最终都汇聚到
 * `TaskFragment.startPausing(boolean userLeaving, boolean uiSleeping, ActivityRecord pausing,
 * ActivityRecord resuming, String reason)`（3 参/4 参重载都 delegate 到它）。ROM 自己已在同一
 * 方法内用 `if (pausing.mHyperStub.isCastMode()) { …; return false; }`
 * （TaskFragment.java:1300）抑制暂停 —— 说明「在状态迁移（mPausingActivity=…、setState(PAUSING)）
 * 之前直接 return false」是 ROM 受支持的语义，我们照抄该模式。
 *
 * ## 拦截条件（严格收敛，避免误伤）
 *
 * 1. `pausing != null && !pausing.finishing` —— 关闭/退场路径原样放行（历史上无条件让
 *    makeInvisible 早退曾把小窗卡在中间尺寸关不掉）；
 * 2. `pausing` 处于 freeform 窗口模式（windowingMode == 5，或所属 task 为 freeform）；
 * 3. 当前确实处于灭屏流程：`TaskFragment.mAtmService.isSleepingLocked()` 为 true
 *    （兜底用 startPausing 的 uiSleeping 参数）。
 *
 * 其余一律 `chain.proceed()`。全链路 fail-open：反射解析失败即走原生行为，绝不影响非 MIUI/
 * 非预期 ROM。
 */
object FreeformSleepPauseSkipper {

    private const val TAG = "KeepPlay"
    private const val ID = "keepplay.sys.freeformsleep"

    private const val TASK_FRAGMENT_CLASS = "com.android.server.wm.TaskFragment"
    private const val ACTIVITY_RECORD_CLASS = "com.android.server.wm.ActivityRecord"
    private const val START_PAUSING = "startPausing"

    /** key: "类名#字段/方法名"。 */
    private val fields = ConcurrentHashMap<String, Field?>()
    private val noArgMethods = ConcurrentHashMap<String, Method?>()

    /** logProbe 的节流时间戳。 */
    @Volatile private var lastProbeLogAt = 0L

    fun install(module: XposedInterface, classLoader: ClassLoader?): Boolean {
        return runCatching {
            val taskFragment = findClass(TASK_FRAGMENT_CLASS, classLoader)
            val startPausing = taskFragment?.let { findStartPausing(it) }
            if (startPausing == null) {
                module.log(
                    Log.WARN, TAG,
                    "FREEFORM_SLEEP_RESOLVE_FAILED taskFragment=$taskFragment probes=[${probeLoaders(classLoader)}]",
                )
                return false
            }
            module.hook(startPausing)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("$ID.startPausing")
                .intercept { chain ->
                    try {
                        val pausing = chain.args.getOrNull(2)
                        val skip = pausing != null && shouldSkip(chain.thisObject, pausing, chain.args)
                        logProbe(module, chain.thisObject, pausing, chain.args, skip)
                        if (skip) {
                            false // 跳过暂停：activity 保持 RESUMED，小窗应用继续出声
                        } else {
                            chain.proceed()
                        }
                    } catch (t: Throwable) {
                        module.log(Log.WARN, TAG, "FREEFORM_SLEEP_CALL_FAILED", t)
                        chain.proceed()
                    }
                }
            module.log(Log.INFO, TAG, "FREEFORM_SLEEP_INSTALLED 5-arg startPausing hooked")
            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "FREEFORM_SLEEP_INSTALL_FAILED", it)
            false
        }
    }

    /** 拦截判定：仅灭屏中、非关闭、freeform 小窗三条同时成立才跳过暂停。 */
    private fun shouldSkip(thisObj: Any?, pausing: Any, args: List<Any?>): Boolean {
        // 时钟的生命周期一律交回系统：既不许把闹钟全屏界面判成 freeform，也不许吞它的
        // 灭屏 pause（吞掉会让 Activity 状态与系统 sleep 状态不一致）。见 FreeformExclusions。
        if (FreeformExclusions.isBlocked(objField(pausing, "packageName") as? String)) return false
        if (boolField(pausing, "finishing") == true) return false
        if (!isFreeform(pausing)) return false
        return isSleeping(thisObj, args)
    }

    private fun isFreeform(activity: Any): Boolean {
        if (invokeBool(activity, "inFreeformWindowingMode") == true) return true
        val task = invokeObj(activity, "getTask") ?: return false
        return invokeBool(task, "inFreeformWindowingMode") == true
    }

    private fun isSleeping(thisObj: Any?, args: List<Any?>): Boolean {
        // 灭屏暂停的可靠标记：全 ROM 里只有 TaskFragment.sleepIfPossible → startPausing(true, null,
        // "sleep") 会传 uiSleeping=true，其余 8 个调用点（resumeTopActivity/realStart/finish/
        // makeInvisible/make-active/finishTransition/top-resumed-changed）全传 false。
        // 真机实测本场景 mSleeping 为 false（MIUI 小窗灭屏没走 sleepIfNeededLocked），
        // 所以不能以 isSleepingLocked 为主判据，否则会漏判成 skip=false。
        if (args.getOrNull(1) == true) return true
        if (args.getOrNull(4) == "sleep") return true
        // 兜底：标准 ROM 上 isSleepingLocked 为真时才可能触发的超时链路。
        val atm = thisObj?.let { objField(it, "mAtmService") }
        return atm != null && invokeBool(atm, "isSleepingLocked") == true
    }

    /**
     * 入口诊断（证明钩子活着并给出判定依据）。freeform / 命中跳过时必打；其余按 2s 节流，
     * 避免正常切换应用的日志刷屏。
     */
    private fun logProbe(module: XposedInterface, thisObj: Any?, pausing: Any?, args: List<Any?>, skip: Boolean) {
        val freeform = pausing != null && isFreeform(pausing)
        val now = android.os.SystemClock.uptimeMillis()
        if (!freeform && !skip && now - lastProbeLogAt < 2000) return
        lastProbeLogAt = now
        val pkg = pausing?.let { objField(it, "packageName") as? String }
        val finishing = pausing?.let { boolField(it, "finishing") }
        val atm = thisObj?.let { objField(it, "mAtmService") }
        val sleeping = atm?.let { invokeBool(it, "isSleepingLocked") }
        module.log(
            Log.INFO, TAG,
            "FREEFORM_SLEEP_PROBE reason=${args.getOrNull(4)} pkg=$pkg freeform=$freeform " +
                "finishing=$finishing uiSleeping=${args.getOrNull(1)} sleeping=$sleeping skip=$skip",
        )
    }

    /** 定位 5 参 startPausing（3 参/4 参重载都 delegate 到它，钩它即全覆盖）。 */
    private fun findStartPausing(cls: Class<*>): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            for (m in runCatching { c.declaredMethods }.getOrElse { emptyArray() }) {
                if (m.name != START_PAUSING || m.parameterTypes.size != 5) continue
                val p = m.parameterTypes
                if (p[0] == Boolean::class.javaPrimitiveType && p[1] == Boolean::class.javaPrimitiveType &&
                    p[2].name == ACTIVITY_RECORD_CLASS && p[3].name == ACTIVITY_RECORD_CLASS &&
                    p[4] == String::class.java
                ) {
                    m.isAccessible = true
                    return m
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun boolField(obj: Any, name: String): Boolean? {
        val f = fieldOf(obj.javaClass, name) ?: return null
        return runCatching { f.getBoolean(obj) }.getOrNull()
    }

    private fun objField(obj: Any, name: String): Any? {
        val f = fieldOf(obj.javaClass, name) ?: return null
        return runCatching { f.get(obj) }.getOrNull()
    }

    /** 类名+字段名 为键的字段缓存（沿父类链查找）。 */
    private fun fieldOf(cls: Class<*>, name: String): Field? =
        fields.computeIfAbsent("${cls.name}#$name") {
            var cur: Class<*>? = cls
            var found: Field? = null
            while (cur != null && found == null) {
                found = runCatching {
                    cur.getDeclaredField(name).apply { isAccessible = true }
                }.getOrNull()
                if (found == null) cur = cur.superclass
            }
            found
        }

    private fun invokeBool(obj: Any, name: String): Boolean? {
        val m = noArgMethod(obj.javaClass, name) ?: return null
        return runCatching { m.invoke(obj) as? Boolean }.getOrNull()
    }

    private fun invokeObj(obj: Any, name: String): Any? {
        val m = noArgMethod(obj.javaClass, name) ?: return null
        return runCatching { m.invoke(obj) }.getOrNull()
    }

    /** 无参方法，沿父类链按名查找并缓存。 */
    private fun noArgMethod(cls: Class<*>, name: String): Method? =
        noArgMethods.computeIfAbsent("${cls.name}#$name") {
            var cur: Class<*>? = cls
            var found: Method? = null
            while (cur != null && found == null) {
                found = runCatching { cur.getDeclaredMethod(name) }.getOrNull()
                if (found == null) cur = cur.superclass
            }
            found?.apply { isAccessible = true }
        }

    private fun findClass(name: String, loader: ClassLoader?): Class<*>? {
        for (cl in loaderCandidates(loader)) {
            runCatching { Class.forName(name, false, cl) as Class<*> }.getOrNull()?.let { return it }
        }
        return runCatching { Class.forName(name) as Class<*> }.getOrNull()
    }

    /**
     * 解析失败时的诊断：列出每个候选 loader 能否装载目标类（真机日志可直接定位
     * system_server 里的框架 loader 归属）。
     */
    private fun probeLoaders(loader: ClassLoader?): String =
        loaderCandidates(loader).joinToString(" | ") { cl ->
            val ok = runCatching { Class.forName(TASK_FRAGMENT_CLASS, false, cl) != null }
                .getOrDefault(false)
            "${cl.javaClass.name}@${Integer.toHexString(System.identityHashCode(cl))} ok=$ok"
        }

    /**
     * 类解析候选 loader：优先框架给的 loader；热重载时它常为 null（system_server 不保存
     * classloader），回退到 LSPosed 模块自身 loader / framework 的 system loader。
     */
    private fun loaderCandidates(loader: ClassLoader?): List<ClassLoader> = listOfNotNull(
        loader,
        systemServerLoader(),
        FreeformSleepPauseSkipper::class.java.classLoader,
        android.util.Log::class.java.classLoader,
        ClassLoader.getSystemClassLoader(),
    ).distinct()

    /**
     * 从运行中的 ActivityThread 派生 system_server 的框架 loader。真机实测：模块自身 loader
     * （LSPosed 注入的 o1）、BootClassLoader、ClassLoader.getSystemClassLoader() 都看不到
     * `com.android.server.*`；而 system_server 的 `ActivityThread` 系统 Context 持有的是
     * 装载 services.jar 的那个 PathClassLoader。
     */
    private fun systemServerLoader(): ClassLoader? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = activityThread.getMethod("currentActivityThread").invoke(null) ?: return@runCatching null
        val context = activityThread.getMethod("getSystemContext").invoke(current) as? android.content.Context
        context?.classLoader
    }.getOrNull()
}