package net.sisyphos.app

import net.sisyphos.app.ui.nav.Routes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShareInboxTest {
    @Test
    fun onlyTheScreenOpenedForAShareTakesIt() {
        val inbox = ShareInbox()
        val first = inbox.offer(SharedContent.Text("Pilim kaç?"))
        assertEquals(SharedContent.Text("Pilim kaç?"), inbox.take(first.serial))
        // A second share while the first new chat is still on screen: that older screen must not take it.
        val second = inbox.offer(SharedContent.Text("Bugün hava nasıl?"))
        assertNull(inbox.take(first.serial))
        assertEquals(SharedContent.Text("Bugün hava nasıl?"), inbox.take(second.serial))
    }

    @Test
    fun aShareIsTakenExactlyOnce() {
        val inbox = ShareInbox()
        val share = inbox.offer(SharedContent.Text("x"))
        assertEquals(SharedContent.Text("x"), inbox.take(share.serial))
        assertNull(inbox.take(share.serial))
        assertNull(inbox.pending.value)
    }

    @Test
    fun aNewShareReplacesOneNobodyTookYet() {
        val inbox = ShareInbox()
        val stale = inbox.offer(SharedContent.Text("eski"))
        val fresh = inbox.offer(SharedContent.Text("yeni"))
        assertNull(inbox.take(stale.serial))
        assertEquals(SharedContent.Text("yeni"), inbox.take(fresh.serial))
    }

    @Test
    fun serialsDoNotRepeatAcrossProcesses() {
        // A restored `chat/new?share=N` of the old process must not take the first share of the new one.
        val oldProcess = ShareInbox().offer(SharedContent.Text("a")).serial
        val newInbox = ShareInbox()
        val fresh = newInbox.offer(SharedContent.Text("b"))
        assertNotEquals(oldProcess, fresh.serial)
        assertNull(newInbox.take(oldProcess))
        assertEquals(SharedContent.Text("b"), newInbox.take(fresh.serial))
    }

    @Test
    fun theShareSerialRidesOnlyOnANewChatRoute() {
        assertEquals("chat/new?share=7", Routes.chat(null, 7))
        assertEquals("chat/new", Routes.chat(null))
        assertEquals("chat/01HZ", Routes.chat("01HZ", 7))
    }
}
