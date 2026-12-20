package com.mobilerun.portal.api

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import com.mobilerun.portal.core.StateRepository
import io.mockk.every
import io.mockk.mockk
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceStatusTest {
    @Test fun systemPowerAndLockReadWithoutAccessibility() {
        val ctx = mockk<Context>()
        val power = mockk<PowerManager>()
        val keyguard = mockk<KeyguardManager>()
        every { ctx.getSystemService(PowerManager::class.java) } returns power
        every { ctx.getSystemService(KeyguardManager::class.java) } returns keyguard
        val handler = ApiHandler(StateRepository(null), { null }, { error("unused") }, { "test" }, ctx)
        try {
            for (interactive in listOf(false, true)) for (locked in listOf(false, true)) {
                every { power.isInteractive } returns interactive
                every { keyguard.isKeyguardLocked } returns locked
                val result = JSONObject(handler.getDeviceStatus().toJson())
                assertEquals("success", result.getString("status"))
                val flags = result.getJSONObject("result")
                assertEquals(2, flags.length())
                assertEquals(interactive, flags.get("interactive"))
                assertEquals(locked, flags.get("keyguardLocked"))
            }
            every { ctx.getSystemService(PowerManager::class.java) } returns null
            assertTrue(handler.getDeviceStatus() is ApiResponse.Error)
        } finally {
            handler.close()
        }
    }
}
