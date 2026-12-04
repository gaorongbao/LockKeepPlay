package com.repl.keepplay.lightopen

/**
 * 绝不能被本模块转成小窗的应用 —— 所有小窗化链路共用的单一判定。
 *
 * ## 为什么整包排除 com.android.deskclock
 *
 * 2026-11-11 真机取证：闹钟一响就同秒自动「稍后提醒」，8 次跨重启复现。
 * 模块把 `com.android.deskclock.alarm.alert.AlarmAlertFullScreenActivity` 当成普通
 * Activity 套上 freeform bounds + 0.75 缩放（日志 `CENTERED_BOUNDS`），使
 * `Configuration.screenWidthDp` 从全屏 400dp 降到约 300dp。
 *
 * 反编译时钟 `classes.dex` 确认 `AlarmAlertFullScreenActivity.onConfigurationChanged()`：
 * ```
 * lock_screen_after_fold_screen == 1        // 未设置时 getInt 默认 1
 *   && cfg.screenWidthDp < mScreenWidthDp   // 小窗化后命中
 *   && cfg.screenWidthDp < 600              // 本机全屏就只有 400dp，本来就命中
 *   && mAlarm != null
 *   → snoozeOrDismissAlarmByKey()           // 复用「物理键」分支
 * ```
 * 于是打出 `"snooze with physical key pressed, snoozedByService: "`（**不需要任何真实
 * 按键**），随即 snooze + `AlarmHelper.notifyToFinishAlertUI()` 把全屏界面收成 STOPPED。
 * 与勿扰、铃音、AlarmManager、焦点通知 / 超级岛都无关 —— 只要闹钟界面被小窗化，
 * 就必然被自动稍后提醒。
 *
 * ## 为什么按整包而不是按组件名
 *
 * 绝大多数钩子入口只能拿到包名 String（`getCustomFreeformRect(ctx, …, pkg, …)`、
 * `targetPackage`、`ActivityRecord.packageName`），拿不到 ComponentName；而时钟的
 * 主界面 / 计时器 / 秒表也没有被小窗化的价值。代价只是「不能再手动把时钟拉进小窗」，
 * 相对「闹钟不响」可以忽略。
 *
 * 纯字符串判定、不引用任何 Android 框架类：system_server / SystemUI / 模块 App 进程
 * 都能直接调用，也能在 JVM 单测里跑。
 */
object FreeformExclusions {

    const val DESKCLOCK = "com.android.deskclock"

    /** true = 所有小窗化 / bounds / scale / 灭屏干预都必须原样放行（走系统原生全屏）。 */
    @JvmStatic
    fun isBlocked(packageName: String?): Boolean = packageName == DESKCLOCK
}
