package net.sisyphos.app.ui.nav

object Routes {
    const val PAIRING = "pairing"
    const val REPAIR = "repair"
    const val MAIN = "main"
    const val CHATS = "chats"
    const val MODELS = "models"
    const val SERVER = "server"
    const val SETTINGS = "settings"
    const val TOOLS = "tools"

    /**
     * A chat screen; `new` stands for a conversation that is created with its first message. `share` is the serial of
     * the share (from another app) this new chat was opened for, so only this screen takes it ([net.sisyphos.app.ShareInbox]).
     */
    const val CHAT = "chat/{id}?share={share}"
    const val NEW_CHAT = "new"
    const val NO_SHARE = -1L

    /** The id is percent-encoded, so no id (not even a hostile one) can break the route pattern or `navigate`. */
    fun chat(id: String?, share: Long? = null): String =
        "chat/${if (id == null) NEW_CHAT else java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}" +
            if (id == null && share != null) "?share=$share" else ""
}

/** The graph's start destination: pairing until a certificate chain is stored. */
fun startRoute(hasChain: Boolean): String = if (hasChain) Routes.MAIN else Routes.PAIRING
