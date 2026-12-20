package io.github.NotWayOut.MIUINavBar.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.libxposed.api.XposedModule
import io.github.NotWayOut.MIUINavBar.MainHook
import io.github.NotWayOut.MIUINavBar.config.ACTION_CONFIG_CHANGED
import io.github.NotWayOut.MIUINavBar.config.HomeHandleSettings
import io.github.NotWayOut.MIUINavBar.config.HomeHandleState
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_BLUR_EFFECT
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM_TURBO_MODE
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_FOLLOW_MOVE
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_NO_SPACE
import io.github.NotWayOut.MIUINavBar.config.RemoteConfig
import io.github.NotWayOut.MIUINavBar.config.getBooleanOr
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.getMiBackgroundBlurModeCompat
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.getPassWindowBlurEnabled
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.isSupportMiBlur
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.setMiBackgroundBlurModeCompat
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.setMiBackgroundBlurRadius
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.setMiViewBlurMode
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.setPassWindowBlurEnabledCompat
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 小白条（手势线）动画 Hook。
 *
 * 迁移自 MIUI-Extra-YukiAPI 的 HomeHandleAnimatorHooker，改为 libxposed API 101 原生写法：
 * hook(executable).intercept { chain -> ... }，不再使用 YukiHookAPI 与 XposedHelpers。
 *
 * 未迁移：小白条动画增强模式（turbo）、手势栏隐藏时隐藏小白条（workaround）。
 */
class HomeHandleHooker(
    private val module: XposedModule,
    private val classLoader: ClassLoader,
) {

    private companion object {
        const val NAVIGATION_BAR_INFLATER_VIEW = "com.android.systemui.navigationbar.NavigationBarInflaterView"
        const val NAVIGATION_BAR = "com.android.systemui.navigationbar.NavigationBar"
        const val NAVIGATION_HANDLE = "com.android.systemui.navigationbar.gestural.NavigationHandle"
        const val MIUI_ACTIVITY_UTIL = "com.miui.systemui.util.MiuiActivityUtil"
        const val MIUI_TOP_ACTIVITY_OBSERVER = "com.miui.systemui.functions.MiuiTopActivityObserver"
        const val BAR_TRANSITIONS = "com.android.systemui.statusbar.phone.BarTransitions"
        const val PHONE_STATUS_BAR_TRANSITIONS = "com.android.systemui.statusbar.phone.PhoneStatusBarTransitions"
    }

    private val isAboveU = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    private val prefs = RemoteConfig.prefs

    private data class ConfigSnapshot(
        val normal: HomeHandleSettings,
        val pressed: HomeHandleSettings,
        val home: HomeHandleSettings,
    ) {
        fun settings(type: HomeHandleState): HomeHandleSettings = when (type) {
            HomeHandleState.NORMAL -> normal
            HomeHandleState.PRESSED -> pressed
            HomeHandleState.HOME -> home
        }
    }

    /** 配置版本号：每次写入/广播自增，避免布尔 dirty 标志丢失并发更新 */
    private val configVersion = AtomicLong(1L)

    @Volatile
    private var processedConfigVersion = 0L

    @Volatile
    private var settingsSnapshot: ConfigSnapshot? = null

    /** 本次 SystemUI 启动是否安装了动画相关 Hook（开关类修改需重启生效） */
    @Volatile
    private var animHooksInstalled = false

    /** 小白条视图是否可用（非虚拟键模式且找到 home_handle） */
    @Volatile
    private var handleSupported = false

    /** 小白条是否支持 MIUI 高级材质模糊（初始化时检测一次，避免动画每帧反射） */
    @Volatile
    private var handleMiBlurSupported = false

    /** 有效模糊态：配置开启 + 实际支持（避免支持=false 时把半径值域写进 alpha） */
    private val blurActive: Boolean
        get() = useMiBlur && handleMiBlurSupported

    /** 一次性注册的输入监听 / 广播接收器 / 首选项监听（强引用持有，防止重复注册与 GC） */
    private var inputEventListener: ((InputEvent) -> Unit)? = null
    private var broadcastReceiver: BroadcastReceiver? = null
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile
    private var virtualModeToastShown = false

    /** 分发线程侧的触摸跟踪标记（替代读取主线程的 motionTriggered，避免首帧 MOVE 丢失） */
    @Volatile
    private var touchTracking = false

    /** DOWN 事件序号与主线程已处理序号：仅用于放行 DOWN 尚未处理期间的首段 MOVE */
    private val downSerial = AtomicLong(0L)
    @Volatile
    private var processedDownSerial = 0L

    private val settingsLock = Any()

    @Volatile
    private var prefsHasFileChanged: java.lang.reflect.Method? = null
    @Volatile
    private var prefsReloadMethod: java.lang.reflect.Method? = null
    @Volatile
    private var prefsReflectResolved = false
    @Volatile
    private var lastPrefsCheckElapsed = 0L

    @Volatile
    private var mContext: Context? = null

    @Volatile
    private var mHandler: Handler? = null

    private lateinit var mHomeHandle: View
    private var layoutListenerTarget: View? = null

    private val layoutChangeListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        recalibrateIfBoost()
    }

    private var mHomeHandleId = -1
    @Volatile
    private var origBarHeight = 0
    @Volatile
    private var barHeight = 0
    @Volatile
    private var fallbackBarHeight = 0
    @Volatile
    private var useMiBlur = false

    private val colorLock = Any()
    @Volatile
    private var mLightColor = -1
    @Volatile
    private var mDarkColor = -1
    @Volatile
    private var hasCapturedBaseColors = false
    @Volatile
    private var baseDarkColor = 0
    @Volatile
    private var baseLightColor = 0

    @Volatile
    private var orientation = 0
    @Volatile
    private var orientationKnown = false
    @Volatile
    private var forceAlphaAtHome = false
    @Volatile
    private var noSpace = false

    /** 小白条动画子开关（volatile：输入分发线程在过滤层读取） */
    @Volatile
    private var animEnabled = false

    /** 跟手位移开关（volatile：输入分发线程在过滤层读取） */
    @Volatile
    private var followMoveEnabled = false

    /** 小白条动画增强：Y 可突破手势栏范围（键沿用 MIUI Extra 的动画增强键） */
    @Volatile
    private var boostModeEnabled = false

    /** 启动时已就绪的增强模式窗口状态，后续运行时不热切换（切换需重启 SystemUI） */
    @Volatile
    private var boostWindowArmed = false
    private var startupConfigInitialized = false

    /**
     * 增强模式下小白条绘制区底边距屏幕物理底边的目标值（px）。
     *
     * 注意：这不是当年的 -15 平移量——自然状态下绘制区底边距屏幕底约 7px
     *（PILL_BOTTOM_INSET_PX），-15 平移后的实际底边距为 7 + 15 = 22px
     *（像素扫描实测中心距底 27px 与此吻合），用户认可的「有一点抬高但是不多」即此状态。
     * 15/17 这类值是把平移量误当底边距，会比当年偏低 5~7px。
     */
    private val BOOST_BOTTOM_MARGIN_PX = 22f

    /** 绘制区底边距 NavigationHandle View 底部的实测固定值（px，背景不可读时使用） */
    private val PILL_BOTTOM_INSET_PX = 7f

    /** 跟手位移的 Y 基准偏移：取当前状态的目标 offsetY（同 MIUI Extra） */
    private var yOffset = 0f

    /** 跟手位移的按下基准点 */
    private var baseX = 0f
    private var baseY = 0f

    @Volatile
    private var topActivityObserver: Any? = null

    @Volatile
    private var mIsInHome = false
    @Volatile
    private var motionTriggered = false

    private lateinit var zoomXAnimator: ValueAnimator
    private lateinit var zoomYAnimator: ValueAnimator
    private lateinit var xAnimator: ValueAnimator
    private lateinit var yAnimator: ValueAnimator
    private lateinit var alphaAnimator: ValueAnimator

    private var currBlurRadius = 0
    private var lastBlurRadius = 0
    private var blurPrepared = false

    private val handler: Handler
        get() = mHandler ?: Handler(Looper.getMainLooper()).also { mHandler = it }

    private val opacityHomeHandleRunnable = Runnable {
        if (!handleSupported || !::mHomeHandle.isInitialized) return@Runnable
        if (::alphaAnimator.isInitialized) {
            if (alphaAnimator.isRunning) {
                alphaAnimator.cancel()
            }
            alphaAnimator.start()
        }
    }

    private val blurUpdateListener = ValueAnimator.AnimatorUpdateListener {
        runCatching {
            if (!::mHomeHandle.isInitialized) return@runCatching
            // 模糊模式：调整模糊半径（值域为 transDegree/10，四舍五入还原为像素）
            val radius = ((it.animatedValue as Float) * 10f).roundToInt().coerceAtLeast(0)
            currBlurRadius = radius
            // setRadius 开销较大，仅在变化时调用
            if (currBlurRadius != lastBlurRadius) {
                mHomeHandle.setMiBackgroundBlurRadius(currBlurRadius)
                lastBlurRadius = currBlurRadius
            }
        }
    }

    private val directAlphaUpdateListener = ValueAnimator.AnimatorUpdateListener {
        runCatching {
            if (::mHomeHandle.isInitialized) mHomeHandle.alpha = it.animatedValue as Float
        }
    }

    private val cancelWatchdog = Runnable {
        runCatching {
            if (!motionTriggered) return@runCatching
            motionTriggered = false
            if (!handleSupported || !::mHomeHandle.isInitialized) return@runCatching
            if (!animEnabled) return@runCatching
            val state = if (mIsInHome) HomeHandleState.HOME else HomeHandleState.NORMAL
            opacityHomeHandle(state)
            animateHomeHandleXYToNormal(state)
        }.onFailure {
            logErrorOnce("cancelWatchdog", "cancel watchdog failed", it)
        }
    }

    private val doubledLayoutParams: MutableSet<WindowManager.LayoutParams> =
        Collections.synchronizedSet(
            Collections.newSetFromMap(WeakHashMap<WindowManager.LayoutParams, Boolean>())
        )

    fun hook() {
        MiBlurCompatUtils.classLoader = classLoader

        // 部分框架的远程首选项不支持变更监听，注册失败时退化为按需 reload；
        // 保存强引用（RemotePreferences 内部可能弱引用持有监听器）
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> markSettingsDirty() }
        prefsListener = listener
        runCatching {
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }

        // 先 reload 再读取本次启动的动画 Hook 安装决策（开关类修改需重启 SystemUI 生效）
        markSettingsDirty()
        refreshPrefsIfChanged()
        animHooksInstalled = prefs.getBooleanOr(KEY_HOME_HANDLE_ANIM, false)
        updateSettings(true)
        // 每条 Hook 独立安装：单个失败不影响其他可选功能；框架 Error 不吞
        fun install(name: String, block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                logErrorOnce("install:$name", "Failed to install hook: $name", e)
            }
        }
        // 沉浸式手势栏是本模块总开关（MainHook 已校验），最小路径只挂 insets Hook；
        // 小白条动画是可选子功能，关闭时完全不安装动画/输入监听相关 Hook
        install("barLayoutParams") { hookBarLayoutParams() }
        if (animHooksInstalled) {
            install("navigationBarReposition") { hookNavigationBarReposition() }
            if (!isAboveU) {
                install("inflaterCreateView") { hookInflaterCreateView() }
            }
            install("inflaterConstructor") { hookInflaterConstructor() }
            install("inflaterInflateLayout") { hookInflaterInflateLayout() }
            install("topActivity") { hookTopActivityChanged() }
            install("navigationHandle") { hookNavigationHandle() }
            install("barTransitions") { hookBarTransitions() }
        }
    }

    /* ---------------------------------- 配置读取 ---------------------------------- */

    private fun markSettingsDirty() {
        configVersion.incrementAndGet()
    }

    /** 广播到达时主动刷新并重绘空闲状态，避免配置只在下一次触摸后生效。 */
    private fun refreshFromConfigBroadcast() {
        markSettingsDirty()
        handler.post {
            try {
                updateSettings()
            } catch (e: Exception) {
                logErrorOnce("configBroadcast", "config broadcast refresh failed", e)
            }
        }
    }

    private fun updateSettings(force: Boolean = false, notifyRest: Boolean = true) {
        refreshPrefsIfChanged()
        val versionAtStart = configVersion.get()
        if (!force && versionAtStart == processedConfigVersion) return
        synchronized(settingsLock) {
            val snapshotVersion = configVersion.get()
            if (!force && snapshotVersion == processedConfigVersion) return

            val previousSnapshot = settingsSnapshot
            val previousUseMiBlur = useMiBlur
            val previousForceAlphaAtHome = forceAlphaAtHome

            val snapshot = ConfigSnapshot(
                normal = HomeHandleSettings.from(prefs, HomeHandleState.NORMAL),
                pressed = HomeHandleSettings.from(prefs, HomeHandleState.PRESSED),
                home = HomeHandleSettings.from(prefs, HomeHandleState.HOME),
            )
            settingsSnapshot = snapshot

            noSpace = prefs.getBooleanOr(KEY_HOME_HANDLE_NO_SPACE, true)
            forceAlphaAtHome = prefs.getBooleanOr(KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME, false)

            // 动画相关功能要求：沉浸总开关开启 + 本次启动已安装动画 Hook
            val animWasEnabled = animEnabled
            animEnabled = noSpace && animHooksInstalled && prefs.getBooleanOr(KEY_HOME_HANDLE_ANIM, false)
            // 模糊材质仅 Android 14+（MIUI 15 / HyperOS）支持，且依赖动画已启用
            useMiBlur = animEnabled &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                prefs.getBooleanOr(KEY_HOME_HANDLE_BLUR_EFFECT, false)

            val followWasEnabled = followMoveEnabled
            followMoveEnabled = animEnabled && prefs.getBooleanOr(KEY_HOME_HANDLE_FOLLOW_MOVE, false)
            val boostWasEnabled = boostModeEnabled
            // 动画增强依赖启动时窗口/inset 的 Hook 状态，运行时不热切换（需重启 SystemUI）
            if (!startupConfigInitialized) {
                boostWindowArmed = followMoveEnabled &&
                    prefs.getBooleanOr(KEY_HOME_HANDLE_ANIM_TURBO_MODE, false)
                startupConfigInitialized = true
            }
            // 动画增强是跟手位移的子功能：跟手关闭时整个增强逻辑（窗口、insets、
            // 位置补偿、触发区、拖动范围）全部失效
            boostModeEnabled = followMoveEnabled && boostWindowArmed

            val settingsChanged = previousSnapshot != null && (
                previousSnapshot != snapshot ||
                    previousUseMiBlur != useMiBlur ||
                    previousForceAlphaAtHome != forceAlphaAtHome
                )

            // 关闭动画 / 跟手位移 / 动画增强时立即结束可能残留的拖动会话并回弹归位
            if ((animWasEnabled && !animEnabled) ||
                (followWasEnabled && !followMoveEnabled) ||
                (boostWasEnabled && !boostModeEnabled)
            ) {
                motionTriggered = false
                clearCancelWatchdog()
                postRestoreRest()
            } else if (notifyRest && settingsChanged &&
                !motionTriggered && handleSupported && ::mHomeHandle.isInitialized
            ) {
                // 动画参数热刷新：空闲时立即按新配置重绘当前小白条（含关闭模糊清理）
                postRestoreRest()
            }
            // 以读取开始时的版本作为已处理版本；读取期间若有新写入，版本不等会触发下次刷新
            processedConfigVersion = snapshotVersion
        }
    }

    /** 主线程回弹到当前状态的静止位置与透明度 */
    private fun postRestoreRest() {
        handler.post {
            runCatching {
                if (settingsSnapshot == null || !::mHomeHandle.isInitialized) return@runCatching
                val state = if (mIsInHome) HomeHandleState.HOME else HomeHandleState.NORMAL
                opacityHomeHandle(state)
                animateHomeHandleXYToNormal(state)
            }.onFailure {
                logErrorOnce("postRestoreRest", "postRestoreRest failed", it)
            }
        }
    }

    /** 在指定线程执行（默认转到主线程），异常不外泄 */
    private fun runOnMain(block: () -> Unit) {
        val wrapped: () -> Unit = {
            try {
                block()
            } catch (e: Exception) {
                logErrorOnce("runOnMain", "runOnMain failed", e)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            wrapped()
        } else {
            handler.post(wrapped)
        }
    }

    /** 布局变化后重新校准增强模式的静止位置（不在 MOVE 中累加） */
    private fun recalibrateIfBoost() {
        if (!boostModeEnabled || !handleSupported || !::mHomeHandle.isInitialized) return
        if (motionTriggered) return
        runCatching {
            // 布局尚未完成时尺寸无效，跳过（layout 回调会再次触发）
            if (mHomeHandle.height <= 0) return
            val target = restOffsetForCurrentState() + boostBaseY()
            // 启动时 inflate 后的复位动画可能在布局完成前以错误目标(0)启动，
            // 这里取消正在运行的 Y 动画并直接落到校准位置，避免被旧目标覆盖回贴底
            if (this::yAnimator.isInitialized && yAnimator.isRunning) {
                yAnimator.cancel()
            }
            yOffset = target
            mHomeHandle.translationY = yOffset
        }
    }

    /**
     * 热更新配置的兜底路径。
     *
     * 正常情况下配置变更由设置页广播（[ACTION_CONFIG_CHANGED]）触发，几乎零开销；
     * 这里仅以低频（2 秒）检查文件变化，兼容广播未能送达的框架，避免每次触摸都做文件 stat。
     */
    private fun refreshPrefsIfChanged() {
        if (!prefsReflectResolved) {
            synchronized(settingsLock) {
                if (!prefsReflectResolved) {
                    prefsHasFileChanged = runCatching {
                        prefs.javaClass.getMethod("hasFileChanged")
                    }.getOrNull()
                    prefsReloadMethod = runCatching {
                        prefs.javaClass.getMethod("reload")
                    }.getOrNull()
                    prefsReflectResolved = true
                }
            }
        }

        // 广播/监听驱动的热刷新：读取配置前先 reload，避免读到旧缓存
        if (configVersion.get() != processedConfigVersion) {
            runCatching { prefsReloadMethod?.invoke(prefs) }
            lastPrefsCheckElapsed = SystemClock.elapsedRealtime()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastPrefsCheckElapsed < 2000L) return
        lastPrefsCheckElapsed = now

        val hasFileChanged = prefsHasFileChanged ?: return
        val changed = runCatching {
            hasFileChanged.invoke(prefs) as? Boolean
        }.getOrNull() ?: return

        if (changed) {
            runCatching { prefsReloadMethod?.invoke(prefs) }
            markSettingsDirty()
        }
    }

    /* ----------------------------------- 动画 ----------------------------------- */

    private fun animateZoomTo(scaleX: Float, scaleY: Float, duration: Long) {
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        if (!this::zoomXAnimator.isInitialized) {
            zoomXAnimator = ValueAnimator()
            zoomYAnimator = ValueAnimator()
            zoomXAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)
            zoomYAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)

            zoomXAnimator.addUpdateListener {
                runCatching { if (::mHomeHandle.isInitialized) mHomeHandle.scaleX = it.animatedValue as Float }
            }
            zoomYAnimator.addUpdateListener {
                runCatching { if (::mHomeHandle.isInitialized) mHomeHandle.scaleY = it.animatedValue as Float }
            }
        }

        mHomeHandle.pivotX = (mHomeHandle.width / 2).toFloat()
        if (zoomXAnimator.isRunning) zoomXAnimator.cancel()
        if (zoomYAnimator.isRunning) zoomYAnimator.cancel()

        zoomXAnimator.setFloatValues(mHomeHandle.scaleX, scaleX)
        zoomYAnimator.setFloatValues(mHomeHandle.scaleY, scaleY)
        zoomXAnimator.duration = duration
        zoomYAnimator.duration = duration

        zoomXAnimator.start()
        zoomYAnimator.start()
    }

    private fun animateHomeHandleX(duration: Long, offset: Float) {
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        if (!this::xAnimator.isInitialized) {
            xAnimator = ValueAnimator()
            xAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)
            xAnimator.addUpdateListener {
                runCatching { if (::mHomeHandle.isInitialized) mHomeHandle.translationX = it.animatedValue as Float }
            }
        }
        xAnimator.duration = duration
        xAnimator.setFloatValues(mHomeHandle.translationX, offset)
        xAnimator.start()
    }

    private fun animateHomeHandleY(duration: Long, offset: Float) {
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        if (!this::yAnimator.isInitialized) {
            yAnimator = ValueAnimator()
            yAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)

            yAnimator.addUpdateListener {
                runCatching { if (::mHomeHandle.isInitialized) mHomeHandle.translationY = it.animatedValue as Float }
            }
        }

        yAnimator.duration = duration
        yAnimator.setFloatValues(mHomeHandle.translationY, offset)

        yAnimator.start()
    }

    private fun cancelHomeHandleXYAnim() {
        if (this::xAnimator.isInitialized && xAnimator.isRunning) xAnimator.cancel()
        if (this::yAnimator.isInitialized && yAnimator.isRunning) yAnimator.cancel()
    }

    private fun animateHomeHandleXYToNormal(type: HomeHandleState) {
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        val snapshot = settingsSnapshot ?: return
        val setting = snapshot.settings(type)
        yOffset = setting.offsetY + boostBaseY()
        animateHomeHandleX(setting.xyAnimDuration, setting.offsetX)
        animateHomeHandleY(setting.xyAnimDuration, yOffset)
    }

    /** 当前状态（桌面/非桌面）的静止 Y 偏移配置值 */
    private fun restOffsetForCurrentState(): Float {
        val snapshot = settingsSnapshot ?: return 0f
        return if (mIsInHome) snapshot.home.offsetY else snapshot.normal.offsetY
    }

    /** 未收到 reposition 回调时以当前 Configuration 作为方向兜底 */
    private val currentOrientation: Int
        get() {
            if (orientationKnown) return orientation
            val ctx = mContext ?: return orientation
            return when (ctx.resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> 1
                Configuration.ORIENTATION_PORTRAIT -> 0
                else -> orientation
            }
        }

    /**
     * 增强模式下小白条静止位置：使其**实际绘制区域**的底边恒定距屏幕物理底边
     * [BOOST_BOTTOM_MARGIN_PX]px，与导航栏窗口高度无关（窗口加高只扩展显示/活动空间）。
     *
     * translationY = screenHeight - bottomMargin - handleTopOnScreen - handleBottomInView
     *
     * 为保证幂等（避免当前 translationY 重复叠加），handleTopOnScreen 使用**布局位置**
     *（getLocationOnScreen 减去当前 translationY）。横屏不参与（返回 0）。
     */
    private fun boostBaseY(): Float {
        if (!boostModeEnabled || currentOrientation != 0) return 0f
        if (!handleSupported || !::mHomeHandle.isInitialized || mHomeHandle.height <= 0) return 0f
        val ctx = mContext ?: return 0f
        val screenHeight = getScreenRealHeight(ctx)
        if (screenHeight <= 0) return 0f
        val layoutTopOnScreen = handleLayoutTopOnScreen()
        val handleBottomInView = pillBottomInView()
        return screenHeight - BOOST_BOTTOM_MARGIN_PX - layoutTopOnScreen - handleBottomInView
    }

    /**
     * 小白条 View 的**布局顶部**屏幕坐标，不含自身 translation/scale 变换。
     *
     * 不能用 getLocationOnScreen() 反推：getLocationOnScreen 包含 scale 变换，
     * 桌面（HOME）状态缩放不为 1 时会算错约十几 px；这里改为
     * 根视图屏幕坐标 + 沿父链累加各层 top（top 不受 translation/scale 影响）。
     */
    private fun handleLayoutTopOnScreen(): Float {
        val root = mHomeHandle.rootView
        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        var top = 0f
        var child: View = mHomeHandle
        var parent = child.parent as? View
        while (parent != null) {
            top += child.top
            child = parent
            parent = child.parent as? View
        }
        return rootLoc[1] + top
    }

    /**
     * 小白条绘制区域底边相对 NavigationHandle View 顶部的距离。
     *
     * 优先读取背景 Drawable 的实际 bounds（部分 ROM 会把绘制区作为 inset 背景）；
     * 不可读时退回实测值：绘制区底边距 View 底部约 [PILL_BOTTOM_INSET_PX]px
     *（1440×3200/560dpi 设备实测），该值不随窗口高度变化。
     */
    private fun pillBottomInView(): Float {
        val bg = mHomeHandle.background
        val bounds = bg?.bounds
        if (bounds != null && bounds.height() in 1 until mHomeHandle.height) {
            return bounds.bottom.toFloat()
        }
        return mHomeHandle.height - PILL_BOTTOM_INSET_PX
    }

    private fun captureColorsIfNeeded(handle: Any) {
        if (hasCapturedBaseColors) return
        synchronized(colorLock) {
            if (hasCapturedBaseColors) return
            val dark = handle.getIntFieldCompat("mDarkColor")
            val light = handle.getIntFieldCompat("mLightColor")
            baseDarkColor = dark
            baseLightColor = light
            mDarkColor = dark
            mLightColor = light
            hasCapturedBaseColors = true
            applyColorAlpha(blurActive && currentOrientation == 0)
        }
    }

    private fun applyColorAlpha(blurred: Boolean) {
        if (!hasCapturedBaseColors) return
        val darkAlpha = if (blurred) 0x55 else 0xee
        val lightAlpha = if (blurred) 0x77 else 0xdd
        mDarkColor = Color.argb(
            darkAlpha, Color.red(baseDarkColor), Color.green(baseDarkColor), Color.blue(baseDarkColor)
        )
        mLightColor = Color.argb(
            lightAlpha, Color.red(baseLightColor), Color.green(baseLightColor), Color.blue(baseLightColor)
        )
    }

    private fun applyBlurRadius(radius: Int) {
        currBlurRadius = radius
        if (!::mHomeHandle.isInitialized) return
        if (radius != lastBlurRadius) {
            mHomeHandle.setMiBackgroundBlurRadius(radius)
            lastBlurRadius = radius
        }
    }

    private fun prepareBlurMode() {
        mHomeHandle.alpha = 1f
        if (mHomeHandle.getMiBackgroundBlurModeCompat() != 1) {
            mHomeHandle.setMiBackgroundBlurModeCompat(1)
            mHomeHandle.setMiViewBlurMode(2)
            mHomeHandle.setPassWindowBlurEnabledCompat(true)
            currBlurRadius = 0
            lastBlurRadius = 0
            mHomeHandle.setMiBackgroundBlurRadius(0)
        } else {
            mHomeHandle.setPassWindowBlurEnabledCompat(true)
        }
        blurPrepared = true
    }

    private fun clearBlurState() {
        val hadBlur = blurPrepared || currBlurRadius != 0 || lastBlurRadius != 0
        currBlurRadius = 0
        if (!hadBlur) return
        lastBlurRadius = 0
        blurPrepared = false
        if (!::mHomeHandle.isInitialized) return
        mHomeHandle.setMiBackgroundBlurRadius(0)
        mHomeHandle.setMiBackgroundBlurModeCompat(0)
        mHomeHandle.setMiViewBlurMode(0)
        mHomeHandle.setPassWindowBlurEnabledCompat(false)
    }

    /**
     * 透明/模糊动画结束时的持久监听：半径为 0 时清除模糊模式。
     * 只注册一次（不随每次动画 remove/re-add），避免动画被打断后清理回调丢失。
     */
    private val blurEndListener = object : AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: Animator) {
            runCatching {
                if (!::mHomeHandle.isInitialized) return@runCatching
                if (blurActive && currentOrientation == 0 && currBlurRadius == 0) {
                    mHomeHandle.setMiBackgroundBlurModeCompat(0)
                }
            }
        }
    }

    private fun ensureAlphaAnimator() {
        if (!this::alphaAnimator.isInitialized) {
            alphaAnimator = ValueAnimator()
            alphaAnimator.addListener(blurEndListener)
        }
    }

    private fun opacityTo(to: Float, duration: Long) {
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        ensureAlphaAnimator()
        // 先清掉待执行的延迟启动，避免 end() 同步触发旧回调相互覆盖
        handler.removeCallbacks(opacityHomeHandleRunnable)
        if (alphaAnimator.isRunning) alphaAnimator.end()

        clearBlurState()
        applyColorAlpha(false)

        alphaAnimator.duration = duration
        alphaAnimator.setFloatValues(mHomeHandle.alpha, to)
        // 用固定的直接透明度监听替换（先清空避免每次调用都叠加 update listener）
        alphaAnimator.removeAllUpdateListeners()
        alphaAnimator.addUpdateListener(directAlphaUpdateListener)
        alphaAnimator.start()
    }

    private fun opacityHomeHandle(type: HomeHandleState) {
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        updateSettings(notifyRest = false)
        val snapshot = settingsSnapshot ?: return
        val setting = snapshot.settings(type)
        val alphaBefore = mHomeHandle.alpha

        ensureAlphaAnimator()

        if (forceAlphaAtHome && blurActive && type == HomeHandleState.HOME) {
            // 桌面下强制使用透明度动画
            opacityTo(1f - setting.transDegree / 100f, setting.alphaAnimDuration)
            animateZoomTo(setting.scaleX, setting.scaleY, setting.scaleAnimDuration)
            return
        }

        handler.removeCallbacks(opacityHomeHandleRunnable)
        if (alphaAnimator.isRunning) {
            // 终止现有动画后按当前值重新发起（不清理 AnimatorListener，blurEndListener 需持久保留）
            if (type == HomeHandleState.HOME) {
                alphaAnimator.cancel()
            } else {
                alphaAnimator.end()
            }
        }

        val duration = when {
            type == HomeHandleState.HOME -> snapshot.home.alphaAnimDuration
            type == HomeHandleState.NORMAL && alphaBefore != 0f -> snapshot.normal.alphaAnimDuration * 2
            type == HomeHandleState.NORMAL -> snapshot.normal.alphaAnimDuration
            else -> snapshot.pressed.alphaAnimDuration
        }

        // 横屏不支持模糊时改用透明度，避免 alpha 停留在 0 导致透明且无法点击
        val effectiveBlur = blurActive && currentOrientation == 0
        val notStart: Boolean
        if (effectiveBlur) {
            prepareBlurMode()
            applyColorAlpha(true)
            val to = setting.transDegree.toFloat()
            notStart = currBlurRadius.toFloat() == to
            alphaAnimator.removeAllUpdateListeners()
            alphaAnimator.addUpdateListener(blurUpdateListener)
            alphaAnimator.duration = duration
            alphaAnimator.setFloatValues(currBlurRadius.toFloat() / 10f, to / 10f)
            if (notStart) applyBlurRadius(currBlurRadius)
        } else {
            clearBlurState()
            applyColorAlpha(false)
            val to = 1f - setting.transDegree / 100f
            notStart = mHomeHandle.alpha == to
            alphaAnimator.removeAllUpdateListeners()
            alphaAnimator.addUpdateListener(directAlphaUpdateListener)
            alphaAnimator.duration = duration
            alphaAnimator.setFloatValues(mHomeHandle.alpha, to)
        }

        if (!notStart) {
            handler.post(opacityHomeHandleRunnable)
        }

        animateZoomTo(setting.scaleX, setting.scaleY, setting.scaleAnimDuration)
    }

    private fun leaveHome() {
        if (!animEnabled) return
        // 手势未抬起（长按/拖动中）时保持按下态，由 UP 按最新的 mIsInHome 决定回弹目标；
        // 否则前台切换会在按压中途把小白条带动画地拉回默认状态
        if (motionTriggered) return
        opacityHomeHandle(HomeHandleState.NORMAL)
        animateHomeHandleXYToNormal(HomeHandleState.NORMAL)
    }

    private fun enterHome() {
        if (!animEnabled) return
        // 透明度动画在当前手势释放后再执行
        if (!motionTriggered) {
            opacityHomeHandle(HomeHandleState.HOME)
            animateHomeHandleXYToNormal(HomeHandleState.HOME)
        }
    }

    private fun onHomeBlurChanged(active: Boolean) {
        if (!handleSupported || !blurActive || !::mHomeHandle.isInitialized) return
        if (currentOrientation != 0 || (forceAlphaAtHome && mIsInHome)) {
            clearBlurState()
            return
        }

        val mode = if (active) 0 else 1
        if (mHomeHandle.getMiBackgroundBlurModeCompat() == mode) return

        mHomeHandle.setMiBackgroundBlurModeCompat(mode)
        if (mode == 1) blurPrepared = true
    }

    /* ---------------------------------- 输入事件 ---------------------------------- */

    private fun onInputEvent(inputEvent: InputEvent) {
        if (inputEvent !is MotionEvent) return
        // 高频路径：只处理 DOWN / UP / CANCEL，以及按压会话中的 MOVE，其余直接丢弃，
        // 不做对象拷贝与主线程入队。actionMasked/x/y 在回调线程内同步读取
        //（回调返回前事件对象有效），此后系统会回收原始事件，因此只把标量值带到主线程。
        val action = inputEvent.actionMasked
        var eventDownSerial = 0L
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                touchTracking = true
                eventDownSerial = downSerial.incrementAndGet()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchTracking = false
            }
        }
        // MOVE 仅在已确认处于拖动会话，或 DOWN 尚未被主线程处理时放行；
        // 其他场景（如全屏滑动）在分发线程直接丢弃，避免每帧入队主线程。
        val shouldPass = when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
            MotionEvent.ACTION_MOVE -> touchTracking && followMoveEnabled &&
                (motionTriggered || downSerial.get() != processedDownSerial)

            else -> false
        }
        if (!shouldPass) return
        val x = inputEvent.x
        val y = inputEvent.y
        handler.post { runCatching { processInputEvent(action, x, y, eventDownSerial) } }
    }

    private fun scheduleCancelWatchdog() {
        handler.removeCallbacks(cancelWatchdog)
        handler.postDelayed(
            cancelWatchdog,
            ViewConfiguration.getLongPressTimeout().toLong() + 300L,
        )
    }

    private fun clearCancelWatchdog() {
        mHandler?.removeCallbacks(cancelWatchdog)
    }

    private fun processInputEvent(action: Int, x: Float, y: Float, eventDownSerial: Long = 0L) {
        if (action == MotionEvent.ACTION_DOWN) processedDownSerial = eventDownSerial
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        // 运行时关闭「小白条动画」后不再响应按压/跟手（Hook 已安装但行为关闭）
        if (!animEnabled) {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP ||
                action == MotionEvent.ACTION_CANCEL
            ) {
                motionTriggered = false
                clearCancelWatchdog()
            }
            return
        }
        // 非拖动会话的 MOVE 在入口直接丢弃，避免全屏滑动时每帧计算触发区
        if (action == MotionEvent.ACTION_MOVE && !motionTriggered) return

        val orientationNow = currentOrientation
        val effectiveBlur = blurActive && orientationNow == 0
        if (action == MotionEvent.ACTION_DOWN
            && (mHomeHandle.alpha == 0f
                    || (blurPrepared && effectiveBlur && currBlurRadius == 0)
                    || mHomeHandle.scaleX <= 0f
                    || mHomeHandle.scaleY <= 0f
                    || mHomeHandle.windowVisibility != View.VISIBLE)
        ) {
            // 小白条透明/无模糊半径时丢弃事件，同时清理可能残留的旧会话
            motionTriggered = false
            clearCancelWatchdog()
            return
        }

        // 只有 DOWN 或非增强竖屏 MOVE 需要判定触发区；增强 MOVE / UP 不依赖，
        // 避免拖动时每帧做无谓的屏幕信息读取
        val needArea = action == MotionEvent.ACTION_DOWN ||
            (action == MotionEvent.ACTION_MOVE && orientationNow == 0 && !boostModeEnabled)
        var isNavigationBarArea = false
        if (needArea) {
            val ctx = mContext ?: return
            val screenRealHeight = getScreenRealHeight(ctx)
            val screenHeight = getScreenHeight(ctx)
            // 触发区：统一为 1.55×当前原始栏高——修改导航栏窗口高度不影响
            // 切换到多任务界面的触发范围，故增强与非增强保持一致
            val baseBarHeight = if (orientationNow != 0 && barHeight > 0) {
                barHeight
            } else {
                effectiveOriginalBarHeight(ctx)
            }
            val triggerHeight = baseBarHeight * 1.55f
            isNavigationBarArea = when {
                triggerHeight <= 0f || screenRealHeight <= 0 -> false
                !isAboveU && screenHeight > 0 && screenRealHeight - screenHeight > 1 ->
                    y > screenHeight
                // U 以上：真实高度 - 触发区高度更准确
                else -> y > screenRealHeight - triggerHeight
            }
        }

        if (action == MotionEvent.ACTION_DOWN) clearCancelWatchdog()

        if (isNavigationBarArea && action == MotionEvent.ACTION_DOWN) {
            if (!mIsInHome || mHomeHandle.alpha != 0f) {
                opacityHomeHandle(HomeHandleState.PRESSED)
                animateHomeHandleXYToNormal(HomeHandleState.PRESSED)
            }
            baseX = x
            baseY = y
            motionTriggered = true
        } else if (action == MotionEvent.ACTION_DOWN) {
            // 新触摸落在导航栏外：结束可能残留的旧会话并恢复静止状态
            if (motionTriggered) {
                motionTriggered = false
                clearCancelWatchdog()
                val eventType = if (!mIsInHome) HomeHandleState.NORMAL else HomeHandleState.HOME
                opacityHomeHandle(eventType)
                animateHomeHandleXYToNormal(eventType)
            }
        }

        // 跟手位移（基于 MIUI Extra）：
        // 竖屏非增强：仅在导航栏区域内跟 Y（系数 0.15，活动范围 ±2×原始栏高）
        if (isNavigationBarArea && action == MotionEvent.ACTION_MOVE && motionTriggered &&
            followMoveEnabled && !boostModeEnabled && orientationNow == 0
        ) {
            val offsetNeeded = -(baseY - y) * 0.15f + yOffset
            val baseBarHeight = if (origBarHeight > 0) origBarHeight else barHeight
            if (abs(offsetNeeded) < baseBarHeight * 2 - 6) {
                mHomeHandle.translationY = offsetNeeded
            }
        }

        if (action == MotionEvent.ACTION_MOVE && motionTriggered && followMoveEnabled) {
            cancelHomeHandleXYAnim()
            if (boostModeEnabled && orientationNow == 0) {
                // 增强模式：活动范围限制在加高窗口内以保证完整显示，
                // 向上可用到窗口顶部，向下不超过屏幕底边
                val offsetNeeded = -(baseY - y) * 0.2f + yOffset
                val availableUp = (barHeight - origBarHeight).coerceAtLeast(0)
                val minY = yOffset - availableUp
                val maxY = yOffset + origBarHeight.coerceAtLeast(0) / 2f
                if (minY <= maxY) {
                    mHomeHandle.translationY = offsetNeeded.coerceIn(minY, maxY)
                }
            } else if (orientationNow != 0) {
                // 横屏小幅跟 Y
                val offsetNeeded = -(baseY - y) * 0.02f + yOffset
                val baseBarHeight = if (origBarHeight > 0) origBarHeight else barHeight
                if (abs(offsetNeeded) < baseBarHeight / 2 + 6) {
                    mHomeHandle.translationY = offsetNeeded
                }
            }
            mHomeHandle.translationX = -(baseX - x) * 0.2f
        }

        // 长按 / 系统接管手势时系统会发 ACTION_CANCEL：此时手指仍按着，保持按下态，
        // 直到真正的 ACTION_UP 或下一次 DOWN 才恢复；无后续 UP 时由 watchdog 自动回弹
        if (action == MotionEvent.ACTION_CANCEL) {
            if (motionTriggered) scheduleCancelWatchdog()
            return
        }

        if (action == MotionEvent.ACTION_UP) {
            clearCancelWatchdog()
            if (motionTriggered) {
                motionTriggered = false
                val eventType = if (!mIsInHome) HomeHandleState.NORMAL else HomeHandleState.HOME
                opacityHomeHandle(eventType)
                animateHomeHandleXYToNormal(eventType)
            }
        }
    }

    private fun onUserPresent() {
        val observer = topActivityObserver ?: return
        val currentTopActivity = runCatching {
            observer.getObjectFieldCompat("mTopActivity") as? ComponentName
        }.onFailure {
            logErrorOnce("onUserPresent", "onUserPresent read top activity failed", it)
        }.getOrNull() ?: return

        val inHome = currentTopActivity.packageName == "com.miui.home"
        runOnMain {
            mIsInHome = inHome
            if (inHome) enterHome() else leaveHome()
        }
    }

    /* ----------------------------------- Hook ----------------------------------- */

    @SuppressLint("DiscouragedApi")
    private fun hookInflaterCreateView() {
        val clazz = Class.forName(NAVIGATION_BAR_INFLATER_VIEW, false, classLoader)
        module.hook(
            clazz.getDeclaredMethod(
                "createView",
                String::class.java,
                ViewGroup::class.java,
                android.view.LayoutInflater::class.java
            )
        ).intercept { chain ->
            val result = chain.proceed()
            try {
                val str = chain.getArg(0) as? String
                if (str != null && "home_handle" == extractButton(str)) {
                    mHomeHandleId = (result as? View)?.id ?: -1
                }
            } catch (e: Exception) {
                logErrorOnce("inflaterCreateView", "createView hook failed", e)
            }
            result
        }
    }

    private fun hookInflaterConstructor() {
        val clazz = Class.forName(NAVIGATION_BAR_INFLATER_VIEW, false, classLoader)
        module.hook(clazz.getDeclaredConstructor(Context::class.java, android.util.AttributeSet::class.java))
            .intercept { chain ->
                chain.proceed()
                try {
                    val ctx = chain.getArg(0) as? Context
                    if (ctx != null) ensureRuntimeHooks(ctx)
                    updateSettings(true)
                } catch (e: Exception) {
                    logErrorOnce(
                        "inflaterConstructor",
                        "NavigationBarInflaterView constructor hook failed",
                        e
                    )
                }
                null
            }
    }

    @Synchronized
    private fun ensureRuntimeHooks(context: Context) {
        val appContext = context.applicationContext ?: context
        mContext = appContext
        if (mHandler == null) {
            mHandler = Handler(Looper.getMainLooper())
        }

        // 输入监听初始化失败时只降级动画；下次导航栏重建时可重试
        if (inputEventListener == null) {
            try {
                ChenInputEventDispatcher.init(appContext, classLoader)
            } catch (e: Exception) {
                logErrorOnce(
                    "initInputDispatcher",
                    "Failed to init input dispatcher, home handle animation disabled",
                    e
                )
            }
            if (ChenInputEventDispatcher.isInited()) {
                val listener: (InputEvent) -> Unit = { event -> onInputEvent(event) }
                inputEventListener = listener
                ChenInputEventDispatcher.registerInputEventListener(listener)
                module.log(Log.INFO, MainHook.TAG, "ChenInputEventDispatcher registered!")
            }
        }

        // 只注册一次广播接收器；Android 14+ 必须显式指定导出标志。
        // 注册成功后才保存引用，失败时允许下次重建导航栏重试。
        if (broadcastReceiver == null) {
            val eventListener = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    try {
                        when (intent?.action) {
                            Intent.ACTION_USER_PRESENT -> onUserPresent()
                            "chen.action.home.blur.state.switched" ->
                                onHomeBlurChanged(intent.getBooleanExtra("active", false))

                            ACTION_CONFIG_CHANGED -> refreshFromConfigBroadcast()
                        }
                    } catch (e: Exception) {
                        logErrorOnce("broadcastReceiver", "broadcast handling failed", e)
                    }
                }
            }
            val eventFilter = IntentFilter("chen.action.home.blur.state.switched")
            eventFilter.addAction(Intent.ACTION_USER_PRESENT)
            eventFilter.addAction(ACTION_CONFIG_CHANGED)
            val registered = runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    eventListener,
                    eventFilter,
                    ContextCompat.RECEIVER_EXPORTED
                )
            }.onFailure {
                logErrorOnce("registerReceiver", "registerReceiver failed", it)
            }.isSuccess
            if (registered) {
                broadcastReceiver = eventListener
            }
        }
    }

    @SuppressLint("DiscouragedApi")
    private fun hookInflaterInflateLayout() {
        val clazz = Class.forName(NAVIGATION_BAR_INFLATER_VIEW, false, classLoader)
        module.hook(clazz.getDeclaredMethod("inflateLayout", String::class.java)).intercept { chain ->
            val result = chain.proceed()
            try {
                val ctx = mContext ?: (chain.thisObject as? View)?.context
                if (ctx != null) ensureRuntimeHooks(ctx)

                // 初始化小白条状态
                val mHorizontal = chain.thisObject.getObjectFieldCompat("mHorizontal") as? FrameLayout
                if (mHorizontal == null) {
                    handleSupported = false
                    return@intercept result
                }
                if (mHomeHandleId == -1) {
                    if (ctx != null) {
                        mHomeHandleId = ctx.resources.getIdentifier(
                            "home_handle",
                            "id",
                            ctx.packageName
                        )
                    }
                }

                val handle = mHorizontal.findViewById<View>(mHomeHandleId)
                val navBarMode = chain.thisObject.getIntFieldCompat("mNavBarMode")
                if (navBarMode != 2 || handle == null) {
                    // 不支持（虚拟键模式 / 未找到 home_handle）：禁用动画相关逻辑
                    handleSupported = false
                    if (!virtualModeToastShown) {
                        virtualModeToastShown = true
                        if (ctx != null) {
                            Toast.makeText(ctx, unsupportedModeMessage(ctx), Toast.LENGTH_LONG).show()
                        }
                    }
                    return@intercept result
                }
                val handleChanged = !::mHomeHandle.isInitialized || mHomeHandle !== handle
                handleSupported = true
                mHomeHandle = handle
                handleMiBlurSupported = runCatching { handle.isSupportMiBlur() }.getOrDefault(false)
                if (handleChanged) {
                    currBlurRadius = 0
                    lastBlurRadius = 0
                    blurPrepared = false
                }

                // 按 handle 去重布局监听，重建导航栏时不重复添加
                if (layoutListenerTarget !== handle) {
                    layoutListenerTarget?.removeOnLayoutChangeListener(layoutChangeListener)
                    handle.addOnLayoutChangeListener(layoutChangeListener)
                    layoutListenerTarget = handle
                }

                // 模糊模式保持 alpha=1（模糊半径负责透明度），避免桌面态透明到 0 无法点击
                if (blurActive) {
                    mHomeHandle.alpha = 1f
                }

                updateSettings(true)

                // 异步执行：按当前状态选择目标（桌面状态不应被拉回 NORMAL；
                // 正在按压/拖动会话中系统重建了导航栏 View 时，保持按下态不重置）
                handler.post {
                    runCatching {
                        if (!handleSupported || !::mHomeHandle.isInitialized) return@runCatching
                        val state = when {
                            motionTriggered -> HomeHandleState.PRESSED
                            mIsInHome -> HomeHandleState.HOME
                            else -> HomeHandleState.NORMAL
                        }
                        opacityHomeHandle(state)
                        animateHomeHandleXYToNormal(state)
                        val setting = (settingsSnapshot ?: return@runCatching).settings(state)
                        animateZoomTo(setting.scaleX, setting.scaleY, setting.scaleAnimDuration)
                    }.onFailure {
                        logErrorOnce("inflateLayoutPost", "inflateLayout post animate failed", it)
                    }
                }
            } catch (e: Exception) {
                handleSupported = false
                logErrorOnce("inflateLayout", "inflateLayout hook failed", e)
            }
            result
        }
    }

    private fun unsupportedModeMessage(context: Context): String {
        val locale = context.resources.configuration.locales.get(0)
        return if (locale.language == "zh") {
            "MIUINavBar：当前导航模式下不支持小白条动画"
        } else {
            "MIUINavBar: Home handle animation is not supported in the current navigation mode"
        }
    }

    private fun hookBarLayoutParams() {
        val clazz = Class.forName(NAVIGATION_BAR, false, classLoader)

        module.hook(clazz.getDeclaredMethod("getBarLayoutParamsForRotation", java.lang.Integer.TYPE))
            .intercept { chain ->
                val resultAny = chain.proceed()
                val result = resultAny as? WindowManager.LayoutParams
                    ?: return@intercept resultAny
                val orientationFor = chain.getArg(0) as? Int ?: currentOrientation
                var heightBeforeBoost = 0
                var heightDoubled = false
                try {
                    if (chain.thisObject.getIntFieldCompat("mNavBarMode") != 2) {
                        // 仅还原确实由增强模式加倍过的同一个 LP 对象，避免把三键栏真实高度误减半
                        if (doubledLayoutParams.remove(result) &&
                            origBarHeight > 0 && result.height == origBarHeight * 2
                        ) {
                            result.height = origBarHeight
                        }
                        return@intercept result
                    }

                    val wasDoubled = result in doubledLayoutParams
                    if (!wasDoubled && orientationFor == 0 && result.height > 0) {
                        origBarHeight = result.height
                    }

                    updateSettings()

                    // 同一个 ROM 若复用 LayoutParams，避免重复加倍；关闭增强时还原已加倍对象。
                    val wantBoost = boostModeEnabled && orientationFor == 0 && result.height > 0
                    if (wasDoubled && !wantBoost &&
                        origBarHeight > 0 && result.height == origBarHeight * 2
                    ) {
                        result.height = origBarHeight
                        doubledLayoutParams.remove(result)
                    }

                    // 增强模式：窗口高度 ×2；noSpace 恒为 true（动画依赖沉浸开关），
                    // inset 由下方 noSpace 分支统一处理
                    if (result !in doubledLayoutParams && wantBoost) {
                        heightBeforeBoost = result.height
                        result.height *= 2
                        heightDoubled = true
                        doubledLayoutParams.add(result)
                    }

                    lateinit var inset: Insets
                    lateinit var insets: Array<Insets>
                    lateinit var insetsProviderArr: Array<*>
                    lateinit var insetsProviderOverride: Any
                    if (!isAboveU) {
                        @Suppress("UNCHECKED_CAST")
                        insets = getFieldValue(result, "providedInternalInsets") as Array<Insets>
                        inset = insets[1]
                    } else {
                        // U 以上
                        insetsProviderArr = getFieldValue(result, "providedInsets") as Array<*>
                        insetsProviderOverride = insetsProviderArr[0]!!
                        inset = findMethodCompat(insetsProviderOverride.javaClass, "getInsetsSize")
                            .invoke(insetsProviderOverride) as Insets
                    }

                    if (noSpace && orientationFor == 0) {
                        inset = if (isAboveU) {
                            Insets.of(inset.left, 0, inset.right, 0)
                        } else {
                            // pre-U：把手势栏高度移到顶部 inset；增强模式加高部分不计入，只移原始栏高
                            val moved = if (boostModeEnabled) origBarHeight else result.height
                            Insets.of(inset.left, moved, inset.right, 0)
                        }
                    }

                    // 应用 Inset
                    if (!isAboveU) {
                        insets[1] = inset
                        setFieldValue(result, "providedInternalInsets", insets)
                    } else {
                        findMethodCompat(insetsProviderOverride.javaClass, "setInsetsSize", Insets::class.java)
                            .invoke(insetsProviderOverride, inset)
                        setFieldValue(result, "providedInsets", insetsProviderArr)
                    }

                    // 栏高缓存只记录竖屏尺寸：增强模式的拖动范围按
                    // (barHeight - origBarHeight) 计算，不能被横屏/其他方向的栏高覆盖
                    if (orientationFor == 0 && result.height > 0) {
                        barHeight = result.height
                    }

                    // 窗口高度变化后重新校准增强模式的静止位置（不在 MOVE 中累加）
                    if (boostModeEnabled && orientationFor == 0) {
                        handler.post { recalibrateIfBoost() }
                    }
                } catch (e: Exception) {
                    // 失败时回滚已加倍的高度，避免窗口高度与 inset 不一致
                    if (heightDoubled) {
                        result.height = heightBeforeBoost
                        doubledLayoutParams.remove(result)
                    }
                    logErrorOnce(
                        "barLayoutParams",
                        "getBarLayoutParamsForRotation hook failed",
                        e
                    )
                }
                result
            }
    }

    private fun hookNavigationBarReposition() {
        val clazz = Class.forName(NAVIGATION_BAR, false, classLoader)

        module.hook(clazz.getDeclaredMethod("repositionNavigationBar", java.lang.Integer.TYPE))
            .intercept { chain ->
                var newOrientation = currentOrientation
                var changed = false
                try {
                    val raw = chain.getArg(0) as? Int ?: currentOrientation
                    newOrientation = if (raw == 0) 0 else 1
                    val previous = currentOrientation
                    changed = !orientationKnown || previous != newOrientation
                    orientation = newOrientation
                    orientationKnown = true
                } catch (e: Exception) {
                    logErrorOnce("repositionNavigationBar", "repositionNavigationBar hook failed", e)
                }
                val targetOrientation = newOrientation
                val orientationChanged = changed
                runOnMain {
                    if (orientationChanged) invalidateRealSizeCache()
                    if (handleSupported && ::mHomeHandle.isInitialized) {
                        if (orientationChanged && animEnabled && !motionTriggered &&
                            settingsSnapshot != null
                        ) {
                            val state = if (mIsInHome) HomeHandleState.HOME else HomeHandleState.NORMAL
                            opacityHomeHandle(state)
                            animateHomeHandleXYToNormal(state)
                        } else if (blurActive) {
                            if (targetOrientation == 0) {
                                mHomeHandle.setMiBackgroundBlurModeCompat(1)
                            } else {
                                clearBlurState()
                            }
                        }
                    }
                    recalibrateIfBoost()
                }
                chain.proceed()
            }
    }

    private fun hookTopActivityChanged() {
        val activityChangedNotify = if (!isAboveU) {
            Class.forName(MIUI_ACTIVITY_UTIL, false, classLoader).getDeclaredMethod("notifyListeners")
        } else {
            // U 以上
            val clazz = Class.forName(MIUI_TOP_ACTIVITY_OBSERVER, false, classLoader)
            clazz.declaredMethods.first { it.name == "onTaskMovedToFront" && it.parameterCount == 1 }
        }

        var mLastTopActivity: ComponentName? = null
        var mLastInSmallWindow = false

        module.hook(activityChangedNotify).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                if (topActivityObserver == null) topActivityObserver = chain.thisObject

                val currentTopActivity =
                    chain.thisObject.getObjectFieldCompat("mTopActivity") as? ComponentName
                        ?: return@runCatching

                val mInSmallWindow =
                    chain.thisObject.getObjectFieldCompat("mInSmallWindow") as? Boolean == true

                if (mLastInSmallWindow == mInSmallWindow && mLastTopActivity == currentTopActivity) {
                    return@runCatching
                }
                mLastInSmallWindow = mInSmallWindow
                mLastTopActivity = currentTopActivity

                val inHome = currentTopActivity.packageName == "com.miui.home"
                val intent = Intent("chen.action.top_activity.switched")
                intent.`package` = "com.miui.home"
                intent.putExtra("isEnteredHome", inHome)
                runCatching {
                    (chain.thisObject.getObjectFieldCompat("mContext") as? Context)?.sendBroadcast(intent)
                }

                // 统一在主线程更新 View / 动画状态
                runOnMain {
                    mIsInHome = inHome
                    if (inHome) enterHome() else leaveHome()
                }
            }.onFailure {
                logErrorOnce("topActivity", "topActivity hook failed", it)
            }
            result
        }
    }

    private fun hookNavigationHandle() {
        val clazz = Class.forName(NAVIGATION_HANDLE, false, classLoader)
        module.hook(clazz.getDeclaredMethod("setDarkIntensity", java.lang.Float.TYPE))
            .intercept { chain ->
                try {
                    val handle = chain.thisObject
                    if (!hasCapturedBaseColors) {
                        captureColorsIfNeeded(handle)
                    } else {
                        handle.setIntFieldCompat("mDarkColor", mDarkColor)
                        handle.setIntFieldCompat("mLightColor", mLightColor)
                    }
                } catch (e: Exception) {
                    logErrorOnce("setDarkIntensity", "setDarkIntensity hook failed", e)
                }
                chain.proceed()
            }
    }

    private fun hookBarTransitions() {
        updateSettings(true)
        if (!noSpace) return

        val statusBarCls = Class.forName(PHONE_STATUS_BAR_TRANSITIONS, false, classLoader)
        val barTransitionsCls = Class.forName(BAR_TRANSITIONS, false, classLoader)
        val applyModeBackground = barTransitionsCls.declaredMethods.first {
            it.name == "applyModeBackground" && it.parameterCount == 2
        }

        module.hook(applyModeBackground).intercept { chain ->
            var forceZero = false
            try {
                // 忽略状态栏过渡；运行时关闭沉浸总开关后也不再生效
                val mode = chain.getArg(0) as? Int
                forceZero = noSpace &&
                    mode != null && mode in 1..4 &&
                    !statusBarCls.isInstance(chain.thisObject)
            } catch (e: Exception) {
                logErrorOnce("barTransitions", "applyModeBackground pre-check failed", e)
            }
            if (forceZero) {
                chain.proceed(arrayOf(0, chain.getArg(1)))
            } else {
                chain.proceed()
            }
        }
    }

    /* ---------------------------------- 反射辅助 ---------------------------------- */

    private val loggedErrors = ConcurrentHashMap.newKeySet<String>()

    private fun logErrorOnce(key: String, message: String, throwable: Throwable? = null) {
        if (loggedErrors.add(key)) {
            if (throwable != null) {
                module.log(Log.ERROR, MainHook.TAG, message, throwable)
            } else {
                module.log(Log.ERROR, MainHook.TAG, message)
            }
        }
    }

    // 反射查找结果缓存：Field/Method 解析（层级遍历 + 访问检查）开销在 setDarkIntensity、
    // insets 处理等中频路径上不可忽略，同一进程内类加载器不变，缓存安全。
    // 失败结果做负缓存，避免缺失字段/方法在高频回调中反复反射并刷错误日志。
    private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Field>()
    private val methodCache =
        ConcurrentHashMap<Triple<Class<*>, String, List<Class<*>>>, java.lang.reflect.Method>()
    private val missingFields = ConcurrentHashMap.newKeySet<Pair<Class<*>, String>>()
    private val missingMethods =
        ConcurrentHashMap.newKeySet<Triple<Class<*>, String, List<Class<*>>>>()

    private fun findFieldCompat(clazz: Class<*>, name: String): Field {
        val key = clazz to name
        fieldCache[key]?.let { return it }
        if (key in missingFields) throw NoSuchFieldException("${clazz.name}#$name")
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                val field = c.getDeclaredField(name).apply { isAccessible = true }
                fieldCache[key] = field
                return field
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        missingFields.add(key)
        throw NoSuchFieldException("${clazz.name}#$name")
    }

    private fun findMethodCompat(
        clazz: Class<*>,
        name: String,
        vararg parameterTypes: Class<*>,
    ): java.lang.reflect.Method {
        val key = Triple(clazz, name, parameterTypes.toList())
        methodCache[key]?.let { return it }
        if (key in missingMethods) throw NoSuchMethodException("${clazz.name}#$name")
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                val method = c.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
                methodCache[key] = method
                return method
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        missingMethods.add(key)
        throw NoSuchMethodException("${clazz.name}#$name")
    }

    private fun getFieldValue(obj: Any, name: String): Any? =
        findFieldCompat(obj.javaClass, name).get(obj)

    private fun setFieldValue(obj: Any, name: String, value: Any?) {
        findFieldCompat(obj.javaClass, name).set(obj, value)
    }

    private fun Any.getObjectFieldCompat(name: String): Any? = getFieldValue(this, name)

    private fun Any.getIntFieldCompat(name: String): Int =
        findFieldCompat(javaClass, name).getInt(this)

    private fun Any.setIntFieldCompat(name: String, value: Int) {
        findFieldCompat(javaClass, name).setInt(this, value)
    }

    /* ---------------------------------- 屏幕信息 ---------------------------------- */

    private fun getScreenHeight(context: Context): Int {
        return context.resources?.displayMetrics?.heightPixels ?: 0
    }

    private val realSizeLock = Any()

    @Volatile
    private var sRealSizes = arrayOfNulls<Point>(2)
    private var realSizeCacheKey: String? = null

    private fun invalidateRealSizeCache() {
        synchronized(realSizeLock) {
            sRealSizes = arrayOfNulls(2)
            realSizeCacheKey = null
        }
    }

    private fun getScreenRealHeight(context: Context): Int {
        val metrics = context.resources?.displayMetrics
        val cacheKey = "${context.display.displayId}:" +
            "${metrics?.widthPixels}x${metrics?.heightPixels}:${metrics?.density}"
        val configOrientation = context.resources?.configuration?.orientation
        val index = if (configOrientation == Configuration.ORIENTATION_PORTRAIT) 0 else 1
        synchronized(realSizeLock) {
            if (realSizeCacheKey != cacheKey) {
                sRealSizes = arrayOfNulls(2)
                realSizeCacheKey = cacheKey
            }
            var point = sRealSizes[index]
            if (point == null || point.y <= 0) {
                point = runCatching {
                    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    @Suppress("DEPRECATION")
                    val display = windowManager.defaultDisplay
                    Point().also {
                        @Suppress("DEPRECATION")
                        display.getRealSize(it)
                    }
                }.getOrNull()
                if (point != null && point.y > 0) {
                    sRealSizes[index] = point
                } else {
                    point = null
                }
            }
            return point?.y ?: 0
        }
    }

    /** 原始栏高兜底：hookBarLayoutParams 尚未执行或返回 0 时使用资源尺寸/24dp 估算 */
    private fun effectiveOriginalBarHeight(context: Context): Int {
        val current = origBarHeight
        if (current > 0) return current
        val cached = fallbackBarHeight
        if (cached > 0) return cached
        val value = runCatching {
            val res = context.resources
            val id = res.getIdentifier("navigation_bar_height", "dimen", "android")
            val fromRes = if (id != 0) res.getDimensionPixelSize(id) else 0
            if (fromRes > 0) fromRes else (24f * res.displayMetrics.density).roundToInt()
        }.getOrDefault(0)
        if (value > 0) fallbackBarHeight = value
        return value
    }

    private fun extractButton(str: String): String {
        return if (!str.contains("[")) str else str.substring(0, str.indexOf("["))
    }
}
