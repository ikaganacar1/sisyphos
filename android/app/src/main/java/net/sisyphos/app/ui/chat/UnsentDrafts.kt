package net.sisyphos.app.ui.chat

/**
 * Text that could not be sent while its screen was gone (a new chat left right after "Gönder", its create call
 * failing later). The next new chat starts with it, so a typed message is never dropped. In memory only.
 */
object UnsentDrafts {
    private var text: String? = null

    @Synchronized
    fun keep(add: String) {
        if (add.isBlank()) return
        text = listOfNotNull(text, add).joinToString("\n\n")
    }

    @Synchronized
    fun take(): String? = text.also { text = null }
}
