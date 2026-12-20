package com.mobilerun.portal.service

import com.mobilerun.portal.api.A11yReadGate
import com.mobilerun.portal.api.ApiResponse
import com.mobilerun.portal.core.TargetDisplay
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

class LiveStateTest {
    @Test fun exactDisplayOnly() {
        assertEquals(123, LiveState.display("/pa/live-state?display=123"))
        for (path in listOf("", "0", "-1", "2&display=3", "x", "2147483648", "2&filter=true")) {
            assertNull(LiveState.display("/pa/live-state?display=$path"))
        }
    }

    @Test fun reusingDisplayNumberCannotReuseSession() {
        val old = TargetDisplay.id
        try {
            TargetDisplay.id = 8
            val before = TargetDisplay.session
            TargetDisplay.id = null
            TargetDisplay.id = 8
            assertNotSame(before, TargetDisplay.session)
        } finally {
            TargetDisplay.id = old
        }
    }

    @Test fun compressedPayloadRetainsAllProperties() {
        val raw = """{"status":"success","result":{"phone_state":{"isEditable":true},"a11y_tree":{"isPassword":true,"text":"美团 📱"}}}"""
        val decoded = GZIPInputStream(LiveState.encode(raw).inputStream()).bufferedReader().use { it.readText() }
        assertEquals(raw, decoded)
    }

    @Test fun timeoutDoesNotJoinOrServePriorRead() {
        val gate = A11yReadGate()
        val release = CountDownLatch(1)
        val ended = CountDownLatch(1)
        try {
            assertEquals(ApiResponse.Error("live_timeout"), gate.fresh(30) {
                release.await(3, TimeUnit.SECONDS)
                ended.countDown()
                ApiResponse.Success("old")
            })
            assertEquals(ApiResponse.Error("live_busy"), gate.fresh(200) { error("must not overlap") })
            release.countDown()
            assertTrue(ended.await(1, TimeUnit.SECONDS))
            var next: ApiResponse = ApiResponse.Error("live_busy")
            for (i in 0..100) {
                next = gate.fresh(500) { ApiResponse.Success("new") }
                if (next != ApiResponse.Error("live_busy")) break
                Thread.sleep(2)
            }
            assertEquals(ApiResponse.Success("new"), next)
            assertEquals(ApiResponse.Error("live_unavailable"), gate.fresh(200) { error("private") })
        } finally {
            release.countDown()
            gate.close()
        }
    }
}
