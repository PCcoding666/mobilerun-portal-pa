package com.mobilerun.portal.shell

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PortalShellServerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeManagedProcess(private val logOutput: String) : LocalVirtualDisplayManager.ManagedProcess {
        val alive = AtomicBoolean(true)
        val stopCount = AtomicBoolean(false)

        override val isAlive: Boolean
            get() = alive.get()

        override fun readLogSnapshot(): String = logOutput

        override fun stop(graceMs: Long) {
            alive.set(false)
            stopCount.set(true)
        }
    }

    private class FakeHarness(private val serverPayload: ByteArray = "fake-scrcpy-dex".toByteArray()) {
        val executedCommands = CopyOnWriteArrayList<List<String>>()
        val spawnedCommands = CopyOnWriteArrayList<Pair<List<String>, Map<String, String>>>()
        val connectedScids = CopyOnWriteArrayList<String>()
        val drainClosed = AtomicBoolean(false)
        var lastProcess: FakeManagedProcess? = null
        var movedToMain = false
        var pngResponse: ByteArray = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D,
        )

        val expectedSha256: String = MessageDigest.getInstance("SHA-256")
            .digest(serverPayload)
            .joinToString("") { "%02x".format(it) }

        val assetProvider = object : LocalVirtualDisplayManager.ScrcpyAssetProvider {
            override fun loadMeta() = VirtualDisplayParsers.ScrcpyAssetMeta("5.0.1", expectedSha256)
            override fun openServerStream(): InputStream = ByteArrayInputStream(serverPayload)
        }

        val processRunner = object : LocalVirtualDisplayManager.ProcessRunner {
            override fun exec(args: List<String>, timeoutMs: Long): LocalVirtualDisplayManager.CommandResult {
                executedCommands.add(args)
                return when {
                    args == listOf("dumpsys", "SurfaceFlinger", "--display-id") ->
                        LocalVirtualDisplayManager.CommandResult(
                            0,
                            """Display 11529215049000078481 (Virtual display): displayName="scrcpy"""".toByteArray(),
                        )
                    args.take(4) == listOf("cmd", "package", "resolve-activity", "--brief") ->
                        LocalVirtualDisplayManager.CommandResult(
                            0,
                            "priority=0\n${args[4]}/.MainActivity\n".toByteArray(),
                        )
                    args.take(2) == listOf("am", "start") ->
                        LocalVirtualDisplayManager.CommandResult(0, "Starting: Intent".toByteArray())
                    args.firstOrNull() == "input" ->
                        LocalVirtualDisplayManager.CommandResult(0, ByteArray(0))
                    args.firstOrNull() == "screencap" ->
                        LocalVirtualDisplayManager.CommandResult(0, pngResponse)
                    args == listOf("am", "stack", "list") -> {
                        val displayId = if (movedToMain) 0 else 7
                        val out = """
                            RootTask id=88 bounds=[0,0][610,1356] displayId=$displayId userId=0
                              taskId=101: com.tencent.mm/.MainActivity
                        """.trimIndent()
                        LocalVirtualDisplayManager.CommandResult(0, out.toByteArray())
                    }
                    args.take(3) == listOf("am", "display", "move-stack") -> {
                        movedToMain = true
                        LocalVirtualDisplayManager.CommandResult(0, ByteArray(0))
                    }
                    else -> LocalVirtualDisplayManager.CommandResult(1, "unexpected cmd: $args".toByteArray())
                }
            }

            override fun spawn(args: List<String>, env: Map<String, String>): LocalVirtualDisplayManager.ManagedProcess {
                spawnedCommands.add(args to env)
                val proc = FakeManagedProcess("[server] INFO: New display: 610x1356/240 (id=7)\n")
                lastProcess = proc
                return proc
            }
        }

        val socketConnector = object : LocalVirtualDisplayManager.ScrcpySocketConnector {
            override fun connectAndDrain(scid: String): Closeable {
                connectedScids.add(scid)
                drainClosed.set(false)
                return Closeable { drainClosed.set(true) }
            }
        }
    }

    @Test
    fun loopbackAuthEnforcedAndFullVirtualDisplayLifecycleWorks() {
        val harness = FakeHarness()
        val workDir = tempFolder.newFolder("vd-work")
        val manager = LocalVirtualDisplayManager(
            workDir = workDir,
            assetProvider = harness.assetProvider,
            processRunner = harness.processRunner,
            socketConnector = harness.socketConnector,
            sleepMs = {},
            openTimeoutMs = 5_000L,
        )
        val registry = ShellCommandRegistry().register(VirtualDisplayCommandHandler(manager))
        val exitLatch = CountDownLatch(1)
        val token = "super-secret-shell-token-123"
        val version = 987654321L

        val server = PortalShellServer(
            port = 0,
            token = token,
            version = version,
            registry = registry,
            uidProvider = { 2000 },
            onExitRequested = { exitLatch.countDown() },
        )
        server.startAsync()

        try {
            val badClient = PortalShellClient(
                port = server.boundPort,
                version = version,
                tokenProvider = { "wrong-token" },
                expectedUid = 2000,
            )
            val unauthorizedReply = badClient.request(JSONObject().put("op", "ping"))
            assertNotNull(unauthorizedReply)
            assertFalse(unauthorizedReply!!.optBoolean("ok"))
            assertEquals("unauthorized", unauthorizedReply.optString("error"))

            val client = PortalShellClient(
                port = server.boundPort,
                version = version,
                tokenProvider = { token },
                expectedUid = 2000,
            )

            val ping = client.ping()
            assertNotNull(ping)
            assertEquals(2000, ping!!.getInt("uid"))
            assertEquals(version, ping.getLong("version"))
            val caps = ping.getJSONArray("capabilities")
            assertEquals("core", caps.getString(0))
            assertEquals("virtual_display", caps.getString(1))
            assertFalse(ping.getJSONObject("virtualDisplay").getBoolean("active"))

            // 1. Open virtual display
            val openReply = client.vdOpen(width = 610, height = 1356, dpi = 240)
            assertNotNull(openReply)
            assertTrue(openReply!!.getBoolean("ok"))
            assertEquals(7, openReply.getInt("displayId"))
            assertEquals("11529215049000078481", openReply.getString("surfaceId"))
            assertEquals(1, harness.spawnedCommands.size)
            assertEquals(1, harness.connectedScids.size)
            val spawnedEnv = harness.spawnedCommands[0].second
            assertTrue(spawnedEnv["CLASSPATH"]!!.endsWith(".jar"))

            // 2. Status reflects active display
            val statusReply = client.vdStatus()!!
            assertTrue(statusReply.getBoolean("active"))
            assertEquals(7, statusReply.getInt("displayId"))

            // 3. Launch app (rejects injection, launches valid package via arg array)
            val badLaunch = client.vdLaunchApp("com.tencent.mm; rm -rf /")!!
            assertFalse(badLaunch.getBoolean("ok"))
            assertEquals("invalid_package_name", badLaunch.getString("error"))

            val launchReply = client.vdLaunchApp("com.tencent.mm")!!
            assertTrue(launchReply.getBoolean("ok"))
            assertEquals("com.tencent.mm/.MainActivity", launchReply.getString("component"))
            assertTrue(
                harness.executedCommands.contains(
                    listOf("am", "start", "--display", "7", "-n", "com.tencent.mm/.MainActivity"),
                ),
            )

            // 4. Input (tap, swipe, keyevent + rejects bad params)
            assertTrue(client.vdInput(JSONObject().put("action", "tap").put("x", 120).put("y", 340))!!.getBoolean("ok"))
            assertTrue(harness.executedCommands.contains(listOf("input", "-d", "7", "tap", "120", "340")))

            assertTrue(
                client.vdInput(
                    JSONObject()
                        .put("action", "swipe")
                        .put("x1", 10).put("y1", 20)
                        .put("x2", 300).put("y2", 400)
                        .put("durationMs", 450),
                )!!.getBoolean("ok"),
            )
            assertTrue(
                harness.executedCommands.contains(
                    listOf("input", "-d", "7", "swipe", "10", "20", "300", "400", "450"),
                ),
            )

            assertTrue(client.vdInput(JSONObject().put("action", "keyevent").put("keyCode", 4))!!.getBoolean("ok"))
            assertTrue(harness.executedCommands.contains(listOf("input", "-d", "7", "keyevent", "4")))

            val badInput = client.vdInput(JSONObject().put("action", "tap").put("x", "10;id").put("y", 20))!!
            assertFalse(badInput.getBoolean("ok"))
            assertEquals("invalid_input_params", badInput.getString("error"))

            // 5. Screenshot validates PNG magic and returns base64
            val shotReply = client.vdScreenshot()!!
            assertTrue(shotReply.getBoolean("ok"))
            assertEquals(7, shotReply.getInt("displayId"))
            assertArrayEquals(harness.pngResponse, Base64.getDecoder().decode(shotReply.getString("pngBase64")))
            assertTrue(
                harness.executedCommands.contains(
                    listOf("screencap", "-p", "-d", "11529215049000078481"),
                ),
            )

            // 6. Handover moves root task to main display 0
            val handoverReply = client.vdHandover("com.tencent.mm")!!
            assertTrue(handoverReply.getBoolean("ok"))
            assertTrue(handoverReply.getBoolean("verified"))
            assertTrue(harness.executedCommands.contains(listOf("am", "display", "move-stack", "88", "0")))

            // 7. Exit cleans up active virtual display automatically (leak prevention)
            val exitReply = client.exit()!!
            assertTrue(exitReply.getBoolean("ok"))
            assertTrue(exitLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Drain socket must be closed on exit", harness.drainClosed.get())
            assertTrue("scrcpy subprocess must be stopped on exit", harness.lastProcess!!.stopCount.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun commandRegistrySupportsM3ModuleExtensionAndBlocksConflicts() {
        val shutdownCalled = AtomicBoolean(false)
        val mockCallAudioHandler = object : ShellCommandHandler {
            override val capability = "call_audio"
            override val supportedOps = setOf("call_start", "call_stop")
            override fun handle(op: String, request: JSONObject): JSONObject =
                JSONObject().put("ok", true).put("handledOp", op).put("callId", request.optString("callId"))
            override fun statusContribution(): Pair<String, Any> =
                "callAudio" to JSONObject().put("active", false)
            override fun shutdown() {
                shutdownCalled.set(true)
            }
        }

        val registry = ShellCommandRegistry().register(mockCallAudioHandler)
        assertEquals(listOf("core", "call_audio"), registry.capabilities())

        val server = PortalShellServer(
            port = 0,
            token = "m3-token",
            version = 1L,
            registry = registry,
            uidProvider = { 2000 },
            onExitRequested = {},
        )
        server.startAsync()
        try {
            val client = PortalShellClient(
                port = server.boundPort,
                version = 1L,
                tokenProvider = { "m3-token" },
                expectedUid = 2000,
            )
            val ping = client.ping()!!
            assertEquals("call_audio", ping.getJSONArray("capabilities").getString(1))
            assertFalse(ping.getJSONObject("callAudio").getBoolean("active"))

            val reply = client.request(JSONObject().put("op", "call_start").put("callId", "c-42"))!!
            assertTrue(reply.getBoolean("ok"))
            assertEquals("call_start", reply.getString("handledOp"))
            assertEquals("c-42", reply.getString("callId"))
        } finally {
            server.close()
        }
        assertTrue(shutdownCalled.get())

        // Duplicate op or reserved core op must fail fast.
        try {
            registry.register(mockCallAudioHandler)
            fail("Expected duplicate op registration failure")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            registry.register(object : ShellCommandHandler {
                override val capability = "bad"
                override val supportedOps = setOf("ping")
                override fun handle(op: String, request: JSONObject) = JSONObject()
            })
            fail("Expected reserved op failure")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
