package com.mobilerun.portal.shell

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CallAudioCommandHandlerTest {

    private class FakeCapture : CallAudioCapture {
        val framesToEmit = LinkedBlockingQueue<ByteArray>()
        val started = AtomicBoolean(false)
        val stopped = AtomicBoolean(false)
        val released = AtomicBoolean(false)

        override fun start() {
            started.set(true)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val frame = framesToEmit.poll(30L, TimeUnit.MILLISECONDS) ?: return 0
            val count = minOf(frame.size, length)
            System.arraycopy(frame, 0, buffer, offset, count)
            return count
        }

        override fun stop() {
            stopped.set(true)
        }

        override fun release() {
            released.set(true)
        }
    }

    private class FakePlayback : CallAudioPlayback {
        override val routedToTelephony: Boolean = true
        override val outputDeviceType: Int = 18 // AudioDeviceInfo.TYPE_TELEPHONY

        val started = AtomicBoolean(false)
        val stopped = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        val flushCount = AtomicInteger(0)
        val writtenFrames = CopyOnWriteArrayList<ByteArray>()
        val writeLatch = CountDownLatch(1)
        val flushLatch = CountDownLatch(1)

        override fun start() {
            started.set(true)
        }

        override fun write(data: ByteArray, offset: Int, length: Int): Int {
            writtenFrames.add(data.copyOfRange(offset, offset + length))
            writeLatch.countDown()
            return length
        }

        override fun flush() {
            flushCount.incrementAndGet()
            flushLatch.countDown()
        }

        override fun stop() {
            stopped.set(true)
        }

        override fun release() {
            released.set(true)
        }
    }

    @Test
    fun sharesUid2000ServerStreamsBidirectionalPcmSupportsBargeInClearAndCleansUpOnExit() {
        val fakeCapture = FakeCapture()
        val fakePlayback = FakePlayback()
        val engine = PortalCallAudioEngine(
            shellContext = null,
            ioFactory = object : CallAudioIoFactory {
                override fun createCapture(sampleRateHz: Int, frameBytes: Int) = fakeCapture
                override fun createPlayback(sampleRateHz: Int, frameBytes: Int) = fakePlayback
            },
        )
        val callAudioHandler = CallAudioCommandHandler(engine)
        val registry = ShellCommandRegistry()
            .register(callAudioHandler)
        val exitLatch = CountDownLatch(1)
        val server = PortalShellServer(
            port = 0,
            token = "shell-call-token",
            version = 559L,
            registry = registry,
            uidProvider = { 2000 },
            onExitRequested = { exitLatch.countDown() },
        )
        server.startAsync()

        try {
            val client = PortalShellClient(
                port = server.boundPort,
                version = 559L,
                tokenProvider = { "shell-call-token" },
                expectedUid = 2000,
            )

            val ping = client.ping()
            assertNotNull(ping)
            val caps = ping!!.getJSONArray("capabilities")
            assertEquals("core", caps.getString(0))
            assertEquals("call_audio", caps.getString(1))
            assertFalse(ping.getJSONObject("callAudio").getBoolean("active"))

            // Start call audio engine inside uid 2000
            val startReply = client.callAudioStart()!!
            assertTrue(startReply.getBoolean("ok"))
            assertTrue(startReply.getBoolean("active"))
            assertTrue(startReply.getBoolean("routedToTelephony"))
            assertEquals(18, startReply.getInt("outputDeviceType"))
            assertEquals(16_000, startReply.getInt("sampleRate"))
            assertEquals(640, startReply.getInt("frameBytes"))
            val bridgePort = startReply.getInt("port")
            val bridgeToken = startReply.getString("token")
            assertTrue(bridgePort in 1..65535)
            assertTrue(bridgeToken.isNotBlank())

            // Wrong bridge token must be rejected immediately
            Socket("127.0.0.1", bridgePort).use { badSock ->
                badSock.soTimeout = 2_000
                CallAudioBridgeProtocol.writeLineAscii(badSock.getOutputStream(), "AUTH wrong-token")
                val resp = CallAudioBridgeProtocol.readLineAscii(badSock.getInputStream())
                assertEquals(null, resp)
            }

            // Authenticated bridge exchanges 20ms (640-byte) PCM frames in both directions + FRAME_CLEAR
            val downlinkSample = ByteArray(640) { i -> (i and 0xFF).toByte() }
            val uplinkSample = ByteArray(640) { i -> ((255 - i) and 0xFF).toByte() }

            Socket("127.0.0.1", bridgePort).use { bridge ->
                bridge.soTimeout = 3_000
                val rawIn = BufferedInputStream(bridge.getInputStream())
                val rawOut = BufferedOutputStream(bridge.getOutputStream())
                CallAudioBridgeProtocol.writeLineAscii(rawOut, "AUTH $bridgeToken")
                assertEquals("OK", CallAudioBridgeProtocol.readLineAscii(rawIn))

                val dataIn = DataInputStream(rawIn)
                val dataOut = DataOutputStream(rawOut)

                // Downlink: capture -> bridge -> client
                fakeCapture.framesToEmit.offer(downlinkSample)
                val received = CallAudioBridgeProtocol.readFrame(dataIn)
                assertNotNull(received)
                assertEquals(CallAudioBridgeProtocol.FRAME_PCM, received!!.type)
                assertArrayEquals(downlinkSample, received.payload)

                // Uplink: client -> bridge -> playback
                CallAudioBridgeProtocol.writeFrame(dataOut, CallAudioBridgeProtocol.FRAME_PCM, uplinkSample)
                assertTrue("Expected uplink PCM written to playback", fakePlayback.writeLatch.await(3, TimeUnit.SECONDS))
                assertArrayEquals(uplinkSample, fakePlayback.writtenFrames[0])

                // Barge-in interrupt: FRAME_CLEAR -> clearPlaybackQueue() -> flush()
                CallAudioBridgeProtocol.writeFrame(dataOut, CallAudioBridgeProtocol.FRAME_CLEAR)
                assertTrue("Expected flush() on FRAME_CLEAR", fakePlayback.flushLatch.await(3, TimeUnit.SECONDS))
                assertTrue(fakePlayback.flushCount.get() >= 1)
            }

            val statusReply = client.callAudioStatus()!!
            assertTrue(statusReply.getBoolean("active"))
            assertTrue(statusReply.getLong("downlinkFrames") >= 1L)
            assertTrue(statusReply.getLong("uplinkFrames") >= 1L)
            assertTrue(statusReply.getLong("clearedCount") >= 1L)

            // Process exit must automatically stop and release audio hardware (zero leak)
            val exitReply = client.exit()!!
            assertTrue(exitReply.getBoolean("ok"))
            assertTrue(exitLatch.await(3, TimeUnit.SECONDS))
            assertTrue(fakeCapture.stopped.get())
            assertTrue(fakeCapture.released.get())
            assertTrue(fakePlayback.stopped.get())
            assertTrue(fakePlayback.released.get())
        } finally {
            server.close()
        }
    }
}
