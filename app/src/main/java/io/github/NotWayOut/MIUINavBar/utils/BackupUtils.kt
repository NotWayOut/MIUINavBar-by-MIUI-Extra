package io.github.NotWayOut.MIUINavBar.utils

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import io.github.NotWayOut.MIUINavBar.R
import io.github.NotWayOut.MIUINavBar.config.HomeHandleState
import io.github.NotWayOut.MIUINavBar.config.KEY_HIDE_LAUNCHER_ICON
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM_TURBO_MODE
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_BLUR_EFFECT
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_FOLLOW_MOVE
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_NO_SPACE
import io.github.NotWayOut.MIUINavBar.config.PREFS_GROUP
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileOutputStream

/**
 * 配置备份与恢复。
 *
 * 备份格式与原模块一致（JSON 数组，元素为 {"name": 配置组名, "content": 键值对}），
 * 但仅识别本次迁移的小白条相关键，其余键在备份与恢复时都会被忽略。
 */
object BackupUtils {

    private val booleanKeys: Set<String> = setOf(
        KEY_HOME_HANDLE_ANIM,
        KEY_HOME_HANDLE_NO_SPACE,
        KEY_HOME_HANDLE_BLUR_EFFECT,
        KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME,
        KEY_HOME_HANDLE_FOLLOW_MOVE,
        KEY_HOME_HANDLE_ANIM_TURBO_MODE,
        KEY_HIDE_LAUNCHER_ICON,
    )

    private val intKeys: Set<String> = buildSet {
        for (state in HomeHandleState.entries) {
            add("home_handle_setting_transdegree_${state.suffix}")
            add("home_handle_setting_scalex_${state.suffix}")
            add("home_handle_setting_scaley_${state.suffix}")
            add("home_handle_setting_offsetx_${state.suffix}")
            add("home_handle_setting_offsety_${state.suffix}")
            add("home_handle_setting_duration_alpha_${state.suffix}")
            add("home_handle_setting_duration_scale_${state.suffix}")
            add("home_handle_setting_duration_xy_${state.suffix}")
        }
    }

    /** 各整型配置键的取值范围（与 UI 滑块 min..max 一致），恢复时按范围裁剪 */
    private fun intRange(key: String): IntRange = when {
        key.startsWith("home_handle_setting_transdegree_") -> 0..100
        key.startsWith("home_handle_setting_scalex_") -> 0..200
        key.startsWith("home_handle_setting_scaley_") -> 0..200
        key.startsWith("home_handle_setting_offsetx_") -> -1000..1000
        key.startsWith("home_handle_setting_offsety_") -> -15..50
        key.startsWith("home_handle_setting_duration_") -> 0..3000
        else -> Int.MIN_VALUE..Int.MAX_VALUE
    }

    private fun clampInt(key: String, value: Int): Int {
        val range = intRange(key)
        return value.coerceIn(range.first, range.last)
    }

    /** 迁移功能涉及的全部配置键 */
    val backupKeys: Set<String> = booleanKeys + intKeys

    private val booleanDefaults: Map<String, Boolean> = mapOf(
        KEY_HOME_HANDLE_NO_SPACE to true,
        KEY_HOME_HANDLE_ANIM to false,
        KEY_HOME_HANDLE_BLUR_EFFECT to false,
        KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME to false,
        KEY_HOME_HANDLE_FOLLOW_MOVE to false,
        KEY_HOME_HANDLE_ANIM_TURBO_MODE to false,
        KEY_HIDE_LAUNCHER_ICON to false,
    )

    private fun intDefault(key: String): Int = when {
        key.startsWith("home_handle_setting_transdegree_") -> 30
        key.startsWith("home_handle_setting_scalex_") -> 100
        key.startsWith("home_handle_setting_scaley_") -> 100
        key.startsWith("home_handle_setting_offsetx_") -> 0
        key.startsWith("home_handle_setting_offsety_") -> 0
        key.startsWith("home_handle_setting_duration_") -> 600
        else -> 0
    }

    /** 将所有已迁移配置写回出厂默认值（沉浸开、其余关、自定义状态 30/100/100/0/0/600） */
    fun resetToDefaults(prefs: SharedPreferences) {
        val editor = prefs.edit()
        for ((key, value) in booleanDefaults) {
            editor.putBoolean(key, value)
        }
        for (key in intKeys) {
            editor.putInt(key, intDefault(key))
        }
        editor.apply()
    }

    fun backupFileName(): String = "MIUINavBar_configs_${System.currentTimeMillis()}.json"

    /** 备份文件后缀：导出与导入均只接受该后缀 */
    private const val BACKUP_FILE_SUFFIX = ".json"

    /** 读取文档显示名，用于后缀校验 */
    private fun getDisplayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()

    /** @return true 表示备份成功 */
    fun handleCreateDocument(context: Context, prefs: SharedPreferences, uri: Uri): Boolean {
        return runCatching {
            val content = JSONObject()
            // 一次性快照，避免循环中重复读取远程配置
            val all = prefs.all
            for (key in backupKeys) {
                if (!prefs.contains(key)) continue
                when (val value = all[key]) {
                    is Boolean -> content.put(key, value)
                    is Int -> content.put(key, value)
                    is Long -> content.put(key, value)
                    is Float -> content.put(key, value)
                    is String -> content.put(key, value)
                    is Set<*> -> content.put(key, JSONArray(value.toList()))
                }
            }
            val rootArray = JSONArray().put(JSONObject().put("name", PREFS_GROUP).put("content", content))
            val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("openFileDescriptor returned null")
            pfd.use { descriptor ->
                FileOutputStream(descriptor.fileDescriptor).use { out ->
                    out.write(rootArray.toString().toByteArray(Charsets.UTF_8))
                }
            }
            Toast.makeText(context, R.string.backup_success, Toast.LENGTH_SHORT).show()
            true
        }.getOrElse {
            Toast.makeText(context, R.string.backup_failed, Toast.LENGTH_LONG).show()
            false
        }
    }

    /**
     * 从备份 content 对象中筛出本模块可识别的键值对（纯函数，便于单元测试）。
     *
     * 按「键 → 期望类型」校验：布尔键只接受 Boolean，整型键只接受整数（含整数值的
     * Double/Long，兼容其他 JSON 序列化器）并裁剪到 UI 滑块范围；类型不符直接丢弃，
     * 防止损坏/手改的备份写入错误类型导致 getInt/getBoolean ClassCastException。
     */
    internal fun filterRecognizedKeys(content: JSONObject): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        val keys = content.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when {
                key in booleanKeys -> {
                    val value = content.opt(key)
                    if (value is Boolean) result[key] = value
                }

                key in intKeys -> {
                    val value: Any? = content.opt(key)
                    val intValue: Int? = when (value) {
                        null -> null
                        is Int -> value
                        is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
                        is Double -> if (value == Math.floor(value) && value >= Int.MIN_VALUE && value <= Int.MAX_VALUE) {
                            value.toInt()
                        } else {
                            null
                        }

                        else -> null
                    }
                    if (intValue != null) {
                        result[key] = clampInt(key, intValue)
                    }
                }

                else -> Unit
            }
        }
        return result
    }

    /** @return true 表示恢复成功 */
    fun handleReadDocument(context: Context, prefs: SharedPreferences, uri: Uri): Boolean {
        // 按文件后缀过滤，只接受 .json 配置文件
        val displayName = getDisplayName(context, uri)
        if (displayName != null && !displayName.endsWith(BACKUP_FILE_SUFFIX, ignoreCase = true)) {
            Toast.makeText(context, R.string.restore_invalid_file, Toast.LENGTH_LONG).show()
            return false
        }

        return runCatching {
            val raw = context.contentResolver.openInputStream(uri)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: throw IllegalStateException("openInputStream returned null")
            // 去除 UTF-8 BOM
            val jsonArray = JSONArray(raw.removePrefix("\uFEFF"))
            var restored = 0
            val editor = prefs.edit()
            for (i in 0 until jsonArray.length()) {
                val jsonObj = jsonArray.getJSONObject(i)
                if (jsonObj.optString("name") != PREFS_GROUP) continue
                val content = jsonObj.optJSONObject("content") ?: continue
                for ((key, value) in filterRecognizedKeys(content)) {
                    when (value) {
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                    }
                    restored++
                }
            }
            editor.apply()
            if (restored == 0) throw IllegalStateException("no recognizable key found")
            Toast.makeText(context, R.string.restore_success, Toast.LENGTH_SHORT).show()
            true
        }.getOrElse {
            Toast.makeText(context, R.string.restore_failed, Toast.LENGTH_LONG).show()
            false
        }
    }
}
