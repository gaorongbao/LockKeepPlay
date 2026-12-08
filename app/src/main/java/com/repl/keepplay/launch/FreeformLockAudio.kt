package com.repl.keepplay.launch

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent

/**
 * 锁屏小窗续播。屏幕一灭，锁屏策略让小窗 app 的 activity 失去可见性，app 自己暂停播放
 * （真机采样：抖音锁屏瞬间 AudioPlaybackConfiguration 变 paused）。
 *
 * ## 根因（真机 dumpsys media_session 证实）— 为什么第一版 play() 无效
 *
 * 抖音的 `FeedPlayerSession` 注册后**常驻但非活跃**（setActive(false)），暂停后
 * `getActiveSessions` 根本不返回它 —— 上一版在锁屏 +1.5s 查活跃会话必得空集
 * （LOCK_AUDIO_SEES sessions=[]），play() 从来没有投递目标。但同一时刻 dumpsys 显示：
 * `Media button session is com.ss.android.ugc.aweme/FeedPlayerSession/16,
 * state=STOPPED(1), actions=566` —— 会话活着、占着系统媒体按钮路由、声明支持
 * ACTION_PLAY/ACTION_PLAY_PAUSE，只是不在活跃名单里。
 *
 * ## 修复：三层通道（都持系统权限，非 MIUI 专属 API，无需降级分支）
 *
 * 1. **活跃期缓存的控制器**：播放期间经 OnActiveSessionsChangedListener 缓存目标 app 的
 *    MediaController。会话失活（≠销毁）后 token 依然有效，play() 直达它的 onPlay 回调 ——
 *    最精准的通道。
 * 2. **活跃会话 play()**：音乐类 app 暂停后会话仍活跃，照样直发（修掉原版把
 *    STATE_STOPPED 错记成 7 的常量 bug：PlaybackState.STATE_STOPPED=1，7 是 STATE_ERROR）。
 * 3. ~~系统媒体按键~~（**已移除，勿再加回**）：`dispatchMediaKeyEvent` 的路由目标是「最近播放过
 *    的会话」，不认小窗名单。真机日志实证：want=[微信] 时一次 PLAY 把**没有小窗的网易云**
 *    拉起来播了。路由目标无法确认就不发；仅剩 +5.5s 重试里的一发 PLAY_PAUSE，且只允许在
 *    本轮直发成功过（此刻刚播过，路由必然指向它）时使用。
 *
 * 每轮下发后 2s 做轨道层验证（uid 归属播放器，看目标包是否有 STARTED 轨道），失败则重试。
 * 只续播「正开着小窗的 app」：没开小窗的 app 不碰；开着小窗的也只续「锁屏刚造成的暂停」——
 * 按 PlaybackState 的 updateTime 判暂停新旧（见 [isLockPaused]），灭屏前就手动暂停的不碰，
 * 连暂停时间都读不到的也不碰（宁欠勿违）。
 *
 * ## 第 4 层：解锁视频刷新（UNLOCK_NUDGE，2026-12-08）
 *
 * 真机复现「贴边锁屏一段时间后回来有声音、画面冻结」抓到的证据链：锁屏全程音频
 * STARTED、解码器 30fps 持续产帧（BufferQueueCore VideoFrameStats 在锁屏后期照样
 * enqueued=60/2s），但解锁后画面停在旧帧。机理：锁屏时 ROM 隐藏 freeform 窗口
 * （FREEFORM_SLEEP_PROBE reason=makeInvisible），第 1 层把伴随的 pause 拦掉让 activity
 * 保持 RESUMED —— 这是续播的前提；但窗口隐藏对应用意味着 SurfaceView 的 surface 失效
 * （与生命周期无关的独立回调），播放器的视频输出链路就此脱接，音频轨独立继续。解锁时
 * surface 重建，正常流程 surface 重建总伴随 pause→resume 配对、app 按「回到前台」刷新
 * 视频，而生命周期被拦住从没离开过前台 —— 没有任何一方触发视频重建。
 *
 * 处理：解锁完成后（USER_PRESENTED + 延时）对小窗名单里**音频全程没停**的会话
 * （灭屏时 PLAYING 且此刻仍 PLAYING —— 正是视频冻结易发的那条路径）直发一对
 * pause→play（间隔 300ms），强制播放器重建视频管线。等价于用户手动点一下暂停再播放，
 * 直播会拉回实时画面。三个约束：
 * - 只发会话命令（transportControls），不走系统媒体按键 —— 路由只到目标会话本身，
 *   不会复现通道 3「拉起名单外 app」的事故；
 * - 音频中途停过的不补刀（那是普通暂停，第 1~3 层的 play() 已完整恢复，画面随 play
 *   一起回来）；
 * - 锁屏不足 [MIN_LOCK_MS] 的短暂亮灭屏不触发（用户大概率还盯着画面，不需要打扰）。
 *
 * 本类从 MeiWindow 解耦为独立模块「锁屏续播」（KeepPlay）时原样搬入：原版的
 * `RemotePrefs.lockAudioResume` 总开关已移除 —— 独立模块专为这一件事存在，无常开开关，
 * 想关就在 LSPosed 里停用本模块。
 */
class FreeformLockAudio(
    private val context: Context,
    private val windowPackages: () -> List<String>,
    private val refreshWindows: () -> Unit,
    private val logger: (Int, String, Throwable?) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var listenerRegistered = false

    /**
     * 这一轮灭屏的时刻（elapsedRealtime，0 = 还没收到过 SCREEN_OFF）。
     *
     * [isLockPaused] 拿它当参照点判断"这次暂停是不是灭屏造成的" —— 比"暂停了多久"可靠：
     * 后者会把用户手动暂停后很快锁屏的情况误判成锁屏暂停。
     */
    @Volatile
    private var screenOffAt = 0L

    // ------------------------------------------------- 通道 1：播放期缓存的会话控制器

    /** pkg → 最近一次见到活跃时的控制器；失活会话的 token 依然可下发 play()。 */
    private val cachedControllers = HashMap<String, MediaController>()

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        // 只做缓存更新：活跃列表是"播放期"抓 token 的唯一窗口，暂停/锁屏后它就不来了。
        val list = controllers ?: emptyList()
        for (c in list) {
            val pkg = c.packageName ?: continue
            cachedControllers[pkg] = c
        }
        logger(Log.INFO, "LOCK_AUDIO_CACHE " + list.joinToString { "${it.packageName}:${it.playbackState?.state ?: -1}" }, null)
    }

    // ------------------------------------------------- SCREEN_OFF 触发

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // 记下灭屏时刻：续播判据以它为参照点，而不是以"检查时刻"倒推年龄（见 [isLockPaused]）。
                    screenOffAt = android.os.SystemClock.elapsedRealtime()
                    // t=0 抢查一次：锁屏动画初期任务可能还在列表里，抢到就更新最后已知缓存。
                    mainHandler.post { refreshWindows() }
                    mainHandler.postDelayed({ resumeMiniWindows("SCREEN_OFF") }, RESUME_DELAY_MS)
                }
                Intent.ACTION_USER_PRESENT -> {
                    // 解锁完成：小窗 surface 已重建、窗口重新可见。此时若小窗 app 的音频全程
                    // 没停（灭屏时在播、此刻还在播），视频输出链路大概率已脱接（见类文档第 4 层）
                    // —— 延后一拍发 pause→play 强制它重建。延时给窗口 relayout / surface 重建
                    // 留时间，也避免和第 3 层的锁屏续播时间线（+5.5s 重试）重叠。
                    mainHandler.postDelayed({ nudgePlayingAfterUnlock() }, UNLOCK_NUDGE_DELAY_MS)
                }
            }
        }
    }

    // ------------------------------------------------- 续播主流程

    private fun resumeMiniWindows(reason: String) {
        val want = runCatching { windowPackages().toHashSet() }.getOrElse { emptySet() }
        if (want.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        var resumed = 0
        // 本轮确认「因锁屏刚暂停」并已下发 play() 的包 → 当时拿到的那条控制器。
        // 两个用途：+5.5s 的重试只对它们；通道 2 对同一个包不再重复下发。
        val candidates = HashMap<String, MediaController>()

        // 通道 1：缓存的控制器（含已失活但未销毁的会话）。
        for (pkg in want) {
            val ctrl = cachedControllers[pkg] ?: continue
            val state = runCatching { ctrl.playbackState?.state }.getOrDefault(-1) ?: -1
            // 播放中的不动；只有「锁屏刚造成的暂停」才续播（见 [isLockPaused]）。
            if (!isLockPaused(ctrl, state, now)) {
                if (state == PlaybackState.STATE_STOPPED || state == PlaybackState.STATE_PAUSED) {
                    logSkipManual(pkg, state, ctrl, now)
                }
                continue
            }
            candidates[pkg] = ctrl
            val ok = runCatching { ctrl.transportControls.play() }.isSuccess
            logger(Log.INFO, "LOCK_AUDIO_CACHE_PLAY pkg=$pkg state=$state ok=$ok", null)
            if (ok) resumed++
        }

        // 通道 2：活跃会话（音乐类 app 暂停后会话仍活跃，走直发）。
        runCatching {
            val msm = context.getSystemService(MediaSessionManager::class.java)
                ?: return logger(Log.WARN, "LOCK_AUDIO_NO_MSM", null)
            val sessions = msm.getActiveSessions(null as ComponentName?)
            logger(Log.INFO, "LOCK_AUDIO_SEES sessions=[${sessions.joinToString { "${it.packageName}:${it.playbackState?.state ?: -1}" }}] want=$want", null)
            for (ctrl in sessions) {
                ctrl.packageName?.let { cachedControllers[it] = ctrl } // 监听器失效时的兜底种子
                val pkg = ctrl.packageName ?: continue
                if (pkg !in want) continue
                // 通道 1 已经给这个包下发过了（同一个会话的两种拿法）—— 别再 play() 一次：
                // 真机日志里同一轮 CACHE_PLAY + LOCK_AUDIO 成对出现，resumed 也被记成 2。
                if (pkg in candidates) continue
                val state = ctrl.playbackState?.state ?: -1
                if (!isLockPaused(ctrl, state, now)) {
                    if (state == PlaybackState.STATE_STOPPED || state == PlaybackState.STATE_PAUSED) {
                        logSkipManual(pkg, state, ctrl, now)
                    }
                    continue
                }
                candidates[pkg] = ctrl
                val ok = runCatching { ctrl.transportControls.play() }.isSuccess
                if (ok) resumed++
                logger(Log.INFO, "LOCK_AUDIO pkg=$pkg state=$state ok=$ok", null)
            }

            // 通道 3（已移除，勿再加回）：系统媒体按键 —— 路由目标是「最近播放过的会话」，不认人
            // 也不认小窗名单。真机日志实证：want=[微信]（它没有媒体会话）时一次 PLAY 把**没有
            // 小窗的网易云**拉起来播了（00:00:36 MEDIAKEY PLAY → 网易云轨道 STARTED），+5.5s
            // 的补刀还会再按一次来回拉扯。路由目标无法确认就不发 —— 「只续播开着小窗的 app」
            // 是本功能的契约，宁欠勿违。
        }.onFailure { logger(Log.WARN, "LOCK_AUDIO_FAILED reason=$reason", it) }

        // 验证 + 重试：2s 后看目标包有没有 STARTED 轨道；没有就只对本轮确认过的候选在 +5.5s
        // 再试一轮（有的 app 只认切换键）。先补发候选的 play()，再补一发 PLAY_PAUSE ——
        // 此刻刚直接播过（resumed 只计通道 1/2 的直发），媒体按键的路由必然指向刚播过的
        // 小窗 app，不会打到名单外去（通道 3 的教训，见上方注释）。
        mainHandler.postDelayed({ verifyTracks(reason, 1) }, VERIFY_DELAY_MS)
        mainHandler.postDelayed({
            if (resumed > 0 && !anyWantedPlaying()) {
                // 补发候选（用当轮确认时拿到的那条控制器，而不是再查一次缓存）。
                for (ctrl in candidates.values) runCatching { ctrl.transportControls.play() }
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "PLAY_PAUSE_RETRY")
            }
            mainHandler.postDelayed({ verifyTracks(reason, 2) }, VERIFY_DELAY_MS)
        }, RETRY_DELAY_MS)

        if (resumed > 0) logger(Log.INFO, "LOCK_AUDIO_DISPATCHED reason=$reason n=$resumed", null)
    }

    // ------------------------------------------------- 第 4 层：解锁视频刷新

    /** 是否已有一次 nudge 在执行（USER_PRESENTED 可能连发，防止 pause/play 交错）。 */
    @Volatile
    private var nudgeInFlight = false

    /**
     * 解锁后对小窗里「音频全程没停」的会话发 pause→play，强制重建视频管线（机理见类文档第 4 层）。
     *
     * 门槛（三条全过才发）：
     * 1. 本轮锁屏时长 ≥ [MIN_LOCK_MS] —— 短暂亮灭屏不需要、也不该打扰；
     * 2. 小窗名单非空；
     * 3. 会话此刻 PLAYING（音频没断过 = 第 1~3 层全程没插手 = 视频脱接的易发路径）。
     *    中途停过又被续播的（此刻 PAUSED 或刚由 play() 拉起）不碰。
     */
    private fun nudgePlayingAfterUnlock() {
        val off = screenOffAt
        val now = android.os.SystemClock.elapsedRealtime()
        if (off <= 0L || now - off < MIN_LOCK_MS) return
        val want = runCatching { windowPackages().toHashSet() }.getOrElse { emptySet() }
        if (want.isEmpty()) return
        if (nudgeInFlight) return
        runCatching {
            val msm = context.getSystemService(MediaSessionManager::class.java) ?: return
            // 现查活跃会话而非只用缓存：会话在播放中必然活跃，且直发只针对"正在播"的这条，
            // 不会碰到同 app 其它（非活跃/停止）的会话。
            val targets = msm.getActiveSessions(null as ComponentName?).filter {
                it.packageName in want &&
                    (it.playbackState?.state ?: -1) == PlaybackState.STATE_PLAYING
            }
            if (targets.isEmpty()) return
            nudgeInFlight = true
            val states = targets.joinToString { "${it.packageName}:${it.playbackState?.state}" }
            // 先全量 pause（并发 pause 幂等），统一延后 play，避免交错。
            for (ctrl in targets) runCatching { ctrl.transportControls.pause() }
            logger(Log.INFO, "UNLOCK_NUDGE paused=[$states]", null)
            mainHandler.postDelayed({
                for (ctrl in targets) {
                    val ok = runCatching { ctrl.transportControls.play() }.isSuccess
                    logger(Log.INFO, "UNLOCK_NUDGE played pkg=${ctrl.packageName} ok=$ok", null)
                }
                nudgeInFlight = false
                mainHandler.postDelayed({ verifyTracks("UNLOCK_NUDGE", 1) }, VERIFY_DELAY_MS)
            }, NUDGE_GAP_MS)
        }.onFailure {
            nudgeInFlight = false
            logger(Log.WARN, "UNLOCK_NUDGE_FAILED", it)
        }
    }

    /**
     * 这条会话的暂停是不是「灭屏造成的」，该不该替它续播。
     *
     * `PlaybackState.getLastPositionUpdateTime()` 是最后一次状态变化的 elapsedRealtime。锁屏链路里
     * app 是失去可见性后**立刻**自停的（真机采样：抖音在灭屏前 ~200ms），所以"是不是锁屏造成的"
     * 应该拿**暂停时刻和灭屏时刻**比，而不是拿"暂停了多久"比。
     *
     * 旧实现是 `age in 0..PAUSE_RECENCY_MS(4s)`，age 按检查时刻（灭屏 +1.5s）算：用户手动暂停后
     * 2.5 秒按电源键，age 正好 4.0s，落进窗口被判成"锁屏暂停"而**擅自把播放拉起来** —— 与这里
     * 「宁欠勿违」的契约正好相反（注释当时写的"手动暂停绝不会"并不成立）。
     *
     * 现在的窗口是 [PAUSE_BEFORE_SCREEN_OFF_MS]..[PAUSE_AFTER_SCREEN_OFF_MS] 相对灭屏时刻：
     * 手动暂停只要早于灭屏 0.8 秒以上就绝不命中。
     *
     * 时间**读不到**（状态里没有 updateTime、读取抛异常）一律判**不续播**：与本功能「宁欠勿违」的
     * 契约一致 —— 欠一次续播没关系，违抗用户的暂停不行（通道 3 被整个移除也是同一条理由）。
     */
    private fun isLockPaused(ctrl: MediaController, state: Int, now: Long): Boolean {
        if (state != PlaybackState.STATE_PAUSED && state != PlaybackState.STATE_STOPPED) return false
        val at = pauseAtMs(ctrl)
        if (at <= 0L) return false
        val ref = if (screenOffAt > 0L) screenOffAt else now
        return at in (ref - PAUSE_BEFORE_SCREEN_OFF_MS)..(ref + PAUSE_AFTER_SCREEN_OFF_MS)
    }

    /**
     * 暂停发生的那一刻（elapsedRealtime）；没带时间戳或读取失败返回 -1（「不知道」），
     * 调用方一律按不续播处理。
     */
    private fun pauseAtMs(ctrl: MediaController): Long = runCatching {
        val at = ctrl.playbackState?.lastPositionUpdateTime ?: 0L
        if (at <= 0L) -1L else at
    }.getOrDefault(-1L)

    /** 暂停距 [now] 多少毫秒（只用于日志）。 */
    private fun pauseAgeMs(ctrl: MediaController, now: Long): Long =
        pauseAtMs(ctrl).let { if (it <= 0L) -1L else now - it }

    /** 手动暂停的跳过记录：暂停新旧一变就打一行（每轮灭屏每会话最多一条）。 */
    private fun logSkipManual(pkg: String, state: Int, ctrl: MediaController, now: Long) {
        val age = pauseAgeMs(ctrl, now)
        val line = "$pkg|$state|$age"
        if (line == lastSkipLine) return
        lastSkipLine = line
        logger(Log.INFO, "LOCK_AUDIO_SKIP_MANUAL pkg=$pkg state=$state pausedAgoMs=$age", null)
    }

    @Volatile
    private var lastSkipLine: String? = null

    /**
     * 注入媒体按键（DOWN+UP 成对）。AudioManager.dispatchMediaKeyEvent 是公开 API，
     * systemui 进程直达 MediaSessionService 的路由逻辑（耳机续播同款）。
     */
    private fun dispatchMediaKey(code: Int, tag: String): Boolean {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        val down = KeyEvent(KeyEvent.ACTION_DOWN, code)
        val up = KeyEvent(KeyEvent.ACTION_UP, code)
        val ok = runCatching {
            am.dispatchMediaKeyEvent(down)
            am.dispatchMediaKeyEvent(up)
            true
        }.getOrElse { false }
        logger(Log.INFO, "LOCK_AUDIO_MEDIAKEY $tag code=$code ok=$ok", null)
        return ok
    }

    // ------------------------------------------------- 轨道层验证（uid 归属，勿信包名反射）

    /** AudioPlaybackConfiguration → 包名（getClientUid → getNameForUid，与 ROM getPkgName 同款）。 */
    private val clientUidM = runCatching {
        AudioPlaybackConfiguration::class.java.getMethod("getClientUid")
    }.getOrNull()

    /** getPlayerState 是 @hide，公开 SDK 只能反射。 */
    private val playerStateM = runCatching {
        AudioPlaybackConfiguration::class.java.getMethod("getPlayerState")
    }.getOrNull()

    private fun pkgOf(cfg: AudioPlaybackConfiguration): String? {
        val uid = clientUidM?.let { runCatching { it.invoke(cfg) as? Int }.getOrNull() } ?: return null
        if (uid < 10000) return null
        return runCatching { context.packageManager.getNameForUid(uid) }.getOrNull()
    }

    /**
     * 当前活跃播放器快照：pkg:state 列表 + 目标包里有没有 STARTED 轨道。
     *
     * 注意常量来自 `AudioPlaybackConfiguration.getPlayerState()`（[playerStateM]），**不是**
     * `MediaSession` 的 `PlaybackState`：这里的 `PLAYER_STATE_STARTED = 2`、`PAUSED = 3`。
     * 写成 3 会把"暂停"当成"在播"——续播成功后这一项恒为 false，反触发 PLAY_PAUSE 重试把刚
     * 续播的又暂停回去（这正是本功能要解决的问题）。
     */
    private fun trackSnapshot(want: Set<String>): Pair<String, Boolean> {
        val am = context.getSystemService(AudioManager::class.java) ?: return "no-am" to false
        val cfgs = runCatching { am.activePlaybackConfigurations }.getOrElse { emptyList() }
        var wanted = false
        val desc = cfgs.joinToString { cfg ->
            val pkg = pkgOf(cfg) ?: "?"
            val st = playerStateM?.let { runCatching { it.invoke(cfg) as? Int }.getOrNull() } ?: -1
            // AudioPlaybackConfiguration.getPlayerState(): PLAYER_STATE_STARTED = 2、PAUSED = 3
            //（不是 PlaybackState 的 PLAYING=3，见方法 KDoc）。仅在目标包真的在播放时置位。
            if (pkg in want && st == 2) wanted = true
            "$pkg:$st"
        }
        return desc to wanted
    }

    private fun anyWantedPlaying(): Boolean {
        val want = runCatching { windowPackages().toHashSet() }.getOrElse { emptySet() }
        if (want.isEmpty()) return true // 名单空了（小窗已关）就别再补刀
        return trackSnapshot(want).second
    }

    private fun verifyTracks(reason: String, round: Int) {
        val want = runCatching { windowPackages().toHashSet() }.getOrElse { emptySet() }
        if (want.isEmpty()) return
        val (desc, playing) = trackSnapshot(want)
        logger(
            if (playing) Log.INFO else Log.WARN,
            "LOCK_AUDIO_VERIFY r$round playing=$playing players=[$desc]",
            null,
        )
    }

    // ------------------------------------------------- 生命周期

    fun start() {
        if (registered) return
        runCatching {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                },
            )
            registered = true
            logger(Log.INFO, "LOCK_AUDIO_STARTED", null)
        }.onFailure { logger(Log.WARN, "LOCK_AUDIO_REG_FAILED", it) }
        // 播放期抓 token 的窗口：会话活跃名单一变就更新缓存（锁屏后就抓不到了）。
        runCatching {
            val msm = context.getSystemService(MediaSessionManager::class.java)
            // 监听器只在"变化"时回调 —— 注册瞬间的存量活跃会话用一次扫描补进缓存，
            // 否则模块启动前就在播的会话（SystemUI 重启场景）永远进不了通道 1。
            msm?.getActiveSessions(null as ComponentName?)?.forEach { c ->
                c.packageName?.let { cachedControllers[it] = c }
            }
            try {
                msm?.addOnActiveSessionsChangedListener(sessionsListener, null as ComponentName?)
            } catch (first: Exception) {
                // 部分 ROM 对双参签名不认（要显式 Handler/全用户），换签名重试一次。
                logger(Log.WARN, "LOCK_AUDIO_LISTENER_REG_RETRY after=$first", null)
                msm?.addOnActiveSessionsChangedListener(sessionsListener, null as ComponentName?,
                    android.os.Handler(Looper.getMainLooper()))
            }
            listenerRegistered = true
        }.onFailure { logger(Log.WARN, "LOCK_AUDIO_LISTENER_REG_FAILED", it) }
    }

    fun dispose() {
        mainHandler.removeCallbacksAndMessages(null)
        if (registered) runCatching { context.unregisterReceiver(receiver) }
        registered = false
        if (listenerRegistered) runCatching {
            context.getSystemService(MediaSessionManager::class.java)
                ?.removeOnActiveSessionsChangedListener(sessionsListener)
        }
        listenerRegistered = false
        cachedControllers.clear()
    }

    private companion object {
        /** 锁屏后等 app 侧暂停链走完（ExoPlayer pause → 播放器 state 变更），再下发。 */
        const val RESUME_DELAY_MS = 1500L

        /** 下发后等播放器起来再验轨道。 */
        const val VERIFY_DELAY_MS = 2000L

        /** 距 SCREEN_OFF 5.5s：首轮没起来，用 PLAY_PAUSE 补一轮。 */
        const val RETRY_DELAY_MS = 5500L

        /**
         * 锁屏造成的暂停发生在灭屏**之前**：app 失去可见性后立刻自停（真机采样约 200ms）。
         * 往前留 800ms 盖住机型差异，再早的暂停就一律当成用户自己按的。
         *
         * 旧实现用的是「暂停距今 ≤4s」，那个判界实际上没能排除「先手动暂停、四秒内锁屏」——
         * 检查时刻是灭屏 +1.5s，用户暂停后 2.5s 锁屏时 age 正好 4.0s，命中。见 [isLockPaused]。
         */
        const val PAUSE_BEFORE_SCREEN_OFF_MS = 800L

        /** 灭屏之后才自停的（有的 app 慢一拍）：检查时刻（灭屏 +[RESUME_DELAY_MS]）再留 500ms。 */
        const val PAUSE_AFTER_SCREEN_OFF_MS = RESUME_DELAY_MS + 500L

        /**
         * 解锁后等窗口 relayout / surface 重建稳定，再发视频刷新（pause→play）。
         * 太早：app 还没拿到新 surface，pause/play 落空；太晚：用户盯着冻结画面干等。
         */
        const val UNLOCK_NUDGE_DELAY_MS = 1000L

        /** pause 与 play 的间隔：给播放器走完「停流→释放输出」的时间，300ms 够抖音停流。 */
        const val NUDGE_GAP_MS = 300L

        /**
         * 锁屏不足 10s 的短暂亮灭屏不触发视频刷新：画面大概率没脱接（短视频/直播的播放器
         * 还撑得住），而每次解锁都打断 0.3s 音频太吵。
         */
        const val MIN_LOCK_MS = 10_000L
    }
}
