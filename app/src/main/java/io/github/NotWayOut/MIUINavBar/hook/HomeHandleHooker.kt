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
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.getMiBackgroundBlurModeCompat
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.getPassWindowBlurEnabled
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.isSupportMiBlur
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.setMiBackgroundBlurModeCompat
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.setMiBackgroundBlurRadius
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.setMiViewBlurMode
import io.github.NotWayOut.MIUINavBar.hook.MiBlurCompatUtils.setPassWindowBlurEnabledCompat
import java.lang.reflect.Field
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

    @Volatile
    private var settingsDirty = true

    /** 本次 SystemUI 启动是否安装了动画相关 Hook（开关类修改需重启生效） */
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
    private var virtualModeToastShown = false

    /** 分发线程侧的触摸跟踪标记（替代读取主线程的 motionTriggered，避免首帧 MOVE 丢失） */
    @Volatile
    private var touchTracking = false

    /** 按下时间（用于区分长按引发的 CANCEL 与真正的取消） */
    private var downEventTime = 0L

    private val settingsLock = Any()

    private var prefsHasFileChanged: java.lang.reflect.Method? = null
    private var prefsReloadMethod: java.lang.reflect.Method? = null
    private var prefsReflectResolved = false
    private var lastPrefsCheckElapsed = 0L

    @Volatile
    private var mContext: Context? = null

    @Volatile
    private var mHandler: Handler? = null

    private lateinit var mHomeHandle: View

    private var mHomeHandleId = -1
    private var origBarHeight = 0
    private var barHeight = 0
    @Volatile
    private var useMiBlur = false
    private var mLightColor = -1
    private var mDarkColor = -1
    @Volatile
    private var orientation = 0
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

    private var topActivityObserver: Any? = null

    @Volatile
    private var mIsInHome = false
    @Volatile
    private var motionTriggered = false

    private lateinit var normalSettings: HomeHandleSettings
    private lateinit var pressedSettings: HomeHandleSettings
    private lateinit var onHomeSettings: HomeHandleSettings

    private lateinit var zoomXAnimator: ValueAnimator
    private lateinit var zoomYAnimator: ValueAnimator
    private lateinit var xAnimator: ValueAnimator
    private lateinit var yAnimator: ValueAnimator
    private lateinit var alphaAnimator: ValueAnimator

    private var currBlurRadius = 0
    private var lastBlurRadius = 0

    private val opacityHomeHandleRunnable = Runnable {
        if (alphaAnimator.isRunning) {
            alphaAnimator.cancel()
        }
        alphaAnimator.start()
    }

    private val doOnOpacityUpdate = ValueAnimator.AnimatorUpdateListener {
        runCatching {
            if (!::mHomeHandle.isInitialized) return@runCatching
            if (!blurActive) {
                // 非模糊模式：动画过程中调整透明度
                mHomeHandle.alpha = it.animatedValue as Float
            } else {
                // 模糊模式：调整模糊半径（值域为 transDegree/10，四舍五入还原为像素）
                currBlurRadius = ((it.animatedValue as Float) * 10f).roundToInt()
                // setRadius 开销较大，仅在变化时调用
                if (currBlurRadius != lastBlurRadius) {
                    mHomeHandle.setMiBackgroundBlurRadius(currBlurRadius)
                    lastBlurRadius = currBlurRadius
                }
            }
        }
    }

    fun hook() {
        MiBlurCompatUtils.classLoader = classLoader

        // 部分框架的远程首选项不支持变更监听，注册失败时退化为按需 reload；
        // 保存强引用（RemotePreferences 内部可能弱引用持有监听器）
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> settingsDirty = true }
        prefsListener = listener
        runCatching {
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }

        // 本次启动的动画 Hook 安装决策（开关类修改需重启 SystemUI 生效）
        animHooksInstalled = prefs.getBoolean(KEY_HOME_HANDLE_ANIM, false)
        updateSettings(true)
        // 每条 Hook 独立安装：单个失败不影响其他可选功能
        fun install(name: String, block: () -> Unit) {
            runCatching(block).onFailure {
                module.log(Log.ERROR, MainHook.TAG, "Failed to install hook: $name", it)
            }
        }
        // 沉浸式手势栏是本模块总开关（MainHook 已校验），最小路径只挂 insets Hook；
        // 小白条动画是可选子功能，关闭时完全不安装动画/输入监听相关 Hook
        install("barLayoutParams") { hookBarLayoutParams() }
        if (animHooksInstalled) {
            install("navigationBarReposition") { hookNavigationBarReposition() }
            install("navigationBarInflaterView") { hookNavigationBarInflaterView() }
            install("topActivity") { hookTopActivityChanged() }
            install("navigationHandle") { hookNavigationHandle() }
            install("barTransitions") { hookBarTransitions() }
        }
    }

    /* ---------------------------------- 配置读取 ---------------------------------- */

    private fun updateSettings(force: Boolean = false) {
        refreshPrefsIfChanged()
        if (!force && !settingsDirty) return
        synchronized(settingsLock) {
            if (!force && !settingsDirty) return
            settingsDirty = false
            normalSettings = HomeHandleSettings.from(prefs, HomeHandleState.NORMAL)
            pressedSettings = HomeHandleSettings.from(prefs, HomeHandleState.PRESSED)
            onHomeSettings = HomeHandleSettings.from(prefs, HomeHandleState.HOME)

            noSpace = prefs.getBoolean(KEY_HOME_HANDLE_NO_SPACE, true)
            // 模糊材质仅 Android 14+（MIUI 15 / HyperOS）支持，MIUI 14 及以下强制关闭
            useMiBlur = noSpace && animHooksInstalled &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                prefs.getBoolean(KEY_HOME_HANDLE_BLUR_EFFECT, false)
            forceAlphaAtHome = prefs.getBoolean(KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME, false)

            // 动画相关功能要求：沉浸总开关开启 + 本次启动已安装动画 Hook
            animEnabled = noSpace && animHooksInstalled && prefs.getBoolean(KEY_HOME_HANDLE_ANIM, false)

            val followWasEnabled = followMoveEnabled
            followMoveEnabled = animEnabled && prefs.getBoolean(KEY_HOME_HANDLE_FOLLOW_MOVE, false)
            val boostWasEnabled = boostModeEnabled
            // 动画增强是跟手位移的子功能：跟手关闭时整个增强逻辑（窗口、insets、
            // 位置补偿、触发区、拖动范围）全部失效
            boostModeEnabled = followMoveEnabled &&
                prefs.getBoolean(KEY_HOME_HANDLE_ANIM_TURBO_MODE, false)

            // 关闭跟手位移 / 动画增强时立即结束可能残留的拖动会话并回弹归位
            if ((followWasEnabled && !followMoveEnabled) || (boostWasEnabled && !boostModeEnabled)) {
                motionTriggered = false
                postRestoreRest()
            }
        }
    }

    /** 主线程回弹到当前状态的静止位置 */
    private fun postRestoreRest() {
        mHandler?.post {
            runCatching {
                if (!::normalSettings.isInitialized || !::mHomeHandle.isInitialized) return@runCatching
                animateHomeHandleXYToNormal(if (mIsInHome) HomeHandleState.HOME else HomeHandleState.NORMAL)
            }
        }
    }

    /** 在指定线程执行（默认转到主线程），异常不外泄 */
    private fun runOnMain(block: () -> Unit) {
        val handler = mHandler
        if (handler != null && Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { runCatching { block() } }
        } else {
            runCatching { block() }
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
            prefsReflectResolved = true
            prefsHasFileChanged = runCatching {
                prefs.javaClass.getMethod("hasFileChanged")
            }.getOrNull()
            prefsReloadMethod = runCatching {
                prefs.javaClass.getMethod("reload")
            }.getOrNull()
        }

        // 广播/监听驱动的热刷新：读取配置前先 reload，避免读到旧缓存
        if (settingsDirty) {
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
            settingsDirty = true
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
        val setting = when (type) {
            HomeHandleState.NORMAL -> normalSettings
            HomeHandleState.HOME -> onHomeSettings
            HomeHandleState.PRESSED -> pressedSettings
        }
        yOffset = setting.offsetY + boostBaseY()
        animateHomeHandleX(setting.xyAnimDuration, setting.offsetX)
        animateHomeHandleY(setting.xyAnimDuration, yOffset)
    }

    /** 当前状态（桌面/非桌面）的静止 Y 偏移配置值 */
    private fun restOffsetForCurrentState(): Float =
        if (mIsInHome && this::onHomeSettings.isInitialized) {
            onHomeSettings.offsetY
        } else if (this::normalSettings.isInitialized) {
            normalSettings.offsetY
        } else {
            0f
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
        if (!boostModeEnabled || orientation != 0) return 0f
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

    /**
     * 透明/模糊动画结束时的持久监听：半径为 0 时清除模糊模式。
     * 只注册一次（不随每次动画 remove/re-add），避免动画被打断后清理回调丢失。
     */
    private val blurEndListener = object : AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: Animator) {
            runCatching {
                if (!::mHomeHandle.isInitialized) return@runCatching
                if (blurActive && currBlurRadius == 0) {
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
        mHandler?.removeCallbacks(opacityHomeHandleRunnable)
        if (alphaAnimator.isRunning) alphaAnimator.end()

        alphaAnimator.duration = duration
        alphaAnimator.setFloatValues(mHomeHandle.alpha, to)

        if (currBlurRadius != 0) {
            currBlurRadius = 0
            mHomeHandle.setMiBackgroundBlurRadius(currBlurRadius)
            mHomeHandle.setMiBackgroundBlurModeCompat(0)
        }
        // 用固定的直接透明度监听替换（先清空避免每次调用都叠加 update listener）
        alphaAnimator.removeAllUpdateListeners()
        alphaAnimator.addUpdateListener(directAlphaUpdateListener)
        alphaAnimator.start()
    }

    /** opacityTo 专用：直接写 alpha（不累加，单实例复用） */
    private val directAlphaUpdateListener = ValueAnimator.AnimatorUpdateListener {
        runCatching {
            if (::mHomeHandle.isInitialized) mHomeHandle.alpha = it.animatedValue as Float
        }
    }

    private fun opacityHomeHandle(type: HomeHandleState) {
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        var notStart = false
        updateSettings()

        ensureAlphaAnimator()
        alphaAnimator.addUpdateListener(doOnOpacityUpdate)

        if (forceAlphaAtHome && blurActive && type == HomeHandleState.HOME) {
            // 桌面下强制使用透明度动画
            opacityTo(1 - (onHomeSettings.transDegree.toFloat() / 100), onHomeSettings.alphaAnimDuration)
            animateZoomTo(onHomeSettings.scaleX, onHomeSettings.scaleY, onHomeSettings.scaleAnimDuration)
            return
        }

        // 常规路径固定使用 doOnOpacityUpdate（先清空，防止 opacityTo 残留或重复叠加）
        alphaAnimator.removeAllUpdateListeners()
        alphaAnimator.addUpdateListener(doOnOpacityUpdate)

        if (alphaAnimator.isRunning) {
            // 终止现有动画后按当前值重新发起（不清理监听，blurEndListener 需持久保留）
            if (type == HomeHandleState.HOME) {
                alphaAnimator.cancel()
            } else {
                alphaAnimator.end()
            }
        }

        val duration = when {
            type == HomeHandleState.HOME
                // 普通或按下到桌面
            -> onHomeSettings.alphaAnimDuration

            type == HomeHandleState.NORMAL && mHomeHandle.alpha != 0f
                // 按下到普通
            -> normalSettings.alphaAnimDuration * 2

            type == HomeHandleState.NORMAL
                // 桌面到普通
            -> normalSettings.alphaAnimDuration

            else
                // 普通到按下
            -> pressedSettings.alphaAnimDuration
        }

        if (blurActive) {
            if (mHomeHandle.getMiBackgroundBlurModeCompat() == 0 && orientation == 0) {
                mHomeHandle.alpha = 1f
                mHomeHandle.setMiBackgroundBlurModeCompat(1)
                mHomeHandle.setMiViewBlurMode(2)
                mHomeHandle.setMiBackgroundBlurRadius(normalSettings.transDegree)
                mHomeHandle.setPassWindowBlurEnabledCompat(true)
            }

            if (mDarkColor != -1 && mLightColor != -1 && mDarkColor != 0x55) {
                mDarkColor = Color.argb(0x55, Color.red(mDarkColor), Color.green(mDarkColor), Color.blue(mDarkColor))
                mLightColor = Color.argb(0x77, Color.red(mLightColor), Color.green(mLightColor), Color.blue(mLightColor))
            }
        } else {
            if (mDarkColor != -1 && mLightColor != -1 && mDarkColor != 0xee) {
                // 按原始颜色重置透明度
                mDarkColor = Color.argb(0xee, Color.red(mDarkColor), Color.green(mDarkColor), Color.blue(mDarkColor))
                mLightColor = Color.argb(0xdd, Color.red(mLightColor), Color.green(mLightColor), Color.blue(mLightColor))
            }
            if (handleMiBlurSupported && mHomeHandle.getPassWindowBlurEnabled()) {
                mHomeHandle.setMiBackgroundBlurRadius(0)
                mHomeHandle.setPassWindowBlurEnabledCompat(false)
            }
        }

        if (blurActive) {
            val to = when (type) {
                HomeHandleState.HOME -> onHomeSettings.transDegree.toFloat()
                HomeHandleState.NORMAL -> normalSettings.transDegree.toFloat()
                else -> pressedSettings.transDegree.toFloat()
            }
            if (currBlurRadius.toFloat() == to) notStart = true

            alphaAnimator.setFloatValues(
                currBlurRadius.toFloat() / 10,
                to / 10
            )
        } else {
            // 普通透明度动画
            val to = when (type) {
                HomeHandleState.HOME -> 1 - (onHomeSettings.transDegree.toFloat() / 100)
                HomeHandleState.NORMAL -> 1 - (normalSettings.transDegree.toFloat() / 100)
                else -> 1 - (pressedSettings.transDegree.toFloat() / 100)
            }
            if (mHomeHandle.alpha == to) notStart = true
            alphaAnimator.setFloatValues(
                mHomeHandle.alpha,
                to
            )
        }
        alphaAnimator.duration = duration

        if (!notStart) {
            mHandler?.removeCallbacks(opacityHomeHandleRunnable)
            mHandler?.post(opacityHomeHandleRunnable)
        }

        when (type) {
            HomeHandleState.NORMAL -> animateZoomTo(
                normalSettings.scaleX,
                normalSettings.scaleY,
                normalSettings.scaleAnimDuration
            )
            HomeHandleState.HOME -> animateZoomTo(
                onHomeSettings.scaleX,
                onHomeSettings.scaleY,
                onHomeSettings.scaleAnimDuration
            )
            else -> animateZoomTo(
                pressedSettings.scaleX,
                pressedSettings.scaleY,
                pressedSettings.scaleAnimDuration
            )
        }
    }

    private fun leaveHome() {
        if (!animEnabled) return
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
        if (!blurActive || !::mHomeHandle.isInitialized) return

        val mode = if (active) 0 else 1
        if (mHomeHandle.getMiBackgroundBlurModeCompat() == mode) return

        mHomeHandle.setMiBackgroundBlurModeCompat(mode)
    }

    /* ---------------------------------- 输入事件 ---------------------------------- */

    private fun onInputEvent(inputEvent: InputEvent) {
        if (inputEvent !is MotionEvent) return
        // 高频路径：只处理 DOWN / UP / CANCEL，以及触摸跟踪中的 MOVE，其余直接丢弃，
        // 不做对象拷贝与主线程入队。actionMasked/x/y 在回调线程内同步读取
        //（回调返回前事件对象有效），此后系统会回收原始事件，因此只把标量值带到主线程。
        val action = inputEvent.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> touchTracking = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touchTracking = false
        }
        // MOVE 用分发线程自己的 touchTracking 判定（不读主线程的 motionTriggered），
        // 避免 DOWN 尚未在主线程处理时首段 MOVE 被丢弃导致跟手跳变
        val shouldPass = when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
            MotionEvent.ACTION_MOVE -> touchTracking && followMoveEnabled
            else -> false
        }
        if (!shouldPass) return
        val x = inputEvent.x
        val y = inputEvent.y
        val eventTime = inputEvent.eventTime
        val handler = mHandler ?: return
        handler.post { runCatching { processInputEvent(action, x, y, eventTime) } }
    }

    private fun processInputEvent(action: Int, x: Float, y: Float, eventTime: Long) {
        if (!handleSupported || !::mHomeHandle.isInitialized) return
        // 运行时关闭「小白条动画」后不再响应按压/跟手（Hook 已安装但行为关闭）
        if (!animEnabled) {
            if (action == MotionEvent.ACTION_DOWN) motionTriggered = false
            return
        }
        // 非拖动会话的 MOVE 在入口直接丢弃，避免全屏滑动时每帧计算触发区
        if (action == MotionEvent.ACTION_MOVE && !motionTriggered) return
        if (action == MotionEvent.ACTION_DOWN
            && (mHomeHandle.alpha == 0f || mHomeHandle.scaleX <= 0f || mHomeHandle.scaleY <= 0f
                    || (mHomeHandle.windowVisibility != View.VISIBLE))
        ) {
            // 小白条透明时丢弃事件，同时清理可能残留的旧会话
            motionTriggered = false
            return
        }

        // 只有 DOWN 或非增强竖屏 MOVE 需要判定触发区；增强 MOVE / UP 不依赖，
        // 避免拖动时每帧做无谓的屏幕信息读取
        val needArea = action == MotionEvent.ACTION_DOWN ||
            (action == MotionEvent.ACTION_MOVE && orientation == 0 && !boostModeEnabled)
        var isNavigationBarArea = false
        if (needArea) {
            val ctx = mContext ?: return
            val screenRealHeight = getScreenRealHeight(ctx)
            val screenHeight = getScreenHeight(ctx)
            // 触发区：统一为 1.55×原始栏高——修改导航栏窗口高度不影响
            // 切换到多任务界面的触发范围，故增强与非增强保持一致
            val triggerHeight = origBarHeight * 1.55f
            isNavigationBarArea =
                if (!isAboveU && screenRealHeight - screenHeight > 1) {
                    y > screenHeight
                } else {
                    // U 以上：真实高度 - 触发区高度更准确
                    y > screenRealHeight - triggerHeight
                }
        }

        if (isNavigationBarArea && action == MotionEvent.ACTION_DOWN) {
            if (!mIsInHome || mHomeHandle.alpha != 0f) {
                opacityHomeHandle(HomeHandleState.PRESSED)
                animateHomeHandleXYToNormal(HomeHandleState.PRESSED)
            }
            baseX = x
            baseY = y
            downEventTime = eventTime
            motionTriggered = true
        } else if (action == MotionEvent.ACTION_DOWN) {
            // 新触摸落在导航栏外：清理可能残留的旧拖动会话，避免用过期基准乱写位移
            motionTriggered = false
        }

        // 跟手位移（基于 MIUI Extra）：
        // 竖屏非增强：仅在导航栏区域内跟 Y（系数 0.15，活动范围 ±2×原始栏高）
        if (isNavigationBarArea && action == MotionEvent.ACTION_MOVE && motionTriggered &&
            followMoveEnabled && !boostModeEnabled && orientation == 0
        ) {
            val offsetNeeded = -(baseY - y) * 0.15f + yOffset
            if (abs(offsetNeeded) < barHeight * 2 - 6) {
                mHomeHandle.translationY = offsetNeeded
            }
        }

        if (action == MotionEvent.ACTION_MOVE && motionTriggered && followMoveEnabled) {
            cancelHomeHandleXYAnim()
            if (boostModeEnabled && orientation == 0) {
                // 增强模式：活动范围限制在加高窗口内以保证完整显示，
                // 向上可用到窗口顶部，向下不超过屏幕底边
                val offsetNeeded = -(baseY - y) * 0.2f + yOffset
                val minY = yOffset - (barHeight - origBarHeight)
                val maxY = yOffset + origBarHeight / 2f
                mHomeHandle.translationY = offsetNeeded.coerceIn(minY, maxY)
            } else if (orientation != 0) {
                // 横屏小幅跟 Y
                val offsetNeeded = -(baseY - y) * 0.02f + yOffset
                if (abs(offsetNeeded) < barHeight / 2 + 6) {
                    mHomeHandle.translationY = offsetNeeded
                }
            }
            mHomeHandle.translationX = -(baseX - x) * 0.2f
        }

        if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && motionTriggered) {
            // 长按场景系统会在长按超时后发 CANCEL，此时应保持按下态直到手指抬起；
            // 若 CANCEL 在长按时长之前到达（多指 / 窗口抢占等真取消），则正常回弹
            if (action == MotionEvent.ACTION_CANCEL &&
                eventTime - downEventTime >= ViewConfiguration.getLongPressTimeout()
            ) {
                return
            }
            val eventType = if (!mIsInHome) HomeHandleState.NORMAL else HomeHandleState.HOME
            opacityHomeHandle(eventType)
            animateHomeHandleXYToNormal(eventType)
            motionTriggered = false
        }
    }

    private fun onUserPresent() {
        val observer = topActivityObserver ?: return
        val currentTopActivity = observer.getObjectFieldCompat("mTopActivity") as? ComponentName ?: return

        if (currentTopActivity.packageName == "com.miui.home") {
            runOnMain {
                mIsInHome = true
                enterHome()
            }
        }
    }

    /* ----------------------------------- Hook ----------------------------------- */

    @SuppressLint("DiscouragedApi")
    private fun hookNavigationBarInflaterView() {
        val clazz = Class.forName(NAVIGATION_BAR_INFLATER_VIEW, false, classLoader)

        if (!isAboveU) {
            module.hook(
                clazz.getDeclaredMethod(
                    "createView",
                    String::class.java,
                    ViewGroup::class.java,
                    android.view.LayoutInflater::class.java
                )
            ).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val str = chain.getArg(0) as? String ?: return@runCatching
                    if ("home_handle" == extractButton(str)) {
                        mHomeHandleId = (result as? View)?.id ?: -1
                    }
                }
                result
            }
        }

        module.hook(clazz.getDeclaredConstructor(Context::class.java, android.util.AttributeSet::class.java))
            .intercept { chain ->
                chain.proceed()
                runCatching {
                    mContext = chain.getArg(0) as Context
                    if (mHandler == null) {
                        mHandler = Handler(Looper.getMainLooper())
                    }

                    // 输入监听初始化失败时只禁用动画，避免异常冒泡导致 SystemUI 崩溃
                    runCatching {
                        ChenInputEventDispatcher.init(mContext!!, classLoader)
                    }.onFailure {
                        module.log(
                            Log.ERROR,
                            MainHook.TAG,
                            "Failed to init input dispatcher, home handle animation disabled",
                            it
                        )
                    }

                    // 只注册一次输入监听（导航栏重建时不再重复添加）
                    if (ChenInputEventDispatcher.isInited() && inputEventListener == null) {
                        val listener: (InputEvent) -> Unit = { event -> onInputEvent(event) }
                        inputEventListener = listener
                        ChenInputEventDispatcher.registerInputEventListener(listener)
                        module.log(Log.INFO, MainHook.TAG, "ChenInputEventDispatcher registered!")
                    }

                    // 只注册一次广播接收器；Android 14+ 必须显式指定导出标志
                    if (broadcastReceiver == null) {
                        val eventListener = object : BroadcastReceiver() {
                            override fun onReceive(context: Context?, intent: Intent?) {
                                runCatching {
                                    when (intent?.action) {
                                        Intent.ACTION_USER_PRESENT -> onUserPresent()
                                        "chen.action.home.blur.state.switched" ->
                                            onHomeBlurChanged(intent.getBooleanExtra("active", false))

                                        ACTION_CONFIG_CHANGED -> settingsDirty = true
                                    }
                                }
                            }
                        }
                        broadcastReceiver = eventListener

                        val eventFilter = IntentFilter("chen.action.home.blur.state.switched")
                        eventFilter.addAction(Intent.ACTION_USER_PRESENT)
                        eventFilter.addAction(ACTION_CONFIG_CHANGED)
                        runCatching {
                            ContextCompat.registerReceiver(
                                mContext!!,
                                eventListener,
                                eventFilter,
                                ContextCompat.RECEIVER_EXPORTED
                            )
                        }.onFailure {
                            module.log(Log.ERROR, MainHook.TAG, "registerReceiver failed", it)
                        }
                    }

                    updateSettings(true)
                }.onFailure {
                    module.log(Log.ERROR, MainHook.TAG, "NavigationBarInflaterView constructor hook failed", it)
                }
                null
            }

        module.hook(clazz.getDeclaredMethod("inflateLayout", String::class.java)).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                // 初始化小白条状态
                val mHorizontal = chain.thisObject.getObjectFieldCompat("mHorizontal") as? FrameLayout
                if (mHorizontal == null) {
                    handleSupported = false
                    return@intercept result
                }
                if (isAboveU && mHomeHandleId == -1) {
                    val ctx = mContext
                    if (ctx != null) {
                        mHomeHandleId = ctx.resources.getIdentifier("home_handle", "id", ctx.packageName)
                    }
                }

                val handle = mHorizontal.findViewById<View>(mHomeHandleId)
                val navBarMode = chain.thisObject.getIntFieldCompat("mNavBarMode")
                if (navBarMode != 2 || handle == null) {
                    // 不支持（虚拟键模式 / 未找到 home_handle）：禁用动画相关逻辑
                    handleSupported = false
                    if (!virtualModeToastShown) {
                        virtualModeToastShown = true
                        Toast.makeText(
                            mContext,
                            "MIUINavBar: home handle animation is not supported in current navigation mode",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@intercept result
                }
                handleSupported = true
                mHomeHandle = handle
                handleMiBlurSupported = runCatching { handle.isSupportMiBlur() }.getOrDefault(false)

                // 窗口加高 / 重建导致布局变化后重新校准增强模式的静止位置
                handle.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    recalibrateIfBoost()
                }

                // 动画到预设值
                if (blurActive) {
                    // 模糊模式
                    mHomeHandle.alpha = if (mIsInHome) 0f else 1f
                }

                updateSettings(true)

                // 异步执行：按当前所在界面选择目标状态（桌面状态不应被拉回 NORMAL）
                mHandler?.post {
                    runCatching {
                        if (!handleSupported) return@runCatching
                        val state = if (mIsInHome) HomeHandleState.HOME else HomeHandleState.NORMAL
                        opacityHomeHandle(state)
                        animateHomeHandleXYToNormal(state)
                        animateZoomTo(
                            if (state == HomeHandleState.HOME) onHomeSettings.scaleX else normalSettings.scaleX,
                            if (state == HomeHandleState.HOME) onHomeSettings.scaleY else normalSettings.scaleY,
                            if (state == HomeHandleState.HOME) {
                                onHomeSettings.scaleAnimDuration
                            } else {
                                normalSettings.scaleAnimDuration
                            }
                        )
                    }
                }
            }.onFailure {
                handleSupported = false
                module.log(Log.ERROR, MainHook.TAG, "inflateLayout hook failed", it)
            }
            result
        }
    }

    private fun hookBarLayoutParams() {
        val clazz = Class.forName(NAVIGATION_BAR, false, classLoader)

        module.hook(clazz.getDeclaredMethod("getBarLayoutParamsForRotation", java.lang.Integer.TYPE))
            .intercept { chain ->
                val result = chain.proceed() as WindowManager.LayoutParams
                val orientationFor = chain.getArg(0) as Int
                var heightDoubled = false
                runCatching {
                    if (chain.thisObject.getIntFieldCompat("mNavBarMode") != 2) {
                        // 仅还原曾由增强模式加倍的高度，避免把当前模式（如三键栏）的真实高度覆盖
                        if (origBarHeight > 0 && result.height == origBarHeight * 2) {
                            result.height = origBarHeight
                        }
                        return@intercept result
                    }

                    if (orientationFor == 0) {
                        origBarHeight = result.height
                    }

                    updateSettings()

                    // 增强模式：窗口高度 ×2，insets 分离由下方分支处理
                    if (boostModeEnabled && orientationFor == 0) {
                        result.height *= 2
                        heightDoubled = true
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
                    } else if (boostModeEnabled && orientationFor == 0) {
                        // 窗口加高部分不计入应用可用区 inset，应用仍只预留原始栏高（仅竖屏加高时生效）
                        inset = if (isAboveU) {
                            Insets.of(inset.left, inset.top, inset.right, origBarHeight)
                        } else {
                            Insets.of(inset.left, result.height - origBarHeight, inset.right, 0)
                        }
                    }

                    if (orientationFor == 0) {
                        barHeight = result.height
                    }

                    // 窗口高度变化 / 旋转后重新校准静止位置（不在 MOVE 中累加）
                    if (boostModeEnabled && orientationFor == 0) {
                        mHandler?.post { recalibrateIfBoost() }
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
                }.onFailure {
                    // 失败时回滚已加倍的高度，避免窗口高度与 inset 不一致
                    if (heightDoubled) result.height /= 2
                    module.log(Log.ERROR, MainHook.TAG, "getBarLayoutParamsForRotation hook failed", it)
                }
                result
            }
    }

    private fun hookNavigationBarReposition() {
        val clazz = Class.forName(NAVIGATION_BAR, false, classLoader)

        module.hook(clazz.getDeclaredMethod("repositionNavigationBar", java.lang.Integer.TYPE))
            .intercept { chain ->
                runCatching {
                    orientation = chain.getArg(0) as Int
                    if (blurActive && handleSupported && ::mHomeHandle.isInitialized) {
                        val mode = if (orientation == 0) 1 else 0
                        mHomeHandle.setMiBackgroundBlurModeCompat(mode)
                    }
                }.onFailure {
                    module.log(Log.ERROR, MainHook.TAG, "repositionNavigationBar hook failed", it)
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
                module.log(Log.ERROR, MainHook.TAG, "topActivity hook failed", it)
            }
            result
        }
    }

    private fun hookNavigationHandle() {
        val clazz = Class.forName(NAVIGATION_HANDLE, false, classLoader)
        module.hook(clazz.getDeclaredMethod("setDarkIntensity", java.lang.Float.TYPE))
            .intercept { chain ->
                runCatching {
                    if (mDarkColor == -1) {
                        mDarkColor = chain.thisObject.getIntFieldCompat("mDarkColor")
                        mLightColor = chain.thisObject.getIntFieldCompat("mLightColor")
                    } else {
                        chain.thisObject.setIntFieldCompat("mDarkColor", mDarkColor)
                        chain.thisObject.setIntFieldCompat("mLightColor", mLightColor)
                    }
                }.onFailure {
                    module.log(Log.ERROR, MainHook.TAG, "setDarkIntensity hook failed", it)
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
            runCatching {
                // 忽略状态栏过渡；运行时关闭沉浸总开关后也不再生效
                forceZero = noSpace &&
                    !statusBarCls.isInstance(chain.thisObject) &&
                    (chain.getArg(0) as Int) in 1..4
            }
            if (forceZero) {
                chain.proceed(arrayOf(0, chain.getArg(1)))
            } else {
                chain.proceed()
            }
        }
    }

    /* ---------------------------------- 反射辅助 ---------------------------------- */

    // 反射查找结果缓存：Field/Method 解析（层级遍历 + 访问检查）开销在 setDarkIntensity、
    // insets 处理等中频路径上不可忽略，同一进程内类加载器不变，缓存安全。
    private val fieldCache = java.util.concurrent.ConcurrentHashMap<Pair<Class<*>, String>, Field>()
    private val methodCache =
        java.util.concurrent.ConcurrentHashMap<Triple<Class<*>, String, List<Class<*>>>, java.lang.reflect.Method>()

    private fun findFieldCompat(clazz: Class<*>, name: String): Field =
        fieldCache.getOrPut(clazz to name) {
            var c: Class<*>? = clazz
            while (c != null) {
                try {
                    return@getOrPut c.getDeclaredField(name).apply { isAccessible = true }
                } catch (_: NoSuchFieldException) {
                    c = c.superclass
                }
            }
            throw NoSuchFieldException("${clazz.name}#$name")
        }

    private fun findMethodCompat(clazz: Class<*>, name: String, vararg parameterTypes: Class<*>): java.lang.reflect.Method =
        methodCache.getOrPut(Triple(clazz, name, parameterTypes.toList())) {
            var c: Class<*>? = clazz
            while (c != null) {
                try {
                    return@getOrPut c.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
                } catch (_: NoSuchMethodException) {
                    c = c.superclass
                }
            }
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

    @Volatile
    private var sRealSizes = arrayOfNulls<Point>(2)

    private fun getScreenRealHeight(context: Context): Int {
        val configOrientation = context.resources?.configuration?.orientation
        val index = if (configOrientation == 1) 0 else 1
        var point = sRealSizes[index]
        if (point == null) {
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
            }
        }
        return point?.y ?: 0
    }

    private fun extractButton(str: String): String {
        return if (!str.contains("[")) str else str.substring(0, str.indexOf("["))
    }
}
