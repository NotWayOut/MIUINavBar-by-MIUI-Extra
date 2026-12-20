package io.github.NotWayOut.MIUINavBar.hook

import android.content.Context
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.InputEvent
import io.github.NotWayOut.MIUINavBar.MainHook
import java.lang.reflect.Proxy

/**
 * 输入事件监听器。
 *
 * 原实现基于 YukiHookAPI 的 toClass()，此处改为原生反射：
 * - Android U 及以上：通过 InputManagerGlobal.monitorGestureInput 注册 InputEventReceiver
 * - Android T：通过 MIUI 的 MiuiGestureMonitor 注册 Fod 触摸监听
 */
object ChenInputEventDispatcher {

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(InputEvent) -> Unit>()
    private val lock = Any()

    @Volatile
    private var inited = false
    private var mInputEventReceiver: Any? = null
    private var mInputMonitor: Any? = null
    private var mMiuiGestureMonitor: Any? = null
    private var mMiuiGestureListener: Any? = null

    private val isAboveU = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    fun isInited(): Boolean = inited

    fun init(context: Context, classLoader: ClassLoader) {
        synchronized(lock) {
            if (inited) return

            if (isAboveU) {
                var monitor: Any? = null
                var receiver: Any? = null
                try {
                    // Android U 直接注册监听器，因为 fod 监听器丢弃了部分接口
                    val inputEventReceiverCls =
                        Class.forName(
                            "com.android.systemui.shared.system.InputChannelCompat\$InputEventReceiver",
                            false,
                            classLoader
                        )
                    val inputEventListenerCls =
                        Class.forName(
                            "com.android.systemui.shared.system.InputChannelCompat\$InputEventListener",
                            false,
                            classLoader
                        )
                    val inputManagerGlobalCls =
                        Class.forName("android.hardware.input.InputManagerGlobal", false, classLoader)
                    val inputManager = inputManagerGlobalCls.getMethod("getInstance").invoke(null)
                    monitor = inputManager.javaClass
                        .getMethod("monitorGestureInput", String::class.java, Int::class.java)
                        .invoke(inputManager, "Chen-HomeHandle-Touch", context.display.displayId)
                    val inputChannel = monitor!!.javaClass.getMethod("getInputChannel").invoke(monitor)!!
                    val looper = context.mainLooper
                    val choreographer = Choreographer.getInstance()
                    val chenListener = Proxy.newProxyInstance(
                        classLoader,
                        arrayOf(inputEventListenerCls)
                    ) { _, _, args ->
                        val event = args?.getOrNull(0) as? InputEvent
                        if (event != null) notifyListeners(event)
                        null
                    }

                    receiver = createReceiver(
                        inputEventReceiverCls,
                        inputChannel,
                        looper,
                        choreographer,
                        chenListener,
                    )
                    mInputMonitor = monitor
                    mInputEventReceiver = receiver
                    inited = true
                    Log.i(MainHook.TAG, "[ChenInputEventDispatcher] init done on Android U+")
                } catch (t: Throwable) {
                    mInputMonitor = null
                    mInputEventReceiver = null
                    disposeReceiver(receiver)
                    disposeMonitor(monitor)
                    throw t
                }
                return
            }

            // Android T 使用 fod 触摸监听
            var monitor: Any? = null
            var listener: Any? = null
            try {
                val miuiGestureListenerClass =
                    Class.forName("com.android.keyguard.fod.MiuiGestureListener", false, classLoader)
                val miuiGestureMonitorClass =
                    Class.forName("com.android.keyguard.fod.MiuiGestureMonitor", false, classLoader)
                listener = Proxy.newProxyInstance(
                    classLoader,
                    arrayOf(miuiGestureListenerClass)
                ) { _, _, args ->
                    val event = args?.getOrNull(0) as? InputEvent
                    if (event != null) notifyListeners(event)
                    null
                }
                monitor = miuiGestureMonitorClass.getMethod("getInstance", Context::class.java)
                    .invoke(null, context)
                monitor.javaClass
                    .getMethod("registerPointerEventListener", miuiGestureListenerClass)
                    .invoke(monitor, listener)
                mMiuiGestureMonitor = monitor
                mMiuiGestureListener = listener
                inited = true
                Log.i(MainHook.TAG, "[ChenInputEventDispatcher] init on Android T (Legacy Fod Listener)")
            } catch (t: Throwable) {
                mMiuiGestureMonitor = null
                mMiuiGestureListener = null
                unregisterMiuiGesture(monitor, listener)
                throw t
            }
        }
    }

    /**
     * 构造 InputChannelCompat.InputEventReceiver。
     *
     * Android 15（V）起该构造器首位新增了 name 参数，部分 ROM 还会回移或调整参数，
     * 因此按实际构造器签名匹配参数，避免写死 SDK 判断导致参数数量不匹配而崩溃。
     */
    private fun createReceiver(
        cls: Class<*>,
        inputChannel: Any,
        looper: Looper,
        choreographer: Choreographer,
        listener: Any,
    ): Any {
        val constructor = cls.declaredConstructors.firstOrNull { candidate ->
            candidate.parameterTypes.any { it.isInstance(listener) } &&
                candidate.parameterTypes.all { type ->
                    type == String::class.java ||
                        type.name == "android.view.InputChannel" ||
                        type == Looper::class.java ||
                        type == Choreographer::class.java ||
                        type.isInstance(listener)
                }
        } ?: throw NoSuchMethodException("${cls.name} <init>")

        val args = constructor.parameterTypes.map { type ->
            when {
                type == String::class.java -> "ChenHomeHandleTouchHandler"
                type.name == "android.view.InputChannel" -> inputChannel
                type == Looper::class.java -> looper
                type == Choreographer::class.java -> choreographer
                type.isInstance(listener) -> listener
                else -> throw IllegalArgumentException("Unsupported parameter: $type")
            }
        }.toTypedArray()

        return constructor.apply { isAccessible = true }.newInstance(*args)
    }

    fun unregister() {
        synchronized(lock) {
            if (isAboveU) {
                disposeReceiver(mInputEventReceiver)
                disposeMonitor(mInputMonitor)
            } else {
                unregisterMiuiGesture(mMiuiGestureMonitor, mMiuiGestureListener)
            }
            mInputEventReceiver = null
            mInputMonitor = null
            mMiuiGestureMonitor = null
            mMiuiGestureListener = null
            inited = false
        }
    }

    private fun disposeReceiver(receiver: Any?) {
        if (receiver == null) return
        val disposed = runCatching {
            receiver.javaClass.getMethod("dispose").invoke(receiver)
        }.isSuccess
        if (!disposed) {
            runCatching {
                val inner = receiver.javaClass.getDeclaredField("mReceiver")
                    .apply { isAccessible = true }
                    .get(receiver) ?: return@runCatching
                inner.javaClass.getMethod("dispose").invoke(inner)
            }
        }
    }

    private fun disposeMonitor(monitor: Any?) {
        if (monitor == null) return
        runCatching { monitor.javaClass.getMethod("dispose").invoke(monitor) }
    }

    private fun unregisterMiuiGesture(monitor: Any?, listener: Any?) {
        if (monitor == null || listener == null) return
        val names = listOf("unregisterPointerEventListener", "removePointerEventListener")
        for (name in names) {
            val method = monitor.javaClass.methods.firstOrNull { candidate ->
                candidate.name == name && candidate.parameterCount == 1 &&
                    candidate.parameterTypes[0].isInstance(listener)
            } ?: continue
            runCatching { method.invoke(monitor, listener) }
            return
        }
    }

    private fun notifyListeners(inputEvent: InputEvent) {
        for (listener in listeners) {
            // 监听器异常不能进入框架输入派发链
            runCatching { listener.invoke(inputEvent) }
        }
    }

    fun registerInputEventListener(listener: (InputEvent) -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun unregisterInputEventListener(listener: (InputEvent) -> Unit) {
        listeners.remove(listener)
    }
}
