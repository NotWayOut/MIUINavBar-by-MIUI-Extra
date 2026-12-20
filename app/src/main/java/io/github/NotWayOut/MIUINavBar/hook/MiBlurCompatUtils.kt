package io.github.NotWayOut.MIUINavBar.hook

import android.content.Context
import android.view.View
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * MIUI 高级材质（模糊）兼容调用。
 *
 * 小白条的 setMiBackgroundBlurMode / setMiBackgroundBlurRadius / setMiViewBlurMode 等
 * 方法由 MIUI 框架动态添加到 View 上（非公开 API），需通过反射调用。
 *
 * 所有调用均为安全封装：查找结果缓存（含失败结果），ROM 不支持、方法缺失或
 * 目标 View 不是 MIUI 的 NavigationHandle 时静默降级为 no-op / 默认值，绝不抛异常。
 */
object MiBlurCompatUtils {

    @Volatile
    var classLoader: ClassLoader? = null

    @Volatile
    private var miBlurCompatClassResolved = false
    @Volatile
    private var miBlurCompatClassCache: Class<*>? = null

    private val miBlurCompatClass: Class<*>?
        get() {
            if (!miBlurCompatClassResolved) {
                miBlurCompatClassCache = runCatching {
                    Class.forName("com.miui.systemui.util.MiBlurCompat", false, classLoader)
                }.getOrNull()
                miBlurCompatClassResolved = true
            }
            return miBlurCompatClassCache
        }

    private val methodCache = ConcurrentHashMap<String, Method>()
    private val missingMethods: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 按名字与参数类型查找方法（包含父类），结果缓存；找不到返回 null */
    private fun findMethodOrNull(clazz: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? {
        val key = clazz.name + "#" + name + "(" + parameterTypes.joinToString(",") { it.name } + ")"
        methodCache[key]?.let { return it }
        if (key in missingMethods) return null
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
        return null
    }

    fun View.setPassWindowBlurEnabledCompat(enable: Boolean) {
        val cls = miBlurCompatClass ?: return
        runCatching {
            findMethodOrNull(cls, "setPassWindowBlurEnabledCompat", View::class.java, java.lang.Boolean.TYPE)
                ?.invoke(null, this, enable)
        }
    }

    fun View.getPassWindowBlurEnabled(): Boolean = runCatching {
        findMethodOrNull(javaClass, "getPassWindowBlurEnabled")?.invoke(this) as? Boolean ?: false
    }.getOrDefault(false)

    fun View.setMiBackgroundBlurModeCompat(mode: Int) {
        runCatching {
            findMethodOrNull(javaClass, "setMiBackgroundBlurMode", java.lang.Integer.TYPE)?.invoke(this, mode)
        }
    }

    fun View.getMiBackgroundBlurModeCompat(): Int = runCatching {
        findMethodOrNull(javaClass, "getMiBackgroundBlurMode")?.invoke(this) as? Int ?: -1
    }.getOrDefault(-1)

    fun View.setMiBackgroundBlurRadius(radius: Int) {
        runCatching {
            findMethodOrNull(javaClass, "setMiBackgroundBlurRadius", java.lang.Integer.TYPE)?.invoke(this, radius)
        }
    }

    fun View.setMiViewBlurMode(mode: Int) {
        runCatching {
            findMethodOrNull(javaClass, "setMiViewBlurMode", java.lang.Integer.TYPE)?.invoke(this, mode)
        }
    }

    fun View.isSupportMiBlur(): Boolean = runCatching {
        val cls = miBlurCompatClass ?: return false
        findMethodOrNull(cls, "getBackgroundBlurOpened", Context::class.java)
            ?.invoke(null, context) as? Boolean ?: false
    }.getOrDefault(false)
}
