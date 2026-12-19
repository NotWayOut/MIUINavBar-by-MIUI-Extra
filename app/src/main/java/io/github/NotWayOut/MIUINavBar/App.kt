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
        mService = service
        runOnMain { serviceState.value = service }
    }

    override fun onServiceDied(service: XposedService) {
        // 仅清理当前绑定实例，避免旧服务的延迟回调清掉新服务
        if (mService !== service) return
        mService = null
        runOnMain { serviceState.value = null }
    }
}
