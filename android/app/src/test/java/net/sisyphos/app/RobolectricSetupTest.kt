package net.sisyphos.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobolectricSetupTest {
    @Test
    fun theApplicationContextIsAvailable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("net.sisyphos.app", context.packageName)
    }
}
