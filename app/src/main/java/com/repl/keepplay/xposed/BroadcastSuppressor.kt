package com.repl.keepplay.xposed

import android.content.Intent
import android.util.Log
import com.repl.keepplay.lightopen.FreeformExclusions
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server 灭屏广播抑制 —— 「锁屏小窗续播」的根治层（第五版）。
 *
 * ## 根因（真机日志三重证实，前四版方案为何失败）
 *
 * 抖音锁屏瞬间音频 paused 时，dumpsys activity 显示其 activity **全程 RESUMED**（可见性
 * 层没动它）、窗口失焦早在贴边钉住时就发生（音频仍继续播到灭屏）、无任何冻结记录 ——
 * 暂停由 **app 自己的 SCREEN_OFF 广播接收器**触发（抖音的省电策略）。因此：
 * - v1 可见性豁免（LockKeepVisible，makeInvisible 早退）：锁屏根本不走 makeInvisible
 *   （LOCKVIS_DECIDE 零调用），方向证伪；
 * - v2 媒体会话 play()（FreeformLockAudio 三通道）：会话失活查不到 + app 拒绝后台恢复；
 * - v3 队列谓词 hook（BroadcastQueueImpl#shouldSkipReceiver）：private 方法被 AOT 直调
 *   绕过 hook 入口，装载成功却零调用；
 * - v4 IApplicationThread$Stub$Proxy#scheduleRegisteredReceiver：零调用 —— 本 ROM 的
 *   现代队列**根本不走该方法**，注册接收者直接经 IIntentReceiver.performReceive 投递；
 * - v5（本类）：拦截 **`IIntentReceiver$Stub$Proxy#performReceive`** —— 注册接收者投递
 *   的最后一跳（interface 分发，vtable 查找，不可被编译期直调绕过），吞掉 transact =
 *   目标 app 永远不知道屏幕灭了。同时保留 v4 的 scheduleRegisteredReceiver 钩子作为
 *   老路径兜底（双保险，行为一致）。
 *
 * ## 目标应用识别
 *
 * 投递用的 IIntentReceiver 代理对象按 ReceiverList 归属（每个注册列表一份，构造时持有
 * ProcessRecord）。hook `ReceiverList` 构造器建立 proxy → packageName 映射；分发瞬间按
 * `thisObject` 查表（ProcessRecord.makeActive 在本 ROM 不存在 —— v4 实测 false，弃用）。
 * 名单来自 ATMS 自查（getTasks 窗口模式 ==5 的任务包名，单进程真相，1s 缓存）。
 *
 * ## 安全性
 *
 * 只拦 ACTION_SCREEN_OFF 且接收者进程开着 freeform 小窗；带 ordered 标记的广播不拦
 * （避免有序广播断链）。解析失败全链路 fail-open（名单空 = 不拦截 = 原生行为）。
 *
 * ## 第六版修复（真机实测：本类长期零日志 = 根本没装上）
 *
 * 真机全量 logcat（含 00:38 / 00:57 两次灭屏）里 **`BCAST_RAW/BCAST_SEEN/BCAST_SUPPRESS`
 * 一条都没有** —— `BCAST_RAW` 是 [shouldBlock] 每 2s 必打一次的入口探针，零输出说明
 * `performReceive` / `scheduleRegisteredReceiver` 两个钩子**从未被调用**。而 ROM 反编译
 * 证实现代队列确实经 `IApplicationThread.scheduleRegisteredReceiver` 投递注册接收者
 * （BroadcastQueueImpl.dispatchReceivers，`onewayThread.scheduleRegisteredReceiver(...)`），
 * 钩子点本身没错。真正原因是**类解析**：旧 [findClass] 在 `loader == null` 时直接返回 null，
 * 而 system_server 下 LSPosed 传入的 `param.classLoader` 常为 null（同模块 [FreeformSleepPauseSkipper]
 * 的实证）→ 三个目标类全部解析失败 → `hooks == 0` 静默 return false → 抑制层从未生效。
 * 修复：多候选 loader（含 ActivityThread 派生框架 loader）+ 默认 loader 兜底。
 *
 * 同时修掉 [shouldBlock] 里两处会静默失效的判定：
 * - 接收者代理取值：`performReceive` 的 `thisObject` 是 IIntentReceiver 代理，但
 *   `scheduleRegisteredReceiver` 的 `args[0]` 才是（`thisObject` 是 IApplicationThread 代理，
 *   不在映射表里）——旧实现只查 `thisObject`，走投递钩子时取不到包名 → 永不拦截；
 * - ordered 判定：旧实现「任一 Boolean 为真即放行」，会把 `assumeDelivered` 等后续布尔位
 *   误当成 ordered → 抑制被静默跳过。改为只取 Intent 之后的第一个 Boolean。
 *
 * ## 第七版修复（v1.0.1：threadPkgMap 泄漏 system_server BinderProxy，20h 必崩）
 *
 * 旧实现的映射表是**静态强引用 ConcurrentHashMap**，key 含 native BinderProxy，只 put 不
 * remove：每个曾注册过广播接收者的进程（~981 个、频繁生灭）都在表里沉淀一个「指向死节点、
 * GC 永不回收」的代理（真机实测净增 ~1300 条/小时），约 20 小时撑满 AOSP ProxyMap 上限
 * （~2.6 万）→ `BinderProxyMapSizeException` → system_server 软重启（真机 7.2h / 19.7h
 * 各崩一次，dropbox 实录）。修复：
 * 1. `threadPkgMap` 改 **WeakHashMap（synchronizedMap 包裹）** —— ReceiverList 销毁后条目
 *    自动失效，map 规模回落到「当前存活接收者」量级，native 代理随之可回收；
 * 2. `mapReceiverList` 的全字段反射扫描改为**按声明类型一次性解析缓存**（该构造器每次注册
 *    接收者都走，不是冷路径）；
 * 3. `shouldBlock` 去掉 drop/filterIsInstance 的每条广播两次 List 分配，改下标循环；
 * 4. `BCAST_RAW` 入口探针从 2s 节流放宽到 60s（SCREEN_OFF 专属日志保持 2s）。
 */
object BroadcastSuppressor {

    private const val TAG = "KeepPlay"
    private const val ID = "keepplay.sys.bcastsuppress"

    private const val PROXY_CLASS = "android.app.IApplicationThread\$Stub\$Proxy"
    private const val DELIVER_METHOD = "scheduleRegisteredReceiver"
    private const val RECEIVER_PROXY_CLASS = "android.content.IIntentReceiver\$Stub\$Proxy"
    private const val PERFORM_METHOD = "performReceive"
    private const val RECEIVER_LIST_CLASS = "com.android.server.am.ReceiverList"
    private const val PROCESS_RECORD_CLASS = "com.android.server.am.ProcessRecord"
    private const val ACTION_SCREEN_OFF = "android.intent.action.SCREEN_OFF"

    /** ConfigurationContainer.inFreeformWindowingMode 字节码硬编码值（与 LockKeepVisible 同源）。 */
    private const val WINDOWING_MODE_FREEFORM = 5

    /**
     * IIntentReceiver 代理（及线程代理）→ 包名（ReceiverList 构造器填充）。
     *
     * **key 必须是弱引用**（v1.0.1 根治 system_server BinderProxy 泄漏）：key 内含 native
     * BinderProxy，静态强引用 map 只 put 不 remove，会把「进程已退出、binder 节点已销毁」
     * 的代理永远钉在 ProxyMap 里（真机实测 map 单调增长 ~1300 条/小时，约 20h 撑满 AOSP
     * 2.6 万上限 → `BinderProxyMapSizeException` → system_server 软重启）。弱 key 让
     * ReceiverList 销毁后条目自动失效；BinderProxy 用身份哈希、存活期间稳定，满足
     * WeakHashMap 对 key 的前提。WeakHashMap 非线程安全，而 [shouldBlock] 会在多个
     * binder 线程并发执行，必须包 synchronizedMap。
     */
    private val threadPkgMap: MutableMap<Any, String> =
        Collections.synchronizedMap(WeakHashMap<Any, String>())

    // ATMS 自发现（懒解析，boot classpath 类，无 ROM 变体风险）
    private var atmGetServiceM: Method? = null // ActivityTaskManager.getService()
    private var atmGetTasksM: Method? = null // IActivityTaskManager.getTasks(int, boolean, boolean, int)

    /** TaskInfo 字段缓存（key: "类名#字段名"）。 */
    private val tiFields = ConcurrentHashMap<String, Field?>()

    @Volatile private var lastSeenLogAt = 0L
    @Volatile private var lastPkgLogAt = 0L
    @Volatile private var lastSuppressLogAt = 0L

    @Volatile private var freeformCache: Set<String> = emptySet()
    @Volatile private var freeformCacheAt = 0L
    @Volatile private var freeformFailMsg: String = ""

    fun install(module: XposedInterface, classLoader: ClassLoader?): Boolean {
        return runCatching {
            resolveAtms()
            var hooks = 0

            // 主拦截点：注册接收者投递的最后一跳（本 ROM 现代队列的实际调用）
            val receiverProxyCls = findClass(RECEIVER_PROXY_CLASS, classLoader)
            val performM = receiverProxyCls?.let { findMethodByName(it, PERFORM_METHOD) }
            if (performM != null) {
                module.hook(performM)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("$ID.performReceive")
                    .intercept { chain ->
                        try {
                            if (shouldBlock(chain.args.toList(), chain.thisObject)) {
                                null // 吞掉 transact：目标 app 永远不知道屏幕灭了
                            } else {
                                chain.proceed()
                            }
                        } catch (t: Throwable) {
                            module.log(Log.WARN, TAG, "BCAST_CALL_FAILED", t)
                            chain.proceed()
                        }
                    }
                hooks++
            }

            // 老路径兜底：IApplicationThread.scheduleRegisteredReceiver（v4，现代队列不走但保留）
            val proxyCls = findClass(PROXY_CLASS, classLoader)
            val deliverM = proxyCls?.let { findMethodByName(it, DELIVER_METHOD) }
            if (deliverM != null) {
                module.hook(deliverM)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("$ID.deliver")
                    .intercept { chain ->
                        try {
                            if (shouldBlock(chain.args.toList(), chain.thisObject)) null else chain.proceed()
                        } catch (t: Throwable) {
                            chain.proceed()
                        }
                    }
                hooks++
            }

            // proxy → 包名 映射源：ReceiverList 构造（持有 ProcessRecord + receiver 代理，
            // 每个 app 的注册列表创建一次，冷路径 hook 可靠）
            val rlCls = findClass(RECEIVER_LIST_CLASS, classLoader)
            val rlCtor = rlCls?.declaredConstructors?.firstOrNull()
            if (rlCtor != null) {
                module.hook(rlCtor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("$ID.receiverList")
                    .intercept { chain ->
                        // 必须先 proceed 再扫字段：构造器入口 hook 时 receiver / app 字段
                        // 还没赋值（全是 null），入口扫描建出来的映射表永远是空的
                        // （真机实锤：map=0 贯穿全部历史日志，SCREEN_OFF 从未被拦过）。
                        chain.proceed()
                        runCatching { mapReceiverList(chain.thisObject) }
                    }
                hooks++
            }
            if (hooks == 0) {
                module.log(Log.WARN, TAG, "BCAST_RESOLVE_INCOMPLETE no hooks installed probe=[${probe(classLoader)}]")
                return false
            }
            module.log(
                Log.INFO, TAG,
                "BCAST_INSTALLED hooks=$hooks perform=${performM != null} deliver=${deliverM != null} " +
                    "receiverList=${rlCtor != null} atms=${atmGetServiceM != null}/${atmGetTasksM != null} " +
                    "probe=[${probe(classLoader)}]",
            )
            true
        }.getOrElse {
            module.log(Log.WARN, TAG, "BCAST_INSTALL_FAILED", it)
            false
        }
    }

    /** ReceiverList 每次注册接收者都会构造（高频路径）：字段/方法解析结果按类缓存一次。 */
    private val rlScanCache = ConcurrentHashMap<Class<*>, RlScan>()

    /** [ReceiverList] 的关键字段与方法（按声明类型解析，解析成本只付一次）。 */
    private class RlScan(val receiver: Field?, val app: Field?, val appInfoM: Method?)

    /** 按声明类型定位 ReceiverList.receiver / .app 与 ProcessRecord.getApplicationInfo()。 */
    private fun resolveRlScan(cls: Class<*>): RlScan {
        var receiver: Field? = null
        var app: Field? = null
        for (f in cls.declaredFields) {
            val tn = f.type.name
            if (receiver == null && tn.startsWith("android.content.IIntentReceiver")) {
                runCatching { f.isAccessible = true }
                receiver = f
            }
            if (app == null && tn == PROCESS_RECORD_CLASS) {
                runCatching { f.isAccessible = true }
                app = f
            }
        }
        val appInfoM = app?.let {
            runCatching { it.type.getMethod("getApplicationInfo").apply { isAccessible = true } }.getOrNull()
        }
        return RlScan(receiver, app, appInfoM)
    }

    /** ReceiverList 解析：IIntentReceiver 代理 → ProcessRecord 包名（反射解析结果已缓存）。 */
    private fun mapReceiverList(list: Any?) {
        if (list == null) return
        val scan = rlScanCache.computeIfAbsent(list.javaClass, ::resolveRlScan)
        val app = scan.app ?: return
        val key = scan.receiver?.let { f -> runCatching { f.get(list) }.getOrNull() } ?: return
        val pkg = scan.appInfoM?.let { m ->
            runCatching {
                (m.invoke(app.get(list)) as? android.content.pm.ApplicationInfo)?.packageName
            }.getOrNull()
        } ?: return
        threadPkgMap[key] = pkg
    }

    /** true = 吞掉本次投递；false = 原生继续。 */
    private fun shouldBlock(args: List<Any?>, thisObj: Any?): Boolean {
        val intentIdx = args.indexOfFirst { it is Intent }
        if (intentIdx < 0) return false
        val intent = args[intentIdx] as Intent
        // 接收者代理取值：`scheduleRegisteredReceiver` 的 args[0] 是 IIntentReceiver 代理；
        // `performReceive` 的 thisObject 才是。两路统一「先扫 args，再退回 thisObject」；
        // 下标循环零分配（此方法每条广播投递都会走，v1.0.1 把 drop/filterIsInstance 去掉）。
        var key: Any? = null
        for (a in args) {
            if (a != null && threadPkgMap.containsKey(a)) {
                key = a
                break
            }
        }
        if (key == null) key = thisObj?.takeIf { threadPkgMap.containsKey(it) }
        val pkg = key?.let { threadPkgMap[it] }
        // 入口诊断（节流 60s）：证明 hook 活着 + 投递目标识别情况。system_server 里每 2s
        // 一条全量广播日志太吵（v1.0.1 起 60s），SCREEN_OFF 事件日志（BCAST_SEEN/SUPPRESS）
        // 保持 2s 节流不动。
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastSeenLogAt > 60000) {
            lastSeenLogAt = now
            Log.i(
                TAG, "BCAST_RAW action=${intent.action} pkg=$pkg map=${threadPkgMap.size}",
            )
        }
        if (intent.action != ACTION_SCREEN_OFF) return false
        // 时钟的 SCREEN_OFF 必须原样投递：不吞广播，也不把它当成「锁屏续播」的小窗应用。
        if (FreeformExclusions.isBlocked(pkg)) return false
        val want = freeformPkgs()
        // SCREEN_OFF 投递时记录识别结果与 freeform 名单
        if (now - lastPkgLogAt > 2000) {
            lastPkgLogAt = now
            Log.i(TAG, "BCAST_SEEN pkg=$pkg want=$want fail=$freeformFailMsg")
        }
        if (pkg == null || pkg !in want) return false
        // 有序广播不拦（断链会卡队列）；只取 Intent 之后的第一个 Boolean（即 ordered），
        // 旧实现「任一 Boolean 为真即放行」会把 assumeDelivered 等后续布尔位误当 ordered。
        var ordered = false
        var i = intentIdx + 1
        while (i < args.size) {
            val v = args[i]
            if (v is Boolean) {
                ordered = v
                break
            }
            i++
        }
        if (ordered) return false
        if (now - lastSuppressLogAt > 2000) {
            lastSuppressLogAt = now
            Log.i(TAG, "BCAST_SUPPRESS pkg=$pkg")
        }
        return true
    }

    private fun resolveAtms() {
        val cl = BroadcastSuppressor::class.java.classLoader ?: return
        atmGetServiceM = findClass("android.app.ActivityTaskManager", cl)?.let { findMethodByName(it, "getService") }
        atmGetTasksM = atmGetServiceM?.let {
            findClass("android.app.IActivityTaskManager", cl)?.let { iface -> findGetTasks(iface) }
        }
    }

    /**
     * 当前 freeform（窗口模式 5）任务的包名。投递瞬间自查 ATMS，缓存 1s（SCREEN_OFF 分发
     * 是一轮密集调用，1s 内共享一次查询）。
     */
    private fun freeformPkgs(): Set<String> {
        val now = android.os.SystemClock.uptimeMillis()
        freeformCache.takeIf { it.isNotEmpty() && now - freeformCacheAt < 1000 }?.let { return it }
        val fresh = runCatching {
            val svc = atmGetServiceM?.invoke(null) ?: error("atmService=null")
            // ROM 证实签名 getTasks(int maxNum, boolean filterOnlyVisibleRecents,
            // boolean keepIntentExtra, int displayId)（Stub Proxy 字节码：int/b/b/int）
            val tasks = atmGetTasksM?.invoke(svc, 8, false, false, 0) as? List<*>
                ?: error("getTasks=null")
            tasks.mapNotNull { t ->
                if (t == null) return@mapNotNull null
                val wm = intField(t, "windowingMode")
                if (wm != WINDOWING_MODE_FREEFORM) return@mapNotNull null
                componentNameField(t)?.packageName
            }.filterNotNull().toSet()
        }.getOrElse {
            freeformFailMsg = "${it.javaClass.simpleName}: ${it.message?.take(100)}"
            emptySet()
        }
        // SCREEN_OFF 是一轮密集投递：首轮若恰好查空（调度竞态/任务列表瞬时快照），
        // 空结果绝不能按满 1s 缓存——否则同一轮里抖音的投递也拿到空名单被放行，
        // 表现为「锁屏续播有概率失效」。空名单只缓存 150ms（近似不缓存），非空才满 1s。
        freeformCache = fresh
        freeformCacheAt = now
        if (fresh.isEmpty()) freeformCacheAt = now - 850
        return fresh
    }

    /** 按名字读 Int 字段（TaskInfo.windowingMode）。 */
    private fun intField(obj: Any, name: String): Int? =
        fieldOf(obj.javaClass, name)?.let { runCatching { it.getInt(obj) }.getOrNull() }

    /** TaskInfo 的 topActivity / realActivity（ComponentName），按优先级取第一个非空。 */
    private fun componentNameField(obj: Any): android.content.ComponentName? {
        for (name in listOf("topActivity", "realActivity")) {
            val f = fieldOf(obj.javaClass, name) ?: continue
            runCatching { return f.get(obj) as? android.content.ComponentName }
        }
        return null
    }

    /** 类名+字段名 为键的字段缓存（TaskInfo 等结构体字段固定，缓存解析结果）。 */
    private fun fieldOf(cls: Class<*>, name: String): Field? =
        tiFields.computeIfAbsent("${cls.name}#$name") {
            var cur: Class<*>? = cls
            var found: Field? = null
            while (cur != null && found == null) {
                found = runCatching {
                    val f = cur.getDeclaredField(name)
                    f.isAccessible = true
                    f
                }.getOrNull()
                if (found == null) cur = cur.superclass
            }
            found
        }

    /** ROM 证实的 getTasks(int, boolean, boolean, int)（Stub Proxy 字节码验证的 4 参签名）。 */
    private fun findGetTasks(iface: Class<*>): Method? {
        var c: Class<*>? = iface
        while (c != null) {
            for (m in runCatching { c.declaredMethods }.getOrElse { emptyArray() }) {
                if (m.name != "getTasks" || m.parameterTypes.size != 4) continue
                val p = m.parameterTypes
                if (p[0] == Int::class.javaPrimitiveType && p[1] == Boolean::class.javaPrimitiveType &&
                    p[2] == Boolean::class.javaPrimitiveType && p[3] == Int::class.javaPrimitiveType
                ) {
                    m.isAccessible = true
                    return m
                }
            }
            c = c.superclass
        }
        return null
    }

    /** 按名字找方法（目标方法带参，无法用 getDeclaredMethod 的无参形式定位）。 */
    private fun findMethodByName(cls: Class<*>, name: String): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            for (m in runCatching { c.declaredMethods }.getOrElse { emptyArray() }) {
                if (m.name == name) {
                    m.isAccessible = true
                    return m
                }
            }
            c = c.superclass
        }
        return null
    }

    /**
     * 多候选 loader 解析（第六版根因修复）。
     *
     * 旧实现在 `loader == null` 时直接返回 null，而 system_server 下 LSPosed 传入的
     * `param.classLoader` 常为 null（同模块 [FreeformSleepPauseSkipper] 的实证）→ 三个目标类
     * 全部解析失败 → `hooks == 0` → 抑制层从未生效。改为依次尝试全部候选 loader，最后用
     * 默认 loader（`Class.forName(name)`）兜底。
     */
    private fun findClass(name: String, loader: ClassLoader?): Class<*>? {
        for (cl in loaderCandidates(loader)) {
            runCatching { Class.forName(name, false, cl) as Class<*> }.getOrNull()?.let { return it }
        }
        return runCatching { Class.forName(name) as Class<*> }.getOrNull()
    }

    /** 解析候选 loader：入参 loader + ActivityThread 派生框架 loader + 常见默认 loader。 */
    private fun loaderCandidates(loader: ClassLoader?): List<ClassLoader> = listOfNotNull(
        loader,
        systemServerLoader(),
        BroadcastSuppressor::class.java.classLoader,
        android.util.Log::class.java.classLoader,
        ClassLoader.getSystemClassLoader(),
    ).distinct()

    /**
     * system_server 的框架 loader：`com.android.server.*`（services.jar）只能从运行中的
     * `ActivityThread.getSystemContext().classLoader` 派生，否则解析不到。
     */
    private fun systemServerLoader(): ClassLoader? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = activityThread.getMethod("currentActivityThread").invoke(null)
            ?: return@runCatching null
        val context = activityThread.getMethod("getSystemContext").invoke(current) as? android.content.Context
        context?.classLoader
    }.getOrNull()

    /**
     * 安装诊断：列出各候选 loader 能否装载三个目标类（真机日志可直接定位 system_server 里的
     * 框架 loader 归属，避免再次出现「静默 hooks==0」）。
     */
    private fun probe(loader: ClassLoader?): String =
        "in=${loader?.javaClass?.name} sys=${systemServerLoader()?.javaClass?.name} " +
            "deliver=${findClass(PROXY_CLASS, loader) != null} " +
            "recv=${findClass(RECEIVER_PROXY_CLASS, loader) != null} " +
            "list=${findClass(RECEIVER_LIST_CLASS, loader) != null}"
}
