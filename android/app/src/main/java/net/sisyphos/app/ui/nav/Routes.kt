package net.sisyphos.app.ui.nav

object Routes {
    const val PAIRING = "pairing"
    const val REPAIR = "repair"
    const val MAIN = "main"
    const val CHATS = "chats"
    const val MODELS = "models"
    const val SERVER = "server"
    const val SETTINGS = "settings"
}

/** The graph's start destination: pairing until a certificate chain is stored. */
fun startRoute(hasChain: Boolean): String = if (hasChain) Routes.MAIN else Routes.PAIRING
