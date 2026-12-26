package com.mobilerun.portal.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class PortalCallControllerTest {

    private class FakeCallHandle(
        override val number: String,
        override var state: String = CallSnapshot.STATE_DIALING,
        override val direction: String = CallSnapshot.DIRECTION_OUTGOING,
        var allowBackgroundAudio: Boolean = true,
    ) : ManagedCallHandle {
        val actions = CopyOnWriteArrayList<String>()
        val dtmfPlayed = CopyOnWriteArrayList<Char>()

        override fun answer() {
            actions.add("answer")
            state = CallSnapshot.STATE_ACTIVE
        }

        override fun reject(reason: String?) {
            actions.add("reject")
            state = CallSnapshot.STATE_ENDED
        }

        override fun disconnect() {
            actions.add("disconnect")
            state = CallSnapshot.STATE_ENDED
        }

        override fun hold() {
            actions.add("hold")
            state = CallSnapshot.STATE_HOLDING
        }

        override fun unhold() {
            actions.add("unhold")
            state = CallSnapshot.STATE_ACTIVE
        }

        override fun playDtmfTone(digit: Char) {
            dtmfPlayed.add(digit)
        }

        override fun stopDtmfTone() {
            actions.add("stopDtmf")
        }

        override fun enterBackgroundAudioProcessing(): Boolean {
            actions.add("enterBgAudio")
            return allowBackgroundAudio
        }

        override fun exitBackgroundAudioProcessing(shouldRing: Boolean): Boolean {
            actions.add("exitBgAudio")
            return true
        }
    }

    private class FakePlatformBridge(var defaultDialer: Boolean) : CallPlatformBridge {
        var onPlace: ((String, Boolean) -> PlaceCallOutcome)? = null
        val placedCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()

        override fun isDefaultDialer(): Boolean = defaultDialer

        override fun placeOutgoingCall(normalizedNumber: String, silent: Boolean): PlaceCallOutcome {
            placedCalls.add(normalizedNumber to silent)
            return onPlace?.invoke(normalizedNumber, silent) ?: PlaceCallOutcome.Initiated
        }
    }

    @Test
    fun enforcesPhoneAndDtmfValidatorsStrictly() {
        assertTrue(PortalCallValidators.isValidPhoneNumber("10086"))
        assertTrue(PortalCallValidators.isValidPhoneNumber("+86 138-0013-8000"))
        assertTrue(PortalCallValidators.isValidPhoneNumber("*#06#"))
        assertFalse(PortalCallValidators.isValidPhoneNumber(""))
        assertFalse(PortalCallValidators.isValidPhoneNumber("12"))
        assertFalse(PortalCallValidators.isValidPhoneNumber("   ---  "))
        assertFalse(PortalCallValidators.isValidPhoneNumber("10086;rm -rf /"))
        assertFalse(PortalCallValidators.isValidPhoneNumber("13800138000abc"))

        assertTrue(PortalCallValidators.isValidDtmfDigits("1234*#,0"))
        assertFalse(PortalCallValidators.isValidDtmfDigits(""))
        assertFalse(PortalCallValidators.isValidDtmfDigits("12A3"))
        assertFalse(PortalCallValidators.isValidDtmfDigits("12;3"))
    }

    @Test
    fun rejectsAllCallMutationsWith409WhenDefaultDialerNotGranted() {
        val registry = PortalCallRegistry()
        val bridge = FakePlatformBridge(defaultDialer = false)
        val controller = PortalCallController(bridge, registry, sleepMs = {})

        // Read-only status still succeeds cleanly
        val status = controller.status(shellRunning = true, callAudioReady = true)
        assertFalse(status.getBoolean("defaultDialer"))
        assertTrue(status.getBoolean("shellRunning"))
        assertTrue(status.getBoolean("callAudioReady"))
        assertTrue(status.isNull("activeCall"))

        val placeErr = controller.place("10086", silent = true) as CallActionResult.Error
        assertEquals(409, placeErr.httpStatus)
        assertEquals(PortalCallController.ERR_DEFAULT_DIALER_REQUIRED, placeErr.code)
        assertTrue(bridge.placedCalls.isEmpty())

        val answerErr = controller.answer() as CallActionResult.Error
        assertEquals(409, answerErr.httpStatus)
        assertEquals(PortalCallController.ERR_DEFAULT_DIALER_REQUIRED, answerErr.code)

        val hangupErr = controller.hangup() as CallActionResult.Error
        assertEquals(409, hangupErr.httpStatus)
        assertEquals(PortalCallController.ERR_DEFAULT_DIALER_REQUIRED, hangupErr.code)

        val dtmfErr = controller.dtmf("123#") as CallActionResult.Error
        assertEquals(409, dtmfErr.httpStatus)
        assertEquals(PortalCallController.ERR_DEFAULT_DIALER_REQUIRED, dtmfErr.code)
    }

    @Test
    fun supportsFullSilentCallLifecycleDtmfAndHoldUnhold() {
        val registry = PortalCallRegistry()
        val bridge = FakePlatformBridge(defaultDialer = true)
        val observedStates = CopyOnWriteArrayList<String>()
        registry.addListener { observedStates.add("${it.callId}:${it.state}") }

        var liveHandle: FakeCallHandle? = null
        bridge.onPlace = { number, _ ->
            val h = FakeCallHandle(number = number, state = CallSnapshot.STATE_DIALING)
            liveHandle = h
            registry.onCallAdded(h)
            PlaceCallOutcome.Initiated
        }

        val controller = PortalCallController(
            platformBridge = bridge,
            registry = registry,
            dtmfToneDurationMs = 0L,
            dtmfPauseDurationMs = 0L,
            sleepMs = {},
        )

        val placed = controller.place("+86 138-0013-8000", silent = true) as CallActionResult.Success
        val callId = placed.payload.getString("callId")
        assertEquals("dialing", placed.payload.getString("state"))
        assertTrue(placed.payload.getBoolean("silent"))
        assertEquals("+8613800138000", bridge.placedCalls[0].first)
        assertNotNull(liveHandle)

        // Apply silent background audio takeover
        assertTrue(controller.applySilentModeIfEnabled(callId))
        assertTrue(liveHandle!!.actions.contains("enterBgAudio"))
        assertTrue(registry.getSnapshot(callId)!!.backgroundAudioActive)

        // Transition to active
        registry.onCallStateChanged(liveHandle!!, CallSnapshot.STATE_ACTIVE)
        assertEquals("active", registry.activeCall()!!.state)

        // Hold & Unhold
        val holdRes = controller.hold(callId) as CallActionResult.Success
        assertEquals("holding", holdRes.payload.getString("state"))
        val unholdRes = controller.unhold(callId) as CallActionResult.Success
        assertEquals("active", unholdRes.payload.getString("state"))

        // DTMF with pause comma
        val dtmfRes = controller.dtmf("12,3#", callId) as CallActionResult.Success
        assertTrue(dtmfRes.payload.getBoolean("sent"))
        assertEquals(listOf('1', '2', '3', '#'), liveHandle!!.dtmfPlayed.toList())

        // Hangup
        val hangupRes = controller.hangup(callId) as CallActionResult.Success
        assertEquals("ended", hangupRes.payload.getString("state"))
        assertNull(registry.activeCall())
        assertTrue(liveHandle!!.actions.contains("disconnect"))
    }

    @Test
    fun reflectionDegradesGracefullyWhenBackgroundAudioMethodMissing() {
        val entered = AtomicBoolean(false)
        val supportedCall = object {
            @Suppress("unused")
            fun enterBackgroundAudioProcessing() {
                entered.set(true)
            }
        }
        assertTrue(BackgroundAudioReflection.enter(supportedCall))
        assertTrue(entered.get())

        val unsupportedCall = Any()
        assertFalse(BackgroundAudioReflection.enter(unsupportedCall))
        assertFalse(BackgroundAudioReflection.exit(unsupportedCall))
    }

    @Test
    fun mapsTelecomAudioProcessingAndSimulatedRingingStatesAccurately() {
        assertEquals(
            CallSnapshot.STATE_ACTIVE,
            PortalInCallService.mapTelecomState(PortalInCallService.TELECOM_STATE_AUDIO_PROCESSING),
        )
        assertEquals(
            CallSnapshot.STATE_RINGING,
            PortalInCallService.mapTelecomState(PortalInCallService.TELECOM_STATE_SIMULATED_RINGING),
        )
    }
}
