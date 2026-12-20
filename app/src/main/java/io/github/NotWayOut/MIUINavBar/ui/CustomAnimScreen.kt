package io.github.NotWayOut.MIUINavBar.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.NotWayOut.MIUINavBar.R
import io.github.NotWayOut.MIUINavBar.config.HomeHandleState
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME
import io.github.NotWayOut.MIUINavBar.config.commitConfigChange
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle

/**
 * 自定义小白条动画页：默认时 / 按下时 / 在桌面时 三组参数。
 */
@Composable
fun CustomAnimScreen(onBack: () -> Unit) {
    val storage = rememberSharedPreferences()
    val context = LocalContext.current
    var inputRequest by rememberSaveable { mutableStateOf<SliderInputRequest?>(null) }
    val inputInvalidText = stringResource(R.string.input_value_invalid)
    val configUnavailableText = stringResource(R.string.config_unavailable)
    val configSaveFailedText = stringResource(R.string.config_save_failed)

    SettingsScaffold(
        title = stringResource(R.string.home_handle_anim_custom_title),
        onBack = onBack,
        overlay = {
            val request = inputRequest
            if (request != null) {
                InputDialog(
                    title = request.title,
                    initialValue = request.initialValue,
                    show = true,
                    onDismiss = { inputRequest = null },
                    onConfirm = { text ->
                        val input = text.toIntOrNull()
                        if (input != null && input in request.min..request.max) {
                            if (!storage.writable) {
                                android.widget.Toast.makeText(
                                    context,
                                    configUnavailableText,
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            } else {
                                commitConfigChange(context, storage.prefs, onResult = { ok ->
                                    if (ok) {
                                        PrefsState.notifyChanged()
                                        inputRequest = null
                                    } else {
                                        android.widget.Toast.makeText(
                                            context,
                                            configSaveFailedText,
                                            android.widget.Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }) { editor ->
                                    editor.putInt(request.key, input)
                                }
                            }
                        } else {
                            android.widget.Toast.makeText(
                                context,
                                inputInvalidText,
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                )
            }
        },
    ) {
        for (state in HomeHandleState.entries) {
            item(key = "title_${state.suffix}") {
                SmallTitle(
                    text = stringResource(
                        when (state) {
                            HomeHandleState.NORMAL -> R.string.normal_state_title
                            HomeHandleState.PRESSED -> R.string.pressed_state_title
                            HomeHandleState.HOME -> R.string.home_state_title
                        }
                    )
                )
            }
            item(key = "card_${state.suffix}") {
                Card {
                    SliderRow(
                        key = "home_handle_setting_transdegree_${state.suffix}",
                        title = stringResource(R.string.home_handle_auto_trans_alphaval_title),
                        defaultValue = 30,
                        min = 0,
                        max = 100,
                        unit = "%",
                        onRequestInput = { inputRequest = it },
                    )
                    SliderRow(
                        key = "home_handle_setting_scalex_${state.suffix}",
                        title = stringResource(R.string.home_handle_scale_x_title),
                        defaultValue = 100,
                        min = 0,
                        max = 200,
                        unit = "%",
                        onRequestInput = { inputRequest = it },
                    )
                    SliderRow(
                        key = "home_handle_setting_scaley_${state.suffix}",
                        title = stringResource(R.string.home_handle_scale_y_title),
                        defaultValue = 100,
                        min = 0,
                        max = 200,
                        unit = "%",
                        onRequestInput = { inputRequest = it },
                    )
                    SliderRow(
                        key = "home_handle_setting_offsetx_${state.suffix}",
                        title = stringResource(R.string.home_handle_offset_x_title),
                        defaultValue = 0,
                        min = -1000,
                        max = 1000,
                        unit = "px",
                        onRequestInput = { inputRequest = it },
                    )
                    SliderRow(
                        key = "home_handle_setting_offsety_${state.suffix}",
                        title = stringResource(R.string.home_handle_offset_y_title),
                        defaultValue = 0,
                        min = -15,
                        max = 50,
                        unit = "px",
                        onRequestInput = { inputRequest = it },
                    )
                    SliderRow(
                        key = "home_handle_setting_duration_alpha_${state.suffix}",
                        title = stringResource(R.string.home_handle_anim_duration_alpha),
                        defaultValue = 600,
                        min = 0,
                        max = 3000,
                        unit = "ms",
                        onRequestInput = { inputRequest = it },
                    )
                    SliderRow(
                        key = "home_handle_setting_duration_scale_${state.suffix}",
                        title = stringResource(R.string.home_handle_anim_duration_scale),
                        defaultValue = 600,
                        min = 0,
                        max = 3000,
                        unit = "ms",
                        onRequestInput = { inputRequest = it },
                    )
                    SliderRow(
                        key = "home_handle_setting_duration_xy_${state.suffix}",
                        title = stringResource(R.string.home_handle_anim_duration_xy),
                        defaultValue = 600,
                        min = 0,
                        max = 3000,
                        unit = "ms",
                        onRequestInput = { inputRequest = it },
                    )
                    if (state == HomeHandleState.HOME) {
                        SwitchRow(
                            key = KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME,
                            title = stringResource(R.string.home_handle_force_alpha_at_home_title),
                            summary = stringResource(R.string.home_handle_force_alpha_at_home_summary),
                        )
                    }
                }
            }
        }
    }
}
