package io.github.NotWayOut.MIUINavBar

import io.github.NotWayOut.MIUINavBar.config.KEY_HIDE_LAUNCHER_ICON
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM_TURBO_MODE
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_BLUR_EFFECT
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_FOLLOW_MOVE
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_NO_SPACE
import io.github.NotWayOut.MIUINavBar.config.PREFS_GROUP
import io.github.NotWayOut.MIUINavBar.utils.BackupUtils
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class BackupUtilsTest {

    private val perStatePrefixes = listOf(
        "home_handle_setting_transdegree_",
        "home_handle_setting_scalex_",
        "home_handle_setting_scaley_",
        "home_handle_setting_offsetx_",
        "home_handle_setting_offsety_",
        "home_handle_setting_duration_alpha_",
        "home_handle_setting_duration_scale_",
        "home_handle_setting_duration_xy_",
    )
    private val stateSuffixes = listOf("normal", "pressed", "home")
    private val staticKeys = listOf(
        KEY_HOME_HANDLE_ANIM,
        KEY_HOME_HANDLE_NO_SPACE,
        KEY_HOME_HANDLE_BLUR_EFFECT,
        KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME,
        KEY_HOME_HANDLE_FOLLOW_MOVE,
        KEY_HOME_HANDLE_ANIM_TURBO_MODE,
        KEY_HIDE_LAUNCHER_ICON,
    )

    @Test
    fun backupKeysCoversStaticAndPerStateKeys() {
        assertEquals(
            staticKeys.size + perStatePrefixes.size * stateSuffixes.size,
            BackupUtils.backupKeys.size
        )
        for (prefix in perStatePrefixes) {
            for (suffix in stateSuffixes) {
                assertTrue("$prefix$suffix" in BackupUtils.backupKeys)
            }
        }
        for (key in staticKeys) {
            assertTrue(key in BackupUtils.backupKeys)
        }
    }

    @Test
    fun filterRecognizedKeysKeepsKnownKeysAndDropsUnknownOnes() {
        val content = JSONObject()
            .put(KEY_HOME_HANDLE_ANIM, true)
            .put("unknown_key", 123)
            .put("home_handle_setting_transdegree_normal", 30)
            .put("home_handle_setting_scalex_pressed", 85)
            .put("home_handle_setting_duration_alpha_home", 220)

        val filtered = BackupUtils.filterRecognizedKeys(content)

        assertEquals(4, filtered.size)
        assertEquals(true, filtered[KEY_HOME_HANDLE_ANIM])
        assertEquals(30, filtered["home_handle_setting_transdegree_normal"])
        assertEquals(85, filtered["home_handle_setting_scalex_pressed"])
        assertEquals(220, filtered["home_handle_setting_duration_alpha_home"])
        assertFalse("unknown_key" in filtered)
    }

    @Test
    fun filterRecognizedKeysDropsWrongTypesAndClampsDuration() {
        val content = JSONObject()
            .put(KEY_HOME_HANDLE_ANIM, "true")
            .put("home_handle_setting_transdegree_normal", "30")
            .put("home_handle_setting_scalex_normal", 85.5)
            .put("home_handle_setting_duration_xy_normal", -100)
            .put("home_handle_setting_offsety_normal", 12.0)
            .put("home_handle_setting_scaley_pressed", 999)

        val filtered = BackupUtils.filterRecognizedKeys(content)

        assertFalse(KEY_HOME_HANDLE_ANIM in filtered)
        assertFalse("home_handle_setting_transdegree_normal" in filtered)
        assertFalse("home_handle_setting_scalex_normal" in filtered)
        assertEquals(0, filtered["home_handle_setting_duration_xy_normal"])
        assertEquals(12, filtered["home_handle_setting_offsety_normal"])
        // 超出滑块范围的值被裁剪到上限
        assertEquals(200, filtered["home_handle_setting_scaley_pressed"])
        assertEquals(3, filtered.size)
    }

    @Test
    fun filterRecognizedKeysRoundTripsThroughBackupJsonFormat() {
        val content = JSONObject()
            .put(KEY_HOME_HANDLE_ANIM, true)
            .put("home_handle_setting_transdegree_normal", 42)
        val root = JSONArray().put(
            JSONObject().put("name", PREFS_GROUP).put("content", content)
        )

        val parsed = JSONArray(root.toString())
        val restored = BackupUtils.filterRecognizedKeys(
            parsed.getJSONObject(0).getJSONObject("content")
        )

        assertEquals(
            mapOf(
                KEY_HOME_HANDLE_ANIM to true,
                "home_handle_setting_transdegree_normal" to 42,
            ),
            restored,
        )
    }

    @Test
    fun parseBackupValuesReturnsRecognizedValues() {
        val raw = JSONArray().put(
            JSONObject()
                .put("name", PREFS_GROUP)
                .put("content", JSONObject().put(KEY_HOME_HANDLE_ANIM, true))
        ).toString()

        val result = BackupUtils.parseBackupValues(raw)

        assertTrue(result is BackupUtils.RestoreResult.Success)
        assertEquals(
            true,
            (result as BackupUtils.RestoreResult.Success).values[KEY_HOME_HANDLE_ANIM]
        )
    }

    @Test
    fun parseBackupValuesReportsEmptyBackup() {
        val result = BackupUtils.parseBackupValues(
            JSONArray().put(
                JSONObject().put("name", PREFS_GROUP).put("content", JSONObject())
            ).toString()
        )

        assertTrue(result is BackupUtils.RestoreResult.Empty)
    }

    @Test(expected = IllegalStateException::class)
    fun readLimitedTextRejectsOversizedInput() {
        BackupUtils.readLimitedText(
            ByteArrayInputStream("123456".toByteArray()),
            maxBytes = 5,
        )
    }
}
