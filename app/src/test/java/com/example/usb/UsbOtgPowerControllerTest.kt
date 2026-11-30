package com.example.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests verifying [UsbOtgPowerController]:
 * - Unrooted Android honestly reports OS restriction without faking trickle/disabled state
 * - Rooted device with OTG current-limit + Type-C power_role nodes applies TRICKLE (100000 uA),
 *   DISABLED (sink), and restores DEFAULT (original uA + source) with sysfs read-back verification
 */
class UsbOtgPowerControllerTest {

    private class FakeRootShell(
        private val isRooted: Boolean,
        private val sysfs: MutableMap<String, String> = mutableMapOf()
    ) : RootShellExecutor {

        override fun runRootCommand(command: String, timeoutMs: Long): Pair<Int, String> {
            if (!isRooted) return Pair(1, "su not found")
            if (command == "id -u") return Pair(0, "0")

            val existsMatch = Regex("^\\[ -e '([^']+)' \\]$").find(command)
            if (existsMatch != null) {
                val path = existsMatch.groupValues[1]
                return if (sysfs.containsKey(path)) Pair(0, "") else Pair(1, "")
            }

            val catMatch = Regex("^cat '([^']+)'$").find(command)
            if (catMatch != null) {
                val path = catMatch.groupValues[1]
                val value = sysfs[path] ?: return Pair(1, "No such file")
                return Pair(0, value)
            }

            val writeMatch = Regex("^printf '%s' '([^']+)' > '([^']+)'$").find(command)
            if (writeMatch != null) {
                val value = writeMatch.groupValues[1]
                val path = writeMatch.groupValues[2]
                if (!sysfs.containsKey(path)) return Pair(1, "No such file")
                sysfs[path] = when {
                    path.endsWith("power_role") && value == "sink" -> "source [sink]"
                    path.endsWith("power_role") && value == "source" -> "[source] sink"
                    else -> value
                }
                return Pair(0, "")
            }

            return Pair(1, "Unsupported command: $command")
        }

        override fun readReadableFile(path: String): String? = sysfs[path]
    }

    @Test
    fun unrootedDevice_honestlyReportsOsRestrictionAndDoesNotFakeDisabledOrTrickle() {
        val controller = UsbOtgPowerController(
            context = null,
            shell = FakeRootShell(isRooted = false)
        )

        val afterTrickle = controller.applyChargeMode(UsbOtgChargeMode.TRICKLE, UsbOtgPowerState())
        assertTrue(afterTrickle.chargingEnabled)
        assertEquals(UsbOtgChargeMode.DEFAULT, afterTrickle.activeAppliedMode)
        assertTrue(afterTrickle.statusIsWarning)
        assertTrue(afterTrickle.statusMessage.orEmpty().contains("Blocked by Android OS"))

        val afterDisable = controller.applyChargeMode(UsbOtgChargeMode.DISABLED, afterTrickle)
        assertTrue(afterDisable.chargingEnabled)
        assertEquals(UsbOtgChargeMode.DEFAULT, afterDisable.activeAppliedMode)
        assertTrue(afterDisable.statusIsWarning)
    }

    @Test
    fun rootedDevice_appliesTrickleAndDisableAndRestoresOriginalDefaultCurrent() {
        val powerRolePath = "/sys/class/typec/port0/power_role"
        val currentLimitPath = "/sys/class/power_supply/usb/otg_current_max"
        val fakeSysfs = mutableMapOf(
            powerRolePath to "[source] sink",
            currentLimitPath to "900000"
        )
        val controller = UsbOtgPowerController(
            context = null,
            shell = FakeRootShell(isRooted = true, sysfs = fakeSysfs)
        )

        // 1. Switch to Trickle (~100 mA)
        val trickleState = controller.applyChargeMode(UsbOtgChargeMode.TRICKLE, UsbOtgPowerState())
        assertTrue(trickleState.chargingEnabled)
        assertEquals(UsbOtgChargeMode.TRICKLE, trickleState.activeAppliedMode)
        assertFalse(trickleState.statusIsWarning)
        assertEquals("100000", fakeSysfs[currentLimitPath])

        // 2. Disable charging completely via Type-C power_role = sink
        val disabledState = controller.applyChargeMode(UsbOtgChargeMode.DISABLED, trickleState)
        assertFalse(disabledState.chargingEnabled)
        assertEquals(UsbOtgChargeMode.DISABLED, disabledState.activeAppliedMode)
        assertFalse(disabledState.statusIsWarning)
        assertEquals("source [sink]", fakeSysfs[powerRolePath])

        // 3. Re-enable default charging -> restores original 900000 uA and source role
        val restoredState = controller.applyChargeMode(UsbOtgChargeMode.DEFAULT, disabledState)
        assertTrue(restoredState.chargingEnabled)
        assertEquals(UsbOtgChargeMode.DEFAULT, restoredState.activeAppliedMode)
        assertFalse(restoredState.statusIsWarning)
        assertEquals("[source] sink", fakeSysfs[powerRolePath])
        assertEquals("900000", fakeSysfs[currentLimitPath])
    }
}
