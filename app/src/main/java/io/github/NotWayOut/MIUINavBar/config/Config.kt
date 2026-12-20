package io.github.NotWayOut.MIUINavBar.config

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import io.github.NotWayOut.MIUINavBar.App
import io.github.NotWayOut.MIUINavBar.MainHook
import java.util.concurrent.Executors

/** 模块与 SystemUI 进程共享的配置组名 */
const val PREFS_GROUP = "chen_main_settings"

/** 配置变更广播：设置页写入配置后通知 SystemUI 立即重新读取 */
const val ACTION_CONFIG_CHANGED = "io.github.NotWayOut.MIUINavBar.action.CONFIG_CHANGED"

/** 小白条动画开关（子功能，依赖沉浸式手势栏总开关） */
const val KEY_HOME_HANDLE_ANIM = "chen_home_handle_anim"

/** 沉浸式手势栏（手势栏不再占位） */
const val KEY_HOME_HANDLE_NO_SPACE = "chen_home_handle_no_space"

/** 在小白条上应用模糊材质 */
const val KEY_HOME_HANDLE_BLUR_EFFECT = "chen_home_handle_blur_effect"

/** 在桌面时强制使用透明度调整 */
const val KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME = "home_handle_force_alpha_at_home"

/** 允许小白条跟手位移（拖动时跟随手指，MIUI Extra 的常驻行为） */
const val KEY_HOME_HANDLE_FOLLOW_MOVE = "home_handle_follow_move"

/** 小白条动画增强：Y 可突破手势栏范围活动；键沿用 MIUI Extra 的动画增强键，旧配置可直接恢复 */
const val KEY_HOME_HANDLE_ANIM_TURBO_MODE = "chen_home_handle_anim_turbo_mode"

/** 隐藏桌面图标 */
const val KEY_HIDE_LAUNCHER_ICON = "hide_launcher_icon"

/** 小白条动画状态 */
enum class HomeHandleState(val suffix: String) {
    NORMAL("normal"),
    PRESSED("pressed"),
    HOME("home"),
}

/** 小白条一组动画参数 */
data class HomeHandleSettings(
    val transDegree: Int,
    val scaleX: Float,
    val scaleY: Float,
    val offsetX: Float,
    val offsetY: Float,
    val alphaAnimDuration: Long,
    val scaleAnimDuration: Long,
    val xyAnimDuration: Long,
) {
    companion object {
        fun from(prefs: SharedPreferences, state: HomeHandleState): HomeHandleSettings {
            val s = state.suffix
            return HomeHandleSettings(
                transDegree = prefs.getIntOr("home_handle_setting_transdegree_$s", 30).coerceIn(0, 100),
                scaleX = prefs.getIntOr("home_handle_setting_scalex_$s", 100).coerceIn(0, 200) / 100f,
                scaleY = prefs.getIntOr("home_handle_setting_scaley_$s", 100).coerceIn(0, 200) / 100f,
                offsetX = prefs.getIntOr("home_handle_setting_offsetx_$s", 0).coerceIn(-1000, 1000).toFloat(),
                offsetY = prefs.getIntOr("home_handle_setting_offsety_$s", 0).coerceIn(-15, 50).toFloat(),
                alphaAnimDuration = prefs.getIntOr("home_handle_setting_duration_alpha_$s", 600)
                    .coerceIn(0, 3000).toLong(),
                scaleAnimDuration = prefs.getIntOr("home_handle_setting_duration_scale_$s", 600)
                    .coerceIn(0, 3000).toLong(),
                xyAnimDuration = prefs.getIntOr("home_handle_setting_duration_xy_$s", 600)
                    .coerceIn(0, 3000).toLong(),
            )
        }
    }
}

/**
 * 被 Hook 进程中的只读配置（由框架提供的远程首选项）。
 *
 * 独立成对象而非文件顶层属性：入口类 MainHook 继承 compileOnly 的 XposedModule，
 * 若在 ConfigKt 的静态初始化中引用它，应用进程加载 ConfigKt 时即会因缺少超类崩溃。
 * 本对象仅在 Hook 进程中被加载。
 */
object RemoteConfig {
    val prefs: SharedPreferences by lazy { MainHook.instance.getRemotePreferences(PREFS_GROUP) }
}

/**
 * 模块自身进程中的可写配置。
 *
 * 必须通过 XposedService 的远程首选项写入：libxposed 的远程配置存储于框架数据库中，
 * 被 Hook 进程经 getRemotePreferences 读取的正是该存储；直接写模块私有 shared_prefs
 * 文件不会被 Hook 侧看到。框架未绑定时返回 null，调用方不得静默回退到私有文件。
 */
fun localConfig(@Suppress("UNUSED_PARAMETER") context: Context): SharedPreferences? =
    runCatching { App.mService?.getRemotePreferences(PREFS_GROUP) }.getOrNull()

/** 安全读取布尔配置，类型损坏时回退默认值 */
fun SharedPreferences.getBooleanOr(key: String, default: Boolean): Boolean =
    runCatching { getBoolean(key, default) }.getOrDefault(default)

/** 安全读取整型配置，类型损坏时回退默认值 */
fun SharedPreferences.getIntOr(key: String, default: Int): Int =
    runCatching { getInt(key, default) }.getOrDefault(default)

private val configMainHandler = Handler(Looper.getMainLooper())

private val configIoExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "MIUINavBar-Config").apply { isDaemon = true }
}

/** 通知 SystemUI 配置已变更（仅在写入配置成功后调用） */
fun sendConfigChangedBroadcast(context: Context) {
    runCatching {
        context.applicationContext.sendBroadcast(
            Intent(ACTION_CONFIG_CHANGED).setPackage("com.android.systemui")
        )
    }
}

/**
 * 在后台线程同步提交配置，成功后广播通知 SystemUI，并在主线程回调结果。
 * 先 commit 再广播，避免 SystemUI 收到广播后读到尚未提交的旧配置。
 */
fun commitConfigChange(
    context: Context,
    prefs: SharedPreferences,
    onResult: ((Boolean) -> Unit)? = null,
    change: (SharedPreferences.Editor) -> Unit,
) {
    val appContext = context.applicationContext
    configIoExecutor.execute {
        val ok = runCatching {
            val editor = prefs.edit()
            change(editor)
            editor.commit()
        }.getOrDefault(false)
        if (ok) sendConfigChangedBroadcast(appContext)
        onResult?.let { callback ->
            configMainHandler.post { callback(ok) }
        }
    }
}
