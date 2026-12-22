package chat.skein.db

import app.cash.sqldelight.db.SqlDriver

/** The pragmas every driver must apply in its open callback. */
val SKEIN_PRAGMAS: List<String> = listOf(
    "PRAGMA journal_mode = WAL",
    "PRAGMA synchronous = NORMAL",
    "PRAGMA foreign_keys = OFF",
    "PRAGMA busy_timeout = 3000",
)

fun SqlDriver.applySkeinPragmas() {
    SKEIN_PRAGMAS.forEach { execute(null, it, 0) }
}

/**
 * The bundled SQLite must be at least 3.24 or the entire merge model — every `ON CONFLICT … DO
 * UPDATE` — fails at runtime. Verified once at open.
 */
private val MIN_SQLITE = Triple(3, 24, 0)

fun SqlDriver.verifySqliteVersion(): String {
    val version = executeQuery(
        identifier = null,
        sql = "SELECT sqlite_version()",
        mapper = { cursor -> app.cash.sqldelight.db.QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
        parameters = 0,
    ).value ?: error("SQLite did not report a version")

    val parts = version.split('.').mapNotNull { it.toIntOrNull() }
    val major = parts.getOrElse(0) { 0 }
    val minor = parts.getOrElse(1) { 0 }
    val ok = major > MIN_SQLITE.first || (major == MIN_SQLITE.first && minor >= MIN_SQLITE.second)
    check(ok) {
        "SQLite $version is below the required 3.24 — UPSERT (ON CONFLICT … DO UPDATE) is unavailable, " +
            "which every merge path in this app depends on. Bundle SQLite instead of using the OEM library."
    }
    return version
}

/**
 * Does the SQLite this driver opened carry FTS5?
 *
 * [verifySqliteVersion] `check()`s because the OEM system library it defends against genuinely
 * varies from device to device. FTS5 does not: it is a compile-time option of
 * `com.osmerion.sqlite.android:sqlite-android:0.4.0`, baked into the `.so` bundled in the APK,
 * and therefore identical on every device that runs a given build. A permanent runtime
 * `check()` would be a crash path guarding a constant. So this returns a Boolean and the debug
 * build logs it once; nothing branches on it.
 */
fun SqlDriver.verifyFts5(): Boolean = runCatching {
    execute(null, "CREATE VIRTUAL TABLE IF NOT EXISTS temp.skein_fts5_probe USING fts5(probe)", 0)
    execute(null, "DROP TABLE temp.skein_fts5_probe", 0)
    true
}.getOrDefault(false)

fun SqlDriver.fts5CompileOption(): String = runCatching {
    executeQuery(
        identifier = null,
        sql = "SELECT count(*) FROM pragma_compile_options WHERE compile_options = 'ENABLE_FTS5'",
        mapper = { cursor ->
            app.cash.sqldelight.db.QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null)
        },
        parameters = 0,
    ).value.toString()
}.getOrElse { "unavailable(${it.message?.lineSequence()?.firstOrNull()?.take(MAX_REASON_CHARS)})" }

private const val MAX_REASON_CHARS = 120
