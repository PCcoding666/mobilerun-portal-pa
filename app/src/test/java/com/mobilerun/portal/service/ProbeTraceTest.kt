package com.mobilerun.portal.service

import org.junit.Assert.*
import org.junit.Test

class ProbeTraceTest {
    private val id = "2a509d12-44a9-4772-aad4-006ad1864519"

    private fun trace(route: String, candidate: String?, token: String = "token", supplied: String? = null) =
        ProbeTrace.create(route, candidate, token, supplied, 50, 52, 54, ProbeLogBudget())

    @Test fun keepsOnlyExplicitDiagnosticRoutesAndCanonicalIds() {
        for (route in listOf("/ping", "/version", "/state_full", "/device_status")) {
            val t = trace(route, id)!!
            assertEquals("probe id=$id route=$route receivedMs=50 workerMs=52 startMs=54", t.startLine())
            assertEquals("probe id=$id route=$route finishMs=68 totalMs=18", t.finishLine(68))
            assertEquals("X-Request-ID: $id\r\nServer-Timing: queue;dur=2, headers;dur=2, handler;dur=12\r\n",
                t.responseHeaders(66))
        }
        assertNull(trace("/state_full?filter=secret", id))
        assertNull(trace("/private_input", id))
        assertNull(trace("/pingX", id))
    }

    @Test fun replacesMalformedIdsAndCredentialsBeforeRecordingOrEchoingThem() {
        for ((bad, token, supplied) in listOf(
            Triple("\nX-secret", "token", null), Triple("manager@example.com", "token", null),
            Triple(id, id.uppercase(), null), Triple(id, "token", id),
        )) {
            val t = trace("/ping", bad, token, supplied)!!
            assertFalse((t.startLine() + t.finishLine(98) + t.responseHeaders(99)).contains(bad))
        }
    }

    @Test fun capsLogVolumeEvenWhenTheEndpointIsPublic() {
        val budget = ProbeLogBudget()
        repeat(120) { assertTrue(budget.acquire(5)) }
        assertFalse(budget.acquire(60_004))
        assertTrue(budget.acquire(60_005))
    }
}
