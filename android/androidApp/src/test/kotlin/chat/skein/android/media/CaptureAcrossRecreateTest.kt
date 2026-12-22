package chat.skein.android.media

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CaptureAcrossRecreateTest {

    private val output = Uri.parse("content://x/outbox/capture-a.jpg")
    private val scope = CoroutineScope(Dispatchers.Main.immediate)

    @After
    fun close() = scope.cancel()

    /**
     * Starts a capture on [pickers] from a resumed activity; the result, and the camera's
     * request code.
     */
    private fun startCapture(pickers: ActivityMediaPickers): Triple<ActivityController<ComponentActivity>, Array<Boolean?>, Int> {
        val first = Robolectric.buildActivity(ComponentActivity::class.java).create()
        pickers.attach(first.get())
        first.start().resume()
        val result = arrayOf<Boolean?>(null)
        scope.launch { result[0] = pickers.capture(output, video = false) }
        shadowOf(Looper.getMainLooper()).idle()
        val requestCode = shadowOf(first.get()).nextStartedActivityForResult.requestCode
        return Triple(first, result, requestCode)
    }

    @Test
    fun `a capture survives the activity being recreated while the camera is open`() {
        val pickers = ActivityMediaPickers()
        val (first, result, requestCode) = startCapture(pickers)

        val saved = Bundle()
        first.pause().stop().saveInstanceState(saved)
        first.destroy()
        pickers.detach(changingConfigurations = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("nothing is decided while the activity is rebuilt", null, result[0])

        val second = Robolectric.buildActivity(ComponentActivity::class.java).create(saved)
        pickers.attach(second.get())
        second.start()
        second.get().activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, null)
        second.resume()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the camera's RESULT_OK reaches the capture", true, result[0])
    }

    @Test
    fun `a finishing activity resolves a capture as not saved`() {
        val pickers = ActivityMediaPickers()
        val (first, result, _) = startCapture(pickers)

        first.pause().stop().destroy()
        pickers.detach(changingConfigurations = false)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("no coroutine is left waiting", false, result[0])
    }
}
