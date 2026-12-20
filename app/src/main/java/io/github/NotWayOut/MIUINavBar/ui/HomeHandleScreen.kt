package io.github.NotWayOut.MIUINavBar.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.NotWayOut.MIUINavBar.R
import io.github.NotWayOut.MIUINavBar.config.KEY_HIDE_LAUNCHER_ICON
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_BLUR_EFFECT
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM_TURBO_MODE
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_FOLLOW_MOVE
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_NO_SPACE
import io.github.NotWayOut.MIUINavBar.config.commitConfigChange
import io.github.NotWayOut.MIUINavBar.config.getBooleanOr
import io.github.NotWayOut.MIUINavBar.utils.BackupUtils
import top.yukonga.miuix.kmp.basic.Card

/**
 * 小白条与手势栏主设置页。
 */
@Composable
fun HomeHandleScreen(
    onNavigateToCustomAnim: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onHideIconChange: (Boolean) -> Unit,
    onRestartSystemUi: () -> Unit,
    onCreateBackupDocument: (String) -> Unit,
    onPickDocument: () -> Unit,
) {
    val storage = rememberSharedPreferences()
    val prefs = storage.prefs
    val version = PrefsState.version.value
    var immersiveEnabled by remember(prefs, version) {
        mutableStateOf(prefs.getBooleanOr(KEY_HOME_HANDLE_NO_SPACE, true))
    }
    var masterEnabled by remember(prefs, version) {
        mutableStateOf(prefs.getBooleanOr(KEY_HOME_HANDLE_ANIM, false))
    }
    var followEnabled by remember(prefs, version) {
        mutableStateOf(prefs.getBooleanOr(KEY_HOME_HANDLE_FOLLOW_MOVE, false))
    }
    var showRestartDialog by rememberSaveable { mutableStateOf(false) }
    var showResetDialog by rememberSaveable { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val resetSuccessText = stringResource(R.string.reset_config_success)
    val configUnavailableText = stringResource(R.string.config_unavailable)
    val configSaveFailedText = stringResource(R.string.config_save_failed)

    SettingsScaffold(
        title = stringResource(R.string.home_handle_header),
        showModuleName = true,
        overlay = {
            ConfirmDialog(
                title = stringResource(R.string.restart_systemui),
                summary = stringResource(R.string.restart_systemui_confirm),
                show = showRestartDialog,
                onDismiss = { showRestartDialog = false },
                onConfirm = {
                    showRestartDialog = false
                    onRestartSystemUi()
                },
            )
            ConfirmDialog(
                title = stringResource(R.string.reset_config),
                summary = stringResource(R.string.reset_config_confirm),
                show = showResetDialog,
                onDismiss = { showResetDialog = false },
                onConfirm = {
                    showResetDialog = false
                    if (!storage.writable) {
                        android.widget.Toast.makeText(
                            context,
                            configUnavailableText,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } else {
                        commitConfigChange(context, prefs, onResult = { ok ->
                            if (ok) {
                                PrefsState.notifyChanged()
                                onHideIconChange(false)
                                android.widget.Toast.makeText(
                                    context,
                                    resetSuccessText,
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                android.widget.Toast.makeText(
                                    context,
                                    configSaveFailedText,
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                        }) { editor ->
                            BackupUtils.resetToDefaults(editor)
                        }
                    }
                },
            )
        },
    ) {
        item {
            FrameworkStatusCard()
        }
        // 总开关：沉浸式手势栏（关闭时模块不挂载任何 Hook）
        item {
            Card {
                SwitchRow(
                    key = KEY_HOME_HANDLE_NO_SPACE,
                    title = stringResource(R.string.chen_home_handle_no_space_title),
                    summary = stringResource(R.string.chen_home_handle_no_space_summary),
                    defaultValue = true,
                    onCheckedChange = { immersiveEnabled = it },
                )
            }
        }
        // 小白条动画（依赖沉浸总开关）
        item {
            Card {
                SwitchRow(
                    key = KEY_HOME_HANDLE_ANIM,
                    title = stringResource(R.string.chen_home_handle_anim_title),
                    defaultValue = false,
                    enabled = immersiveEnabled,
                    onCheckedChange = { masterEnabled = it },
                )
                ArrowRow(
                    title = stringResource(R.string.home_handle_anim_custom_title),
                    enabled = immersiveEnabled && masterEnabled,
                    onClick = onNavigateToCustomAnim,
                )
                // 模糊材质仅 Android 14+（MIUI 15 / HyperOS）支持，MIUI 14 上直接隐藏
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    SwitchRow(
                        key = KEY_HOME_HANDLE_BLUR_EFFECT,
                        title = stringResource(R.string.chen_home_handle_blur_effect_title),
                        summary = stringResource(R.string.chen_home_handle_blur_effect_summary),
                        enabled = immersiveEnabled && masterEnabled,
                    )
                }
                SwitchRow(
                    key = KEY_HOME_HANDLE_FOLLOW_MOVE,
                    title = stringResource(R.string.chen_home_handle_follow_move_title),
                    summary = stringResource(R.string.chen_home_handle_follow_move_summary),
                    defaultValue = false,
                    enabled = immersiveEnabled && masterEnabled,
                    onCheckedChange = { followEnabled = it },
                )
                AnimatedVisibility(visible = followEnabled && immersiveEnabled && masterEnabled) {
                    SwitchRow(
                        key = KEY_HOME_HANDLE_ANIM_TURBO_MODE,
                        title = stringResource(R.string.chen_home_handle_anim_turbo_mode_title),
                        summary = stringResource(R.string.chen_home_handle_anim_turbo_mode_summary),
                        defaultValue = false,
                        enabled = immersiveEnabled && masterEnabled,
                    )
                }
            }
        }
        // 模块操作
        item {
            Card {
                SwitchRow(
                    key = KEY_HIDE_LAUNCHER_ICON,
                    title = stringResource(R.string.hide_launcher_icon),
                    onCheckedChange = onHideIconChange,
                )
                ArrowRow(
                    title = stringResource(R.string.restart_systemui),
                    summary = stringResource(R.string.need_restart_systemui),
                    onClick = { showRestartDialog = true },
                )
                ArrowRow(
                    title = stringResource(R.string.backup),
                    onClick = {
                        onCreateBackupDocument(BackupUtils.backupFileName())
                    },
                )
                ArrowRow(
                    title = stringResource(R.string.restore),
                    onClick = onPickDocument,
                )
                ArrowRow(
                    title = stringResource(R.string.reset_config),
                    onClick = { showResetDialog = true },
                )
                ArrowRow(
                    title = stringResource(R.string.about_title),
                    onClick = onNavigateToAbout,
                )
            }
        }
    }
}
