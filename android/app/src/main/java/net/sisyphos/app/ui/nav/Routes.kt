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

    /** A chat screen; `new` stands for a conversation that is created with its first message. */
    const val CHAT = "chat/{id}"
    const val NEW_CHAT = "new"

    /** The id is percent-encoded, so no id (not even a hostile one) can break the route pattern or `navigate`. */
    fun chat(id: String?): String =
        "chat/${if (id == null) NEW_CHAT else java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}"
}

/** The graph's start destination: pairing until a certificate chain is stored. */
fun startRoute(hasChain: Boolean): String = if (hasChain) Routes.MAIN else Routes.PAIRING
