package chat.skein.platform

/** The window around the app's content. */
interface WindowChrome {
    /**
     * Dark system bars with light icons while a black surround (the media preview) is up;
     * false gives back the theme's own. On a light theme the bars' icons are dark, and they
     * would vanish on the black preview.
     */
    fun setDarkSurround(dark: Boolean)

    /**
     * Keeps the screen on while [on]: a recording running hands-free. The screen timing out
     * stops the activity, and ON_STOP ends a recording, so without it a note longer than the
     * screen timeout was cut off. No window: nothing to keep.
     */
    fun keepScreenOn(on: Boolean) = Unit
}

/** No window to dress: the JVM and test answer. */
object NoWindowChrome : WindowChrome {
    override fun setDarkSurround(dark: Boolean) = Unit
}
