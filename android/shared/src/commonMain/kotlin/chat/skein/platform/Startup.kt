package chat.skein.platform

/**
 * The startup seam.
 *
 * Two things live here, both of which are Android APIs that `commonMain` cannot touch —
 * `Activity.reportFullyDrawn()` and `android.os.Trace` — and both of which have to be *called*
 * from shared code because the moments they mark are in shared code.
 *
 * Default implementations are no-ops, so the JVM target and every test get the real code path
 * with none of the platform machinery.
 */
interface StartupReporter {
    fun reportFullyDrawn() {}

    fun beginSection(name: String) {}

    fun endSection(name: String) {}
}

/**
 * Runs [block] inside a trace section named [name].
 *
 * `try`/`finally` rather than a plain pair of calls: an unbalanced section silently corrupts
 * every enclosing section in the trace, and the moment that happens is the moment something
 * threw, which is the moment you most want the trace to be readable.
 */
inline fun <T> StartupReporter.section(name: String, block: () -> T): T {
    beginSection(name)

    return try {
        block()
    } finally {
        endSection(name)
    }
}

/** The default for the JVM target and for tests: measures nothing, costs nothing. */
object NoopStartupReporter : StartupReporter

/** Trace section names, shared so the benchmark and the client cannot disagree. */
object StartupPhase {
    const val APP_ON_CREATE = "skein.app_on_create"
    const val ACTIVITY_SET_CONTENT = "skein.activity_set_content"
    const val CHAT_LIST_QUERY = "skein.chat_list_query"
    const val CHAT_LIST_FIRST_FRAME = "skein.chat_list_first_frame"
}
