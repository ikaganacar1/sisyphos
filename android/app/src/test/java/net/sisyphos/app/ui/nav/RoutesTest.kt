package net.sisyphos.app.ui.nav

import org.junit.Assert.assertEquals
import org.junit.Test

class RoutesTest {
    @Test
    fun startsAtPairingWithoutChain() {
        assertEquals(Routes.PAIRING, startRoute(hasChain = false))
    }

    @Test
    fun startsAtMainWithChain() {
        assertEquals(Routes.MAIN, startRoute(hasChain = true))
    }
}
