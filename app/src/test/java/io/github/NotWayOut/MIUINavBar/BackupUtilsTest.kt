package io.github.NotWayOut.MIUINavBar

import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_ANIM
import io.github.NotWayOut.MIUINavBar.config.KEY_HOME_HANDLE_BLUR_EFFECT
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

    @Test
    fun backupKeysCoversStaticAndPerStateKeys() {
        assertEquals(4 + perStatePrefixes.size * stateSuffixes.size, BackupUtils.backupKeys.size)
        for (prefix in perStatePrefixes) {
            for (suffix in stateSuffixes) {
                assertTrue("$prefix$suffix" in BackupUtils.backupKeys)
            }
        }
        for (key in listOf(
            KEY_HOME_HANDLE_ANIM,
            KEY_HOME_HANDLE_NO_SPACE,
            KEY_HOME_HANDLE_BLUR_EFFECT,
            KEY_HOME_HANDLE_FORCE_ALPHA_AT_HOME,
        )) {
            assertTrue(key in BackupUtils.backupKeys)
        }
    }

    @Test
    fun filterRecognizedKeysKeepsKnownKeysAndDropsUnknownOnes() {
        val content = JSONObject()
            .put(KEY_HOME_HANDLE_ANIM, true)
            .put("unknown_key", 123)
            .put("home_handle_setting_transdegree_normal", 30)
            .put("home_handle_setting_scalex_pressed", 0.85)
            .put("home_handle_setting_duration_alpha_home", 220)
            .put("home_handle_setting_offsetx_normal", JSONArray().put("a").put("b"))

        val filtered = BackupUtils.filterRecognizedKeys(content)

        assertEquals(5, filtered.size)
        assertEquals(true, filtered[KEY_HOME_HANDLE_ANIM])
        assertEquals(30, filtered["home_handle_setting_transdegree_normal"])
        assertEquals(0.85f, filtered["home_handle_setting_scalex_pressed"])
        assertEquals(220, filtered["home_handle_setting_duration_alpha_home"])
        assertEquals(setOf("a", "b"), filtered["home_handle_setting_offsetx_normal"])
        assertFalse("unknown_key" in filtered)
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
}
