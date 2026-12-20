package io.github.NotWayOut.MIUINavBar

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

class App : Application(), XposedServiceHelper.OnServiceListener {

    companion object {
        /** 供 Compose 观察的服务绑定状态 */
        val serviceState = mutableStateOf<XposedService?>(null)

        @Volatile
        var mService: XposedService? = null
            private set

        private val serviceLock = Any()
        private val activeServices = LinkedHashSet<XposedService>()

        private val mainHandler = Handler(Looper.getMainLooper())

        private fun runOnMain(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
            } else {
                mainHandler.post(block)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        XposedServiceHelper.registerListener(this)
    }

    override fun onServiceBind(service: XposedService) {
        val active: XposedService
        synchronized(serviceLock) {
            // 最近绑定的服务优先；去重后放回队尾，保持回退顺序
            activeServices.remove(service)
            activeServices.add(service)
            mService = service
            active = service
        }
        runOnMain { serviceState.value = active }
    }

    override fun onServiceDied(service: XposedService) {
        val active: XposedService?
        synchronized(serviceLock) {
            activeServices.remove(service)
            if (mService === service) {
                mService = activeServices.lastOrNull()
            }
            active = mService
        }
        runOnMain { serviceState.value = active }
    }
}
