package com.mobilerun.portal.shell

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LocalVirtualDisplayParserTest {

    @Test
    fun parsesScrcpyNewDisplayId() {
        val log = """
            [server] INFO: Device: [Xiaomi] Xiaomi 24117RK2CC (Android 16)
            [server] INFO: New display: 610x1356/240 (id=7)
        """.trimIndent()
        assertEquals(7, VirtualDisplayParsers.parseNewDisplayId(log))
        assertNull(VirtualDisplayParsers.parseNewDisplayId("New display: 610x1356/240 (id=0)"))
        assertNull(VirtualDisplayParsers.parseNewDisplayId("no display line here"))
        assertNull(VirtualDisplayParsers.parseNewDisplayId(null))
    }

    @Test
    fun parsesUniqueSurfaceFlingerDisplayIdIncludingUnsigned64BitIds() {
        val dumpsys = """
            Display 4630946446083044481 (HWC display 0): port=129 pnpId=QCM displayName=""
            Display 4619827677550801152 (Virtual display): displayName="scrcpy"
        """.trimIndent()
        assertEquals("4619827677550801152", VirtualDisplayParsers.parseScrcpySurfaceId(dumpsys))

        // Android 16 SurfaceFlinger virtual displays set bit 63 (> Long.MAX_VALUE = 9223372036854775807)
        val android16Dumpsys = """
            Display 4630947033390710914 (HWC display 0): port=130 pnpId=QCM displayName=""
            Display 11529215049000078481 (Virtual display): displayName="scrcpy"
        """.trimIndent()
        assertEquals("11529215049000078481", VirtualDisplayParsers.parseScrcpySurfaceId(android16Dumpsys))

        val duplicate = """
            Display 111 (Virtual display): displayName="scrcpy"
            Display 222 (Virtual display): displayName="scrcpy"
        """.trimIndent()
        assertNull("Ambiguous multiple scrcpy displays must return null", VirtualDisplayParsers.parseScrcpySurfaceId(duplicate))
        assertNull(VirtualDisplayParsers.parseScrcpySurfaceId("Display 0 (HWC display 0): displayName=\"\""))
    }

    @Test
    fun parsesRootTasksForDisplayAndPackage() {
        val stackList = """
            RootTask id=1 bounds=[0,0][1220,2712] displayId=0 userId=0
              taskId=10: com.miui.home/com.miui.home.launcher.Launcher
              taskId=11: com.tencent.mm/.ui.LauncherUI
            RootTask id=42 bounds=[0,0][610,1356] displayId=7 userId=0
              taskId=91: com.tencent.mm/.ui.LauncherUI
              taskId=92: com.tencent.mm/.plugin.webview.ui.tools.WebViewUI
            RootTask id=43 bounds=[0,0][610,1356] displayId=7 userId=0
              taskId=95: com.sankuai.meituan/.activity.MainActivity
        """.trimIndent()

        assertEquals(listOf(42), VirtualDisplayParsers.parseRootTasks(stackList, 7, "com.tencent.mm"))
        assertEquals(listOf(43), VirtualDisplayParsers.parseRootTasks(stackList, 7, "com.sankuai.meituan"))
        assertEquals(listOf(1), VirtualDisplayParsers.parseRootTasks(stackList, 0, "com.tencent.mm"))
        assertEquals(emptyList<Int>(), VirtualDisplayParsers.parseRootTasks(stackList, 7, "com.nonexistent.app"))
        assertEquals(emptyList<Int>(), VirtualDisplayParsers.parseRootTasks(stackList, 7, "com.tencent.mm;id"))
    }

    @Test
    fun rejectsPackageNameAndInputInjectionPayloads() {
        assertTrue(VirtualDisplayParsers.isValidPackageName("com.tencent.mm"))
        assertTrue(VirtualDisplayParsers.isValidPackageName("com.mobilerun.portal_pa2"))

        val invalidPackages = listOf(
            "",
            "com.tencent.mm; rm -rf /",
            "com.tencent.mm && id",
            "com.tencent.mm\$(whoami)",
            "com.tencent.mm`id`",
            "com.tencent.mm\nid",
            "com.tencent.mm/Activity",
            "../etc/passwd",
            ".leading.dot",
            "trailing.dot.",
            "has space.app",
        )
        for (bad in invalidPackages) {
            assertFalse("Expected invalid package name: $bad", VirtualDisplayParsers.isValidPackageName(bad))
        }

        val json = JSONObject()
            .put("intVal", 123)
            .put("strVal", "123; id")
            .put("boolVal", true)
            .put("floatVal", 12.5)
        assertEquals(123, VirtualDisplayParsers.strictInt(json, "intVal"))
        assertNull(VirtualDisplayParsers.strictInt(json, "strVal"))
        assertNull(VirtualDisplayParsers.strictInt(json, "boolVal"))
        assertNull(VirtualDisplayParsers.strictInt(json, "floatVal"))
        assertNull(VirtualDisplayParsers.strictInt(json, "missing"))

        assertTrue(VirtualDisplayParsers.isValidCoordinate(0))
        assertTrue(VirtualDisplayParsers.isValidCoordinate(10000))
        assertFalse(VirtualDisplayParsers.isValidCoordinate(-1))
        assertFalse(VirtualDisplayParsers.isValidCoordinate(10001))

        assertTrue(VirtualDisplayParsers.isValidSwipeDuration(300))
        assertFalse(VirtualDisplayParsers.isValidSwipeDuration(0))
        assertFalse(VirtualDisplayParsers.isValidSwipeDuration(10001))

        assertTrue(VirtualDisplayParsers.isValidKeyCode(4))
        assertFalse(VirtualDisplayParsers.isValidKeyCode(-1))
        assertFalse(VirtualDisplayParsers.isValidKeyCode(1001))
    }

    @Test
    fun validatesDisplayConfigsAndScrcpyCommandArguments() {
        assertTrue(VirtualDisplayParsers.isValidDisplayConfig(610, 1356, 240, null))
        assertTrue(VirtualDisplayParsers.isValidDisplayConfig(1220, 2712, 480, 1920))
        assertFalse("Odd width must be rejected", VirtualDisplayParsers.isValidDisplayConfig(611, 1356, 240, null))
        assertFalse("Odd height must be rejected", VirtualDisplayParsers.isValidDisplayConfig(610, 1355, 240, null))
        assertFalse("Out-of-range DPI must be rejected", VirtualDisplayParsers.isValidDisplayConfig(610, 1356, 999, null))
        assertFalse("Odd maxSize must be rejected", VirtualDisplayParsers.isValidDisplayConfig(610, 1356, 240, 1921))

        val args = LocalVirtualDisplayManager.buildScrcpyArgs("5.0.1", "0123abcd", 610, 1356, 240, 1920)
        assertEquals("app_process", args[0])
        assertEquals("com.genymobile.scrcpy.Server", args[2])
        assertEquals("5.0.1", args[3])
        assertTrue(args.contains("scid=0123abcd"))
        assertTrue(args.contains("video=true"))
        assertTrue(args.contains("audio=false"))
        assertTrue(args.contains("control=false"))
        assertTrue(args.contains("tunnel_forward=true"))
        assertTrue(args.contains("new_display=610x1356/240"))
        assertTrue(args.contains("max_fps=1"))
        assertTrue(args.contains("video_bit_rate=50000"))
        assertTrue(args.contains("send_device_meta=false"))
        assertTrue(args.contains("send_frame_meta=false"))
        assertTrue(args.contains("send_dummy_byte=true"))
        assertTrue(args.contains("power_on=false"))
        assertTrue(args.contains("cleanup=true"))
        assertTrue(args.contains("display_ime_policy=hide"))
        assertTrue(args.contains("max_size=1920"))
    }

    @Test
    fun bundledScrcpyAssetMatchesVersionMetadataAndSha256() {
        val assetDir = listOf(
            File("src/main/assets/pa"),
            File("app/src/main/assets/pa"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expected bundled scrcpy assets directory", assetDir)
        val serverFile = File(assetDir, "scrcpy-server")
        val versionFile = File(assetDir, "scrcpy-version.txt")
        assertTrue(serverFile.isFile)
        assertTrue(versionFile.isFile)

        val meta = VirtualDisplayParsers.parseScrcpyVersionMeta(versionFile.readText())
        assertNotNull(meta)
        assertEquals("5.0.1", meta!!.version)
        assertEquals(meta.sha256, LocalVirtualDisplayManager.sha256Hex(serverFile))
    }
}
