package net.sisyphos.app

import net.sisyphos.app.data.Ulid
import net.sisyphos.app.ui.nav.Routes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentInputTest {
    private val send = IntentInput.ACTION_SEND

    @Test
    fun onlyAValidUlidOpensAConversation() {
        val id = Ulid.generate()
        assertEquals(id, IntentInput.conversationId(id))
        for (bad in listOf(null, "", "new", id.lowercase(), id + "0", id.dropLast(1), "../../x", "chat/new",
            id.replaceRange(0, 1, "U"), id.replaceRange(0, 1, "I"), id.replaceRange(0, 1, "/"), "$id\n")) {
            assertNull(bad, IntentInput.conversationId(bad))
        }
    }

    @Test
    fun theChatRouteEncodesTheId() {
        assertEquals("chat/new", Routes.chat(null))
        assertEquals("chat/01HZ", Routes.chat("01HZ"))
        val route = Routes.chat("a/b?c=d#e f%")
        assertFalse(route.removePrefix("chat/").contains('/'))
        assertEquals("chat/a%2Fb%3Fc%3Dd%23e%20f%25", route)
    }

    @Test
    fun aContentStreamOfAnAllowedTypeIsAFileShare() {
        assertEquals(ShareRequest.File("content://a/1", "image/jpeg"), IntentInput.parseShare(send, "image/jpeg", "content://a/1", null))
        assertEquals(ShareRequest.File("content://a/1", "application/pdf"), IntentInput.parseShare(send, "application/pdf", "content://a/1", null))
        assertEquals(ShareRequest.File("content://a/1", "text/plain"), IntentInput.parseShare(send, "TEXT/Plain; charset=utf-8", "content://a/1", "ignored"))
        assertEquals(ShareRequest.File("content://a/1", "image/webp"), IntentInput.parseShare(send, "image/webp", " content://a/1 ", null))
    }

    @Test
    fun otherSchemesAndTypesAreIgnored() {
        assertNull(IntentInput.parseShare(send, "image/png", "file:///sdcard/x.png", null))
        assertNull(IntentInput.parseShare(send, "image/png", "http://evil/x.png", null))
        assertNull(IntentInput.parseShare(send, "image/png", "content://", null))
        assertNull(IntentInput.parseShare(send, "image/png", "javascript:alert(1)", "text"))
        assertNull(IntentInput.parseShare(send, "application/zip", "content://a/1", null))
        assertNull(IntentInput.parseShare(send, "*/*", "content://a/1", null))
        assertNull(IntentInput.parseShare(send, null, "content://a/1", null))
        assertNull(IntentInput.parseShare("android.intent.action.VIEW", "image/png", "content://a/1", null))
        assertNull(IntentInput.parseShare(null, "text/plain", null, "hi"))
    }

    @Test
    fun plainTextGoesToTheDraft() {
        assertEquals(ShareRequest.Text("merhaba"), IntentInput.parseShare(send, "text/plain", null, "merhaba"))
        assertEquals(ShareRequest.Text("x"), IntentInput.parseShare(send, null, null, "x"))
        assertNull(IntentInput.parseShare(send, "text/plain", null, "   "))
        assertNull(IntentInput.parseShare(send, "text/plain", null, null))
        assertNull(IntentInput.parseShare(send, "image/png", null, "caption only"))
        val long = IntentInput.parseShare(send, "text/plain", null, "a".repeat(40_000)) as ShareRequest.Text
        assertEquals(IntentInput.MAX_SHARED_TEXT, long.text.length)
    }

    @Test
    fun shareTypes() {
        assertTrue(IntentInput.isAllowedShareType("image/heic"))
        assertTrue(IntentInput.isAllowedShareType("text/markdown"))
        assertFalse(IntentInput.isAllowedShareType("image/"))
        assertFalse(IntentInput.isAllowedShareType("text/"))
        assertFalse(IntentInput.isAllowedShareType("video/mp4"))
    }
}
