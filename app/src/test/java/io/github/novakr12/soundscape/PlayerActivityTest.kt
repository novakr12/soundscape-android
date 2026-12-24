package io.github.novakr12.soundscape

import android.os.Looper
import android.view.View
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerActivityTest {
    @Test
    fun backFromTheTroubleScreenShowsTheEarlierPage() {
        Settings.local(RuntimeEnvironment.getApplication()).server = "https://a.b"
        val controller = Robolectric.buildActivity(PlayerActivity::class.java).create().start()
        val activity = controller.get()
        val trouble = activity.findViewById<View>(R.id.trouble)
        val web = shadowOf(activity.findViewById<WebView>(R.id.web))
        web.pushEntryToHistory("https://a.b/music")
        web.pushEntryToHistory("https://a.b/feed")
        trouble.visibility = View.VISIBLE
        activity.onBackPressedDispatcher.onBackPressed()
        web.lastEvaluatedJavascriptCallback.onReceiveValue("false")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, trouble.visibility)
        assertEquals(1, web.goBackInvocations)
        controller.stop().destroy()
    }
}
