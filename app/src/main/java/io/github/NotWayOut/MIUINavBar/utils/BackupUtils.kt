package io.github.NotWayOut.MIUINavBar.utils

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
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
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.InputStream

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

    /** 恢复解析结果；成功结果携带待提交的配置值，提交由配置串行队列完成。 */
    sealed class RestoreResult {
        data class Success(val values: Map<String, Any>) : RestoreResult()
        data object InvalidFile : RestoreResult()
        data object Empty : RestoreResult()
        data object Failed : RestoreResult()
    }

    /** 备份文件大小上限（1 MB），避免读取异常大的文件导致内存问题 */
    private const val MAX_BACKUP_BYTES = 1_000_000

    /** 将所有已迁移配置写入编辑器（由调用方在后台线程同步 commit） */
    fun resetToDefaults(editor: SharedPreferences.Editor) {
        for ((key, value) in booleanDefaults) {
            editor.putBoolean(key, value)
        }
        for (key in intKeys) {
            editor.putInt(key, intDefault(key))
        }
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

    /** @return true 表示备份成功（无 Toast，由调用方在合适线程提示） */
    fun handleCreateDocument(context: Context, prefs: SharedPreferences, uri: Uri): Boolean {
        return runCatching {
            val content = JSONObject()
            // 一次性快照，避免循环中重复读取远程配置
            val all = prefs.all
            var exported = 0
            for (key in backupKeys) {
                if (!prefs.contains(key)) continue
                val written = when (val value = all[key]) {
                    is Boolean -> { content.put(key, value); true }
                    is Int -> { content.put(key, value); true }
                    is Long -> { content.put(key, value); true }
                    is Float -> { content.put(key, value); true }
                    is String -> { content.put(key, value); true }
                    is Set<*> -> { content.put(key, JSONArray(value.toList())); true }
                    else -> false
                }
                if (written) exported++
            }
            // 新安装且尚未写入过配置时也导出一份可恢复的默认配置。
            if (exported == 0) {
                for ((key, value) in booleanDefaults) content.put(key, value)
                for (key in intKeys) content.put(key, intDefault(key))
            }
            val rootArray = JSONArray().put(JSONObject().put("name", PREFS_GROUP).put("content", content))
            val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("openFileDescriptor returned null")
            pfd.use { descriptor ->
                FileOutputStream(descriptor.fileDescriptor).use { out ->
                    out.write(rootArray.toString().toByteArray(Charsets.UTF_8))
                }
            }
            true
        }.getOrDefault(false)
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

    internal fun readLimitedText(input: InputStream, maxBytes: Int): String {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw IllegalStateException("backup file too large")
            buffer.write(chunk, 0, read)
        }
        return buffer.toString("UTF-8")
    }

    private fun isBackupFileName(name: String?): Boolean =
        !name.isNullOrEmpty() && name.endsWith(BACKUP_FILE_SUFFIX, ignoreCase = true)

    /** 读取并解析备份，不写入首选项。 */
    fun readBackupDocument(context: Context, uri: Uri): RestoreResult {
        // 按文件后缀过滤；displayName 缺失时退回 URI 路径末段，仍无法确认则拒绝
        val displayName = (getDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/'))?.trim()
        if (!isBackupFileName(displayName)) {
            return RestoreResult.InvalidFile
        }

        return try {
            val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                readLimitedText(input, MAX_BACKUP_BYTES)
            } ?: throw IllegalStateException("openInputStream returned null")
            parseBackupValues(raw)
        } catch (_: Exception) {
            RestoreResult.Failed
        }
    }

    internal fun parseBackupValues(raw: String): RestoreResult {
        return try {
            // 去除 UTF-8 BOM
            val jsonArray = JSONArray(raw.removePrefix("\uFEFF"))
            val values = mutableMapOf<String, Any>()
            for (i in 0 until jsonArray.length()) {
                val jsonObj = jsonArray.getJSONObject(i)
                if (jsonObj.optString("name") != PREFS_GROUP) continue
                val content = jsonObj.optJSONObject("content") ?: continue
                values.putAll(filterRecognizedKeys(content))
            }
            if (values.isEmpty()) RestoreResult.Empty else RestoreResult.Success(values)
        } catch (_: Exception) {
            RestoreResult.Failed
        }
    }

    /** 将已解析的恢复值写入编辑器；调用方负责在配置串行队列中 commit。 */
    fun applyRestoredValues(editor: SharedPreferences.Editor, values: Map<String, Any>) {
        for ((key, value) in values) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
            }
        }
    }
}
