package com.mobilerun.portal.shell

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.cert.X509Certificate

class PortalShellLauncherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun launchCommandDetachesFromPtyWithSetsidDashDTrapHupAndPortReadinessWait() {
        val cmd = PortalShellLauncher.buildLaunchCommand(
            apkPath = "/data/app/~~abc==/com.mobilerun.portal-xyz/base.apk",
            mainClass = PortalShellServerMain::class.java.name,
            port = 47812,
            token = "tok_ABC-123_xyz",
            version = 1735142400000L,
        )

        assertTrue(cmd.startsWith("trap '' HUP; pkill -f '^portal_pa_shell'; sleep 0.3; "))
        assertTrue(cmd.contains("if setsid -d true 2>/dev/null; then setsid -d env CLASSPATH='/data/app/~~abc==/com.mobilerun.portal-xyz/base.apk' app_process /system/bin --nice-name=portal_pa_shell "))
        assertTrue(cmd.contains("else nohup env CLASSPATH='/data/app/~~abc==/com.mobilerun.portal-xyz/base.apk' app_process /system/bin --nice-name=portal_pa_shell "))
        assertTrue(cmd.contains("com.mobilerun.portal.shell.PortalShellServerMain 47812 'tok_ABC-123_xyz' 1735142400000 </dev/null >/dev/null 2>&1 &"))
        assertTrue("Must wait for listening port 47812 (0xBAC4) before closing PTY", cmd.contains(":BAC4 .* 0A "))
    }

    @Test
    fun launchCommandSafelySingleQuotesSpecialCharacters() {
        val cmd = PortalShellLauncher.buildLaunchCommand(
            apkPath = "/data/app/it's a path/\$(evil)/base.apk",
            mainClass = "com.mobilerun.portal.shell.PortalShellServerMain",
            port = 47812,
            token = "tok'en\$`id`",
            version = 42L,
        )

        assertTrue(cmd.contains("CLASSPATH='/data/app/it'\"'\"'s a path/\$(evil)/base.apk'"))
        assertTrue(cmd.contains("'tok'\"'\"'en\$`id`'"))
    }

    @Test
    fun launchCommandRejectsInvalidArguments() {
        assertThrowsIllegalArgument {
            PortalShellLauncher.buildLaunchCommand("", "com.example.Main", 47812, "tok", 1L)
        }
        assertThrowsIllegalArgument {
            PortalShellLauncher.buildLaunchCommand("/a.apk", "com.example.Main;rm -rf /", 47812, "tok", 1L)
        }
        assertThrowsIllegalArgument {
            PortalShellLauncher.buildLaunchCommand("/a.apk", "com.example.Main", 0, "tok", 1L)
        }
        assertThrowsIllegalArgument {
            PortalShellLauncher.buildLaunchCommand("/a.apk", "com.example.Main", 70000, "tok", 1L)
        }
        assertThrowsIllegalArgument {
            PortalShellLauncher.buildLaunchCommand("/a.apk", "com.example.Main", 47812, "", 1L)
        }
    }

    @Test
    fun pairingInputValidationAcceptsSixDigitsAndRejectsMalformed() {
        assertEquals("123456", PortalShellLauncher.validatePairingInputs(37123, " 123456 "))
        assertThrowsIllegalArgument { PortalShellLauncher.validatePairingInputs(0, "123456") }
        assertThrowsIllegalArgument { PortalShellLauncher.validatePairingInputs(65536, "123456") }
        assertThrowsIllegalArgument { PortalShellLauncher.validatePairingInputs(37123, "12345") }
        assertThrowsIllegalArgument { PortalShellLauncher.validatePairingInputs(37123, "1234567") }
        assertThrowsIllegalArgument { PortalShellLauncher.validatePairingInputs(37123, "12ab56") }
    }

    @Test
    fun pairingSessionStatePreservesDiscoveredPortOnReEntry() {
        val state = PairingSessionState()

        assertEquals(PairingSessionState.BeginAction.START_MDNS_SHOW_WAITING, state.onBegin())
        assertTrue(state.mdnsActive)
        assertEquals(-1, state.pairingPort)

        // Re-entry before port discovery keeps mDNS running without clobbering state.
        assertEquals(PairingSessionState.BeginAction.KEEP_MDNS_SHOW_WAITING, state.onBegin())

        // mDNS discovers port 39821.
        assertTrue(state.onPortDiscovered(39821))
        assertEquals(39821, state.pairingPort)
        assertFalse("Duplicate port callback should be ignored", state.onPortDiscovered(39821))
        assertFalse("Out-of-range port should be ignored", state.onPortDiscovered(0))

        // Critical HyperOS fix: re-entering begin() MUST keep pairingPort and re-post Enter code!
        assertEquals(PairingSessionState.BeginAction.KEEP_MDNS_SHOW_CODE_PROMPT, state.onBegin())
        assertEquals(39821, state.pairingPort)

        // Explicit forceRestart cleanly resets port and requests mDNS rebuild.
        assertEquals(
            PairingSessionState.BeginAction.RESTART_MDNS_SHOW_WAITING,
            state.onBegin(forceRestart = true),
        )
        assertEquals(-1, state.pairingPort)
        assertTrue(state.mdnsActive)

        state.onStopped()
        assertFalse(state.mdnsActive)
        assertEquals(-1, state.pairingPort)
    }

    @Test
    fun adbKeyStoreGeneratesAndPersistsRsaKeyPairAndCertificate() {
        val dir = tempFolder.newFolder("adb-keystore")
        val first = AdbKeyStore(dir)
        val second = AdbKeyStore(dir)

        assertArrayEquals(first.privateKey.encoded, second.privateKey.encoded)
        assertArrayEquals(first.certificate.encoded, second.certificate.encoded)
        val x509 = first.certificate as X509Certificate
        assertTrue(x509.subjectX500Principal.name.contains("mobilerun-portal-pa"))
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
