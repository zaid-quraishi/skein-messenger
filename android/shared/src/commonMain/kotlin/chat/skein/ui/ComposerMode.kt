package chat.skein.ui

/** What the composer's round button is. */
enum class ComposerMode {
    Send,
    Mic,
    Confirm,
    SendDisabled,

    /** A kept voice recording waits: the button sends it; the mic is not offered. */
    SendVoice,
}

/**
 * The round button: ✓ while editing, Send with text, else the mic, except in an unanswered
 * request, where voice notes are attachments the request gate hides, so Send shows disabled. A
 * kept voice note is sent by it only while the field is empty: visible text is never sent as
 * voice. The note then owns the input row, so the two do not meet on screen.
 */
internal fun composerMode(hasText: Boolean, editing: Boolean, attachments: Boolean, voiceDraft: Boolean = false): ComposerMode = when {
    editing -> ComposerMode.Confirm
    hasText -> ComposerMode.Send
    voiceDraft -> ComposerMode.SendVoice
    attachments -> ComposerMode.Mic
    else -> ComposerMode.SendDisabled
}

internal object ComposerTags {
    const val PILL = "composerPill"
}
