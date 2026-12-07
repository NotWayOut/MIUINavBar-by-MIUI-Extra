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
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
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

    private var settingsDirty = true

    private var prefsHasFileChanged: java.lang.reflect.Method? = null
    private var prefsReloadMethod: java.lang.reflect.Method? = null
    private var prefsReflectResolved = false
    private var lastPrefsCheckElapsed = 0L

    private var mContext: Context? = null
    private var mHandler: Handler? = null

    private lateinit var mHomeHandle: View

    private var mHomeHandleId = -1
    private var origBarHeight = 0
    private var barHeight = 0
    private var useMiBlur = false
    private var mLightColor = -1
    private var mDarkColor = -1
    private var orientation = 0
    private var forceAlphaAtHome = false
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
        if (!useMiBlur || !mHomeHandle.isSupportMiBlur()) {
            // 非模糊模式：动画过程中调整透明度
            mHomeHandle.alpha = it.animatedValue as Float
        } else {
            // 模糊模式：调整模糊半径
            currBlurRadius = (it.animatedValue as Float).toInt() * 10
            // setRadius 开销较大，仅在变化时调用
            if (currBlurRadius != lastBlurRadius) {
                mHomeHandle.setMiBackgroundBlurRadius(currBlurRadius)
            }
            lastBlurRadius = currBlurRadius
        }
    }

    fun hook() {
        MiBlurCompatUtils.classLoader = classLoader

        // 部分框架的远程首选项不支持变更监听，注册失败时退化为按需 reload
        runCatching {
            prefs.registerOnSharedPreferenceChangeListener { _, _ -> settingsDirty = true }
        }

        // 沉浸式手势栏是本模块总开关（MainHook 已校验），最小路径只挂 insets Hook；
        // 小白条动画是可选子功能，关闭时完全不安装动画/输入监听相关 Hook
        updateSettings(true)
        hookBarLayoutParams()
        if (prefs.getBoolean(KEY_HOME_HANDLE_ANIM, false)) {
            hookNavigationBarReposition()
            hookNavigationBarInflaterView()
            hookTopActivityChanged()
            hookNavigationHandle()
            hookBarTransitions()
        }
    }

    /* ---------------------------------- 配置读取 ---------------------------------- */

    private fun updateSettings(force: Boolean = false) {
        refreshPrefsIfChanged()
        if (force || settingsDirty) {
            settingsDirty = false
            normalSettings = HomeHandleSettings.from(prefs, HomeHandleState.NORMAL)
            pressedSettings = HomeHandleSettings.from(prefs, HomeHandleState.PRESSED)
            onHomeSettings = HomeHandleSettings.from(prefs, HomeHandleState.HOME)

            useMiBlur = prefs.getBoolean(KEY_HOME_HANDLE_BLUR_EFFECT, false)
            forceAlphaAtHome = prefs.getBoolean(KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME, false)
            noSpace = prefs.getBoolean(KEY_HOME_HANDLE_NO_SPACE, true)
            animEnabled = prefs.getBoolean(KEY_HOME_HANDLE_ANIM, false)

            val followWasEnabled = followMoveEnabled
            followMoveEnabled = animEnabled && prefs.getBoolean(KEY_HOME_HANDLE_FOLLOW_MOVE, false)
            // 动画增强是跟手位移的子功能：跟手关闭时整个增强逻辑（窗口、insets、
            // 位置补偿、触发区、拖动范围）全部失效
            boostModeEnabled = followMoveEnabled &&
                prefs.getBoolean(KEY_HOME_HANDLE_ANIM_TURBO_MODE, false)
            // 关闭跟手位移时立即结束可能残留的拖动会话并回弹归位
            if (followWasEnabled && !followMoveEnabled) {
                motionTriggered = false
                mHandler?.post {
                    runCatching {
                        if (::normalSettings.isInitialized) {
                            animateHomeHandleXYToNormal(
                                if (mIsInHome) HomeHandleState.HOME else HomeHandleState.NORMAL
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * 热更新配置的兜底路径。
     *
     * 正常情况下配置变更由设置页广播（[ACTION_CONFIG_CHANGED]）触发，几乎零开销；
     * 这里仅以低频（2 秒）检查文件变化，兼容广播未能送达的框架，避免每次触摸都做文件 stat。
     */
    private fun refreshPrefsIfChanged() {
        if (settingsDirty) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastPrefsCheckElapsed < 2000L) return
        lastPrefsCheckElapsed = now

        if (!prefsReflectResolved) {
            prefsReflectResolved = true
            prefsHasFileChanged = runCatching {
                prefs.javaClass.getMethod("hasFileChanged")
            }.getOrNull()
            prefsReloadMethod = runCatching {
                prefs.javaClass.getMethod("reload")
            }.getOrNull()
        }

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
        if (!this::zoomXAnimator.isInitialized) {
            zoomXAnimator = ValueAnimator()
            zoomYAnimator = ValueAnimator()
            zoomXAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)
            zoomYAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)

            zoomXAnimator.addUpdateListener {
                mHomeHandle.scaleX = it.animatedValue as Float
            }
            zoomYAnimator.addUpdateListener {
                mHomeHandle.scaleY = it.animatedValue as Float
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
        if (!this::xAnimator.isInitialized) {
            xAnimator = ValueAnimator()
            xAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)
        }
        xAnimator.duration = duration
        xAnimator.setFloatValues(mHomeHandle.translationX, offset)

        xAnimator.addUpdateListener {
            mHomeHandle.translationX = it.animatedValue as Float
        }
        xAnimator.start()
    }

    private fun animateHomeHandleY(duration: Long, offset: Float) {
        if (!this::yAnimator.isInitialized) {
            yAnimator = ValueAnimator()
            yAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)

            yAnimator.addUpdateListener {
                mHomeHandle.translationY = it.animatedValue as Float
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
        if (!::mHomeHandle.isInitialized || mHomeHandle.height <= 0) return 0f
        val ctx = mContext ?: return 0f
        val screenHeight = getScreenRealHeight(ctx)
        if (screenHeight <= 0) return 0f
        val loc = IntArray(2)
        mHomeHandle.getLocationOnScreen(loc)
        val layoutTopOnScreen = loc[1] - mHomeHandle.translationY
        val handleBottomInView = pillBottomInView()
        return screenHeight - BOOST_BOTTOM_MARGIN_PX - layoutTopOnScreen - handleBottomInView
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

    private fun opacityTo(to: Float, duration: Long) {
        if (!this::alphaAnimator.isInitialized) {
            alphaAnimator = ValueAnimator()
        }
        if (alphaAnimator.isRunning) alphaAnimator.end()

        alphaAnimator.duration = duration
        alphaAnimator.setFloatValues(mHomeHandle.alpha, to)

        if (currBlurRadius != 0) {
            currBlurRadius = 0
            mHomeHandle.setMiBackgroundBlurRadius(currBlurRadius)
            mHomeHandle.setMiBackgroundBlurModeCompat(0)
        }
        alphaAnimator.removeAllListeners()
        alphaAnimator.addUpdateListener {
            mHomeHandle.alpha = it.animatedValue as Float
        }
        alphaAnimator.start()
    }

    private fun opacityHomeHandle(type: HomeHandleState) {
        var notStart = false
        updateSettings()

        if (!this::alphaAnimator.isInitialized) {
            alphaAnimator = ValueAnimator()
            alphaAnimator.addUpdateListener(doOnOpacityUpdate)
        }

        if (forceAlphaAtHome && useMiBlur && type == HomeHandleState.HOME) {
            // 桌面下强制使用透明度动画
            opacityTo(1 - (onHomeSettings.transDegree.toFloat() / 100), onHomeSettings.alphaAnimDuration)
            animateZoomTo(onHomeSettings.scaleX, onHomeSettings.scaleY, onHomeSettings.scaleAnimDuration)
            return
        }

        if (alphaAnimator.isRunning) {
            if (type == HomeHandleState.HOME) {
                alphaAnimator.cancel()
            } else {
                alphaAnimator.doOnEnd {
                    it.removeAllListeners()
                    alphaAnimator.addUpdateListener(doOnOpacityUpdate)
                    opacityHomeHandle(type)
                }
                return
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

        if (useMiBlur) {
            if (mHomeHandle.isSupportMiBlur() && mHomeHandle.getMiBackgroundBlurModeCompat() == 0 && orientation == 0) {
                mHomeHandle.alpha = 1f
                mHomeHandle.setMiBackgroundBlurModeCompat(1)
                mHomeHandle.setMiViewBlurMode(2)
                mHomeHandle.setMiBackgroundBlurRadius(normalSettings.transDegree)
                mHomeHandle.setPassWindowBlurEnabledCompat(true)

                alphaAnimator.doOnEnd {
                    if (currBlurRadius == 0) {
                        // 半径为 0 时清除模糊
                        mHomeHandle.setMiBackgroundBlurModeCompat(0)
                    }
                }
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
            if (mHomeHandle.isSupportMiBlur() && mHomeHandle.getPassWindowBlurEnabled()) {
                mHomeHandle.setMiBackgroundBlurRadius(0)
                mHomeHandle.setPassWindowBlurEnabledCompat(false)
            }
        }

        if (useMiBlur) {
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
        opacityHomeHandle(HomeHandleState.NORMAL)
        animateHomeHandleXYToNormal(HomeHandleState.NORMAL)
    }

    private fun enterHome() {
        // 透明度动画在当前手势释放后再执行
        if (!motionTriggered) {
            opacityHomeHandle(HomeHandleState.HOME)
            animateHomeHandleXYToNormal(HomeHandleState.HOME)
        }
    }

    private fun onHomeBlurChanged(active: Boolean) {
        if (!useMiBlur) return

        val mode = if (active) 0 else 1
        if (mHomeHandle.getMiBackgroundBlurModeCompat() == mode) return

        mHomeHandle.setMiBackgroundBlurModeCompat(mode)
    }

    /* ---------------------------------- 输入事件 ---------------------------------- */

    private fun onInputEvent(inputEvent: InputEvent) {
        if (inputEvent !is MotionEvent) return
        // 高频路径：只处理 DOWN/UP，以及跟手拖动会话中的 MOVE，其余直接丢弃，
        // 不做对象拷贝与主线程入队。actionMasked/x/y 在回调线程内同步读取
        //（回调返回前事件对象有效），此后系统会回收原始事件，因此只把标量值带到主线程。
        val action = inputEvent.actionMasked
        val dragSession = motionTriggered && followMoveEnabled
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_UP
            && action != MotionEvent.ACTION_CANCEL
            && !(action == MotionEvent.ACTION_MOVE && dragSession)
        ) return
        if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && !motionTriggered) return
        val x = inputEvent.x
        val y = inputEvent.y

        mHandler?.post {
            if (action == MotionEvent.ACTION_DOWN
                && (mHomeHandle.alpha == 0f || mHomeHandle.scaleX <= 0f || mHomeHandle.scaleY <= 0f
                        || (mHomeHandle.windowVisibility != View.VISIBLE))
            ) {
                // 小白条透明时丢弃事件
                return@post
            }

            val screenRealHeight = getScreenRealHeight(mContext!!)
            val screenHeight = getScreenHeight(mContext!!)
            // 触发区：统一为 1.5×原始栏高——修改导航栏窗口高度不影响
            // 切换到多任务界面的触发范围，故增强与非增强保持一致
            val triggerHeight = origBarHeight * 1.5f
            val isNavigationBarArea: Boolean =
                if (!isAboveU && screenRealHeight - screenHeight > 1) {
                    y > screenHeight
                } else {
                    // U 以上：真实高度 - 触发区高度更准确
                    y > screenRealHeight - triggerHeight
                }

            if (isNavigationBarArea && action == MotionEvent.ACTION_DOWN) {
                if (!mIsInHome || mHomeHandle.alpha != 0f) {
                    opacityHomeHandle(HomeHandleState.PRESSED)
                    animateHomeHandleXYToNormal(HomeHandleState.PRESSED)
                }
                baseX = x
                baseY = y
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
                val eventType = if (!mIsInHome) HomeHandleState.NORMAL else HomeHandleState.HOME
                opacityHomeHandle(eventType)
                animateHomeHandleXYToNormal(eventType)
                motionTriggered = false
            }
        }
    }

    private fun onUserPresent() {
        if (topActivityObserver == null) return

        val currentTopActivity = topActivityObserver!!.getObjectFieldCompat("mTopActivity") as ComponentName

        if (currentTopActivity.packageName == "com.miui.home") enterHome()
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
                val str = chain.getArg(0) as String
                if ("home_handle" == extractButton(str)) {
                    mHomeHandleId = (result as View).id
                }
                result
            }
        }

        module.hook(clazz.getDeclaredConstructor(Context::class.java, android.util.AttributeSet::class.java))
            .intercept { chain ->
                chain.proceed()
                mContext = chain.getArg(0) as Context
                mHandler = Handler(Looper.getMainLooper())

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
                updateSettings(true)

                if (ChenInputEventDispatcher.isInited()) {
                    ChenInputEventDispatcher.registerInputEventListener { onInputEvent(it) }
                    module.log(Log.INFO, MainHook.TAG, "ChenInputEventDispatcher registered!")
                }

                // 注册桌面模糊状态变化监听
                val eventListener = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        when (intent?.action) {
                            Intent.ACTION_USER_PRESENT -> onUserPresent()
                            "chen.action.home.blur.state.switched" ->
                                onHomeBlurChanged(intent.getBooleanExtra("active", false))

                            ACTION_CONFIG_CHANGED -> settingsDirty = true
                        }
                    }
                }

                val eventFilter = IntentFilter("chen.action.home.blur.state.switched")
                eventFilter.addAction(Intent.ACTION_USER_PRESENT)
                eventFilter.addAction(ACTION_CONFIG_CHANGED)
                mContext!!.registerReceiver(eventListener, eventFilter)
                null
            }

        module.hook(clazz.getDeclaredMethod("inflateLayout", String::class.java)).intercept { chain ->
            val result = chain.proceed()
            // 初始化小白条状态
            val mHorizontal = chain.thisObject.getObjectFieldCompat("mHorizontal") as FrameLayout
            if (isAboveU && mHomeHandleId == -1) {
                mHomeHandleId = mContext!!.resources.getIdentifier("home_handle", "id", mContext!!.packageName)
            }

            mHomeHandle = mHorizontal.findViewById(mHomeHandleId)

            if (chain.thisObject.getIntFieldCompat("mNavBarMode") != 2) {
                // 不支持，使用 stub view 防止崩溃
                mHomeHandle = TextView(mContext)
                Toast.makeText(
                    mContext,
                    "MIUI Extra: Please disable Home Handle Anim on Virtual Key Mode !! * 3",
                    Toast.LENGTH_LONG
                ).show()
            }

            // 动画到预设值
            if (useMiBlur && mHomeHandle.isSupportMiBlur()) {
                // 模糊模式
                mHomeHandle.alpha = if (mIsInHome) 0f else 1f
            }

            updateSettings(true)

            // 异步执行
            mHandler?.post {
                opacityHomeHandle(HomeHandleState.NORMAL)
                animateHomeHandleXYToNormal(HomeHandleState.NORMAL)
                animateZoomTo(
                    normalSettings.scaleX,
                    normalSettings.scaleY,
                    normalSettings.scaleAnimDuration
                )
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

                if (chain.thisObject.getIntFieldCompat("mNavBarMode") != 2) {
                    if (origBarHeight > 0) {
                        result.height = origBarHeight
                    }
                    return@intercept result
                }

                if (orientationFor == 0) {
                    origBarHeight = result.height
                }

                updateSettings()

                // 增强模式：窗口高度 ×2（保留），insets 分离由下方分支处理
                if (boostModeEnabled && orientationFor == 0) {
                    result.height *= 2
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
                        Insets.of(inset.left, result.height, inset.right, 0)
                    }
                } else if (boostModeEnabled) {
                    // 窗口加高部分不计入应用可用区 inset，应用仍只预留原始栏高
                    inset = if (isAboveU) {
                        Insets.of(inset.left, inset.top, inset.right, origBarHeight)
                    } else {
                        Insets.of(inset.left, result.height - origBarHeight, inset.right, 0)
                    }
                }

                if (orientationFor == 0) {
                    barHeight = result.height
                }

                // 布局完成 / 窗口高度变化 / 旋转后重新校准静止位置（不在 MOVE 中累加）
                if (boostModeEnabled && orientationFor == 0) {
                    mHandler?.post {
                        runCatching {
                            if (!::mHomeHandle.isInitialized) return@runCatching
                            yOffset = restOffsetForCurrentState() + boostBaseY()
                            val animating = this::yAnimator.isInitialized && yAnimator.isRunning
                            if (!animating) mHomeHandle.translationY = yOffset
                        }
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
                result
            }
    }

    private fun hookNavigationBarReposition() {
        val clazz = Class.forName(NAVIGATION_BAR, false, classLoader)

        module.hook(clazz.getDeclaredMethod("repositionNavigationBar", java.lang.Integer.TYPE))
            .intercept { chain ->
                orientation = chain.getArg(0) as Int
                val mode = if (orientation == 0) 1 else 0

                if (useMiBlur) {
                    mHomeHandle.setMiBackgroundBlurModeCompat(mode)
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
            if (topActivityObserver == null) topActivityObserver = chain.thisObject

            val currentTopActivity =
                chain.thisObject.getObjectFieldCompat("mTopActivity") as ComponentName

            val mInSmallWindow = chain.thisObject.getObjectFieldCompat("mInSmallWindow") as? Boolean == true

            if (mLastInSmallWindow == mInSmallWindow && mLastTopActivity == currentTopActivity) {
                return@intercept result
            }
            mLastInSmallWindow = mInSmallWindow
            mLastTopActivity = currentTopActivity

            val intent = Intent("chen.action.top_activity.switched")
            intent.`package` = "com.miui.home"
            val mUtilsContext = chain.thisObject.getObjectFieldCompat("mContext") as Context

            if (currentTopActivity.packageName == "com.miui.home") {
                intent.putExtra("isEnteredHome", true)
                mIsInHome = true
                enterHome()
            } else {
                intent.putExtra("isEnteredHome", false)
                mIsInHome = false
                leaveHome()
            }
            mUtilsContext.sendBroadcast(intent)
            result
        }
    }

    private fun hookNavigationHandle() {
        val clazz = Class.forName(NAVIGATION_HANDLE, false, classLoader)
        module.hook(clazz.getDeclaredMethod("setDarkIntensity", java.lang.Float.TYPE))
            .intercept { chain ->
                if (mDarkColor == -1) {
                    mDarkColor = chain.thisObject.getIntFieldCompat("mDarkColor")
                    mLightColor = chain.thisObject.getIntFieldCompat("mLightColor")
                } else {
                    chain.thisObject.setIntFieldCompat("mDarkColor", mDarkColor)
                    chain.thisObject.setIntFieldCompat("mLightColor", mLightColor)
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
            // 忽略状态栏过渡
            if (statusBarCls.isInstance(chain.thisObject)) {
                return@intercept chain.proceed()
            }

            val mode = chain.getArg(0) as Int
            if (mode in 1..4) {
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

    private var sRealSizes = arrayOfNulls<Point>(2)

    private fun getScreenRealHeight(context: Context): Int {
        var orientation = context.resources?.configuration?.orientation
        orientation = if (orientation == 1) 0 else 1
        if (sRealSizes[orientation] == null) {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            val display = windowManager.defaultDisplay
            val point = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(point)
            sRealSizes[orientation] = point
        }
        return sRealSizes[orientation]?.y ?: getScreenRealHeight(context)
    }

    private fun extractButton(str: String): String {
        return if (!str.contains("[")) str else str.substring(0, str.indexOf("["))
    }
}

/** ValueAnimator 结束回调（替代 androidx.core.animation.doOnEnd） */
private inline fun ValueAnimator.doOnEnd(crossinline block: (Animator) -> Unit) {
    addListener(object : AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: Animator) {
            block(animation)
        }
    })
}
