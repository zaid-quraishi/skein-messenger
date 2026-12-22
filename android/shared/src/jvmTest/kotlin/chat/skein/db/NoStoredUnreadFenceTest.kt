package chat.skein.db

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NoStoredUnreadFenceTest {

    @Test
    fun `no statement but the CREATE TABLE names unread_count`() {
        val offenders = sqFiles().flatMap { file -> statementsNaming(file.readText()).map { "${file.name}: $it" } }
        assertEquals(emptyList(), offenders, "the retired column is read or written again")
    }

    @Test
    fun `no Kotlin source reads unread_count as a property`() {
        val offenders = kotlinFiles().filter { READ.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(emptyList(), offenders, "a Kotlin read of the retired column")
    }

    @Test
    fun `the fence itself can fail`() {
        val old = """
            -- a comment that names unread_count is not a statement
            CREATE TABLE conversation (id TEXT NOT NULL PRIMARY KEY, unread_count INTEGER NOT NULL DEFAULT 0);
            badge:
            SELECT COALESCE(SUM(c.unread_count), 0) AS badge FROM conversation c;
        """.trimIndent()
        val found = statementsNaming(old)
        assertEquals(1, found.size, "the old badge statement is caught: $found")
        assertTrue(found.single().contains("badge"))
        assertTrue(READ.containsMatchIn("val n = row.unread_count"))
    }

    private fun statementsNaming(sq: String): List<String> = sq.lines()
        .joinToString("\n") { it.substringBefore("--") }
        .split(";")
        .map { it.trim() }
        .filter { COLUMN.containsMatchIn(it) && !it.startsWith("CREATE TABLE conversation") }
        .map { it.lines().first() }

    private fun root(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(6) {
            val here = dir ?: return@repeat
            if (File(here, "androidApp").isDirectory && File(here, "shared").isDirectory) return here
            dir = here.parentFile
        }
        error("could not find the android/ root from ${System.getProperty("user.dir")}")
    }

    private fun sqFiles(): List<File> =
        File(root(), "shared/src/commonMain/sqldelight").walkTopDown().filter { it.isFile && it.extension == "sq" }.toList()
            .also { assertTrue(it.size > 10, "found the .sq files: ${it.size}") }

    private fun kotlinFiles(): List<File> = listOf("shared/src/commonMain", "androidApp/src/main")
        .flatMap { File(root(), it).walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        .also { assertTrue(it.size > 50, "found the Kotlin sources: ${it.size}") }

    private companion object {
        val COLUMN = Regex("""\bunread_count\b""")
        val READ = Regex("""\.unread_count\b""")
    }
}
