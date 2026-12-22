package net.sisyphos.app.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import net.sisyphos.app.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TurkishStringsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun theFormalAddressAndTheExactWordsAreUsed() {
        assertEquals("Sisyphos telefonunuzda bir işlem yapmak istiyor", context.getString(R.string.notification_tool_title))
        assertEquals("Başlangıç: 13:58", context.getString(R.string.server_alert_since, "13:58"))
        assertEquals(
            "Bu öneri dışarıdan gelen bir metin (web sayfası, ek ya da yapıştırılan metin) okunduktan sonra geldi.",
            context.getString(R.string.card_forced),
        )
    }
}
