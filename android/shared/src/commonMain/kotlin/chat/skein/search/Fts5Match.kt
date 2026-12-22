package chat.skein.search

/**
 * Renders [SearchQuery.terms] into the string `Search.sq`'s `message_fts MATCH :match` takes.
 * The only producer of FTS5 match text in this codebase — nothing else may concatenate into
 * that parameter.
 */
fun List<String>.toFts5Match(): String = joinToString(" AND ") { "\"" + it.replace("\"", "\"\"") + "\"*" }
