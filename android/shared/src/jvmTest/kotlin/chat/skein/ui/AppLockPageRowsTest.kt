package chat.skein.ui

import chat.skein.data.AppLockSlot
import chat.skein.platform.AppLockBiometricAvailability
import chat.skein.resources.Res
import chat.skein.resources.app_lock_fingerprint_note
import chat.skein.resources.app_lock_fingerprint_unavailable
import chat.skein.resources.app_lock_second_added_fingerprint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppLockPageRowsTest {

    private val armedReal = AppLockUi(armed = true, biometricAvailability = AppLockBiometricAvailability.Ready, twoStepPinArmed = true)

    @Test
    fun `before the first local read the page shows its first line and nothing it might have to take back`() {
        assertEquals(listOf(AppLockRow.NotTwoStep), appLockRows(AppLockUi(armed = null)))
    }

    @Test
    fun `with no PIN the page offers Turn on, and nothing that needs a PIN`() {
        val rows = appLockRows(AppLockUi(armed = false, biometricAvailability = AppLockBiometricAvailability.Ready))

        assertEquals(listOf(AppLockRow.NotTwoStep, AppLockRow.TurnOn, AppLockRow.RecommendTwoStep), rows)
        listOf(AppLockRow.SecondPin, AppLockRow.Fingerprint, AppLockRow.FingerprintOpens, AppLockRow.TurnOff).forEach {
            assertFalse(it in rows, "$it must not exist before a PIN does")
        }
    }

    @Test
    fun `once a PIN exists the second PIN and fingerprint rows appear, off by default`() {
        val rows = appLockRows(armedReal)

        assertEquals(
            listOf(
                AppLockRow.NotTwoStep,
                AppLockRow.ChangePin,
                AppLockRow.Timeout,
                AppLockRow.Fingerprint,
                AppLockRow.SecondPin,
                AppLockRow.TurnOff,
            ),
            rows,
            "the agreed order, and no removal row or target row while there is nothing to remove or retarget",
        )
    }

    @Test
    fun `Fingerprint opens appears only with fingerprint on AND a second PIN`() {
        val both = armedReal.copy(fingerprintTarget = AppLockSlot.Real, hasDecoy = true)

        assertFalse(
            AppLockRow.FingerprintOpens in appLockRows(armedReal.copy(fingerprintTarget = AppLockSlot.Real)),
            "finger, no second PIN",
        )
        assertFalse(AppLockRow.FingerprintOpens in appLockRows(armedReal.copy(hasDecoy = true)), "second PIN, no finger")
        assertEquals(
            listOf(
                AppLockRow.NotTwoStep,
                AppLockRow.ChangePin,
                AppLockRow.Timeout,
                AppLockRow.Fingerprint,
                AppLockRow.SecondPin,
                AppLockRow.RemoveSecondPin,
                AppLockRow.FingerprintOpens,
                AppLockRow.TurnOff,
            ),
            appLockRows(both),
        )
    }

    @Test
    fun `the note that ends adding a second PIN sits directly above Fingerprint opens`() {
        val rows = appLockRows(
            armedReal.copy(fingerprintTarget = AppLockSlot.Real, hasDecoy = true, notice = Res.string.app_lock_second_added_fingerprint),
        )
        assertEquals(rows.indexOf(AppLockRow.FingerprintOpens) - 1, rows.indexOf(AppLockRow.SecondPinNotice))
    }

    @Test
    fun `the decoy's page is a one-PIN lock, however the handset is set`() {
        for (target in listOf(null, AppLockSlot.Real, AppLockSlot.Decoy)) {
            val ui = armedReal.copy(decoySession = true, hasDecoy = true, fingerprintTarget = target, notice = null)

            assertEquals(
                listOf(AppLockRow.NotTwoStep, AppLockRow.ChangePin, AppLockRow.Timeout, AppLockRow.Fingerprint),
                appLockRows(ui),
                "fingerprint target $target",
            )
        }
    }

    @Test
    fun `the fingerprint row follows the sensor, in both sessions alike`() {
        for (decoySession in listOf(false, true)) {
            val base = armedReal.copy(decoySession = decoySession)

            val none = base.copy(biometricAvailability = AppLockBiometricAvailability.NoHardware)
            assertFalse(AppLockRow.Fingerprint in appLockRows(none), "no strong sensor: the line would be false")
            assertTrue(
                AppLockRow.Fingerprint in appLockRows(none.copy(fingerprintTarget = AppLockSlot.Real)),
                "but an 'on' can be turned off",
            )

            val nothingSaved = base.copy(biometricAvailability = AppLockBiometricAvailability.NoneSaved)
            assertTrue(AppLockRow.Fingerprint in appLockRows(nothingSaved))
            assertEquals(Res.string.app_lock_fingerprint_unavailable, appLockFingerprintLine(nothingSaved))
            assertEquals(Res.string.app_lock_fingerprint_note, appLockFingerprintLine(base))
        }
    }

    @Test
    fun `the saved-fingerprints-changed line shows under the row, in both sessions alike`() {
        for (decoySession in listOf(false, true)) {
            val rows = appLockRows(armedReal.copy(decoySession = decoySession, fingerprintReset = true))
            assertEquals(rows.indexOf(AppLockRow.Fingerprint) + 1, rows.indexOf(AppLockRow.FingerprintReset))
        }
    }

    @Test
    fun `the Two-step recommendation is a line, shown unless the Two-step PIN is known to be on`() {
        assertTrue(AppLockRow.RecommendTwoStep in appLockRows(armedReal.copy(twoStepPinArmed = false)))
        assertTrue(AppLockRow.RecommendTwoStep in appLockRows(armedReal.copy(twoStepPinArmed = null)))
        assertFalse(AppLockRow.RecommendTwoStep in appLockRows(armedReal.copy(twoStepPinArmed = true)))
    }
}
