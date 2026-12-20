package io.github.NotWayOut.MIUINavBar.activity

import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import io.github.NotWayOut.MIUINavBar.App
import io.github.NotWayOut.MIUINavBar.R
import io.github.NotWayOut.MIUINavBar.config.KEY_HIDE_LAUNCHER_ICON
import io.github.NotWayOut.MIUINavBar.config.commitConfigChange
import io.github.NotWayOut.MIUINavBar.config.getBooleanOr
import io.github.NotWayOut.MIUINavBar.config.localConfig
import io.github.NotWayOut.MIUINavBar.ui.PrefsState
import io.github.NotWayOut.MIUINavBar.ui.SettingsActions
import io.github.NotWayOut.MIUINavBar.ui.SettingsApp
import io.github.NotWayOut.MIUINavBar.utils.BackupUtils
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SettingsActivity : ComponentActivity() {

    private val restarting = AtomicBoolean(false)

    private val createDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        uri?.let { handleBackup(it) }
    }

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { handleRestore(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            SettingsApp(
                actions = SettingsActions(
                    onCreateBackupDocument = { fileName ->
                        createDocumentLauncher.launch(fileName)
                    },
                    onPickDocument = {
                        // 仅显示 JSON 配置文件；部分文件管理器会把 json 标为 text/plain，放宽 MIME 后仍由 BackupUtils 校验后缀
                        openDocumentLauncher.launch(
                            arrayOf("application/json", "text/plain", "application/octet-stream")
                        )
                    },
                    onHideIconChange = { hidden -> setLauncherIconHidden(hidden) },
                    onSyncLauncherIcon = { syncLauncherIcon() },
                    onRestartSystemUi = { restartSystemUi() },
                )
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // 恢复界面时同步隐藏图标开关状态（其它入口也可能修改过）
        syncLauncherIcon()
    }

    private fun handleBackup(uri: Uri) {
        val prefs = localConfig(this)
        if (prefs == null) {
            showToast(R.string.config_unavailable, Toast.LENGTH_LONG)
            return
        }
        val appContext = applicationContext
        Thread {
            val ok = BackupUtils.handleCreateDocument(appContext, prefs, uri)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showToast(
                    if (ok) R.string.backup_success else R.string.backup_failed,
                    if (ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                )
            }
        }.start()
    }

    private fun handleRestore(uri: Uri) {
        val prefs = localConfig(this)
        if (prefs == null) {
            showToast(R.string.config_unavailable, Toast.LENGTH_LONG)
            return
        }
        val appContext = applicationContext
        Thread {
            when (val result = BackupUtils.readBackupDocument(appContext, uri)) {
                is BackupUtils.RestoreResult.Success -> {
                    // 恢复也走配置串行队列，避免覆盖正在提交的滑块/开关写入。
                    commitConfigChange(appContext, prefs, onResult = { ok ->
                        if (isFinishing || isDestroyed) return@commitConfigChange
                        if (ok) {
                            PrefsState.notifyChanged()
                            syncLauncherIcon()
                            showToast(R.string.restore_success, Toast.LENGTH_SHORT)
                        } else {
                            showToast(R.string.restore_failed, Toast.LENGTH_LONG)
                        }
                    }) { editor ->
                        BackupUtils.applyRestoredValues(editor, result.values)
                    }
                }

                BackupUtils.RestoreResult.InvalidFile -> runOnUiThread {
                    showToast(R.string.restore_invalid_file, Toast.LENGTH_LONG)
                }

                BackupUtils.RestoreResult.Empty,
                BackupUtils.RestoreResult.Failed -> runOnUiThread {
                    showToast(R.string.restore_failed, Toast.LENGTH_LONG)
                }
            }
        }.start()
    }

    private fun showToast(resId: Int, duration: Int) {
        if (isFinishing || isDestroyed) return
        Toast.makeText(this, resId, duration).show()
    }

    private fun syncLauncherIcon() {
        // 远端服务不可用时无法读取真实配置，不能用本地空配置误判（会把已隐藏的图标重新启用）
        val prefs = localConfig(this) ?: return
        val hidden = prefs.getBooleanOr(KEY_HIDE_LAUNCHER_ICON, false)
        val componentName = ComponentName(this, "io.github.NotWayOut.MIUINavBar.launcher")
        val enabled = packageManager.getComponentEnabledSetting(componentName)
        val isEnabled = enabled == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        if ((enabled == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && hidden) ||
            (enabled != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && isEnabled == hidden)
        ) {
            setLauncherIconHidden(hidden)
        }
    }

    private fun setLauncherIconHidden(hidden: Boolean) {
        val componentName = ComponentName(this, "io.github.NotWayOut.MIUINavBar.launcher")
        val newState = if (hidden) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        packageManager.setComponentEnabledSetting(
            componentName,
            newState,
            PackageManager.DONT_KILL_APP
        )
    }

    private fun restartSystemUi() {
        if (!restarting.compareAndSet(false, true)) return
        Thread {
            var success = false
            try {
                val process = ProcessBuilder("su", "-c", "killall com.android.systemui >/dev/null 2>&1")
                    .redirectErrorStream(true)
                    .start()
                try {
                    val finished = process.waitFor(3, TimeUnit.SECONDS)
                    if (finished) {
                        success = process.exitValue() == 0
                    } else {
                        process.destroyForcibly()
                        try {
                            process.waitFor(1, TimeUnit.SECONDS)
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                    try {
                        process.inputStream.close()
                    } catch (_: Exception) {
                    }
                    try {
                        process.errorStream.close()
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
                success = false
            } finally {
                restarting.set(false)
            }
            if (!success) {
                runOnUiThread {
                    showToast(R.string.restart_failed, Toast.LENGTH_LONG)
                }
            }
        }.start()
    }
}
