package chat.skein.export

import chat.skein.ClientLog
import chat.skein.data.MediaPaths
import chat.skein.data.TransactionRunner
import chat.skein.db.SkeinDb
import chat.skein.platform.ArchiveEntry
import chat.skein.platform.Clock
import chat.skein.platform.MediaPlatform
import io.ktor.utils.io.writeStringUtf8
import io.ktor.utils.io.writer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone

/** Where an export ended up and what it is, for the share sheet that receives it. */
data class ExportedFile(val path: String, val mime: String)

/** One conversation, off the device, as a file the user controls. */
class ChatExporter(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val media: MediaPlatform,
    private val clock: Clock,
) {

    /**
     * Exports [cid] and returns the finished file, or null if it could not be written.
     *
     * Cancellable, and cancelling leaves nothing behind.
     */
    suspend fun export(
        cid: String,
        title: String?,
        includeMedia: Boolean,
        zone: TimeZone = TimeZone.currentSystemDefault(),
    ): ExportedFile? {
        val now = clock.nowMillis()
        val directory = MediaPaths.exports(media)
        media.list(directory).forEach { media.delete(it) }

        val stem = "$directory/${exportFileName(title, now, zone)}"
        val transcriptPath = "$stem.txt"
        val archivePath = "$stem.zip"
        try {
            val entries = writeTranscript(transcriptPath, cid, title, now, includeMedia, zone)
            if (!includeMedia) return ExportedFile(transcriptPath, TEXT_MIME)

            // The transcript rides inside the archive under its own name, so an extracted
            // folder holds the conversation and its files together rather than a bare
            // directory of numbered attachments.
            val transcriptEntry = ArchiveEntry(transcriptPath.substringAfterLast('/'), transcriptPath)
            // A refused archive takes the same exit as a thrown one, deliberately: "an export
            // that fails part-way MUST leave no partial file presented as a complete one" does
            // not distinguish a throw from a false, and a loose transcript left beside a
            // missing zip is exactly the partial the rule is about.
            if (!media.archive(archivePath, listOf(transcriptEntry) + entries)) return discard(transcriptPath, archivePath)
            // The loose transcript has served its purpose; leaving it beside the archive would
            // hand the share sheet two files where the user asked for one.
            media.delete(transcriptPath)
            return ExportedFile(archivePath, ARCHIVE_MIME)
        } catch (cancelled: CancellationException) {
            // Two catches rather than one plus an `is` check: they differ in what they return,
            // and a cancellation must reach the caller's scope intact rather than becoming a
            // null that reads as "the export failed".
            discard(transcriptPath, archivePath)
            throw cancelled
        } catch (failed: Throwable) {
            ClientLog.sink("SkeinExport", "export failed: ${failed::class.simpleName}: ${failed.message}")
            return discard(transcriptPath, archivePath)
        }
    }

    /**
     * Removes whatever an unfinished export left and answers null.
     *
     * [NonCancellable] because this runs *because* the job was cancelled: without it the two
     * deletes would themselves be cancelled and the partial file would survive, which is the
     * one outcome this method exists to prevent.
     */
    private suspend fun discard(vararg paths: String): ExportedFile? {
        withContext(NonCancellable) { paths.forEach { media.delete(it) } }
        return null
    }

    /**
     * Streams the whole transcript into [path] and returns the media that went with it.
     *
     * The producer runs inside [writer], whose channel [MediaPlatform.sink] drains — so the
     * two halves run concurrently and the enclosing `coroutineScope` joins both, which is also
     * what makes a failure on either side propagate to [export]'s cleanup rather than
     * dangling.
     */
    private suspend fun writeTranscript(
        path: String,
        cid: String,
        title: String?,
        exportedAt: Long,
        includeMedia: Boolean,
        zone: TimeZone,
    ): List<ArchiveEntry> {
        // The tombstone wins over the stored (now nulled) name here too: an exported transcript
        // is read outside this application, and a blank sender line would be worse in a file a
        // person keeps than it is on a screen the next delta can still correct.
        // `chat.skein.ui.DELETED_ACCOUNT` rather than a copy, for this file's own rule beside
        // `SOMEONE` — one English word written once.
        val names = write.write { db.userQueries.profiles().executeAsList() }
            .associate { it.id to if (it.deleted == 1L) chat.skein.ui.DELETED_ACCOUNT else it.display_name }
        val range = write.write { db.messageQueries.exportRange(cid).executeAsOne() }
        val entries = mutableListOf<ArchiveEntry>()

        coroutineScope {
            val transcript = writer {
                channel.writeStringUtf8(exportHeader(title, exportedAt, range.held, range.first_at, range.last_at, zone))
                // The keyset seed: no real row can equal it, since `local_created_at` is NOT
                // NULL and the order expression COALESCEs a NULL `seq` to Long.MAX_VALUE.
                var afterOrder = Long.MIN_VALUE
                var afterCreated = Long.MIN_VALUE
                var index = 0
                while (true) {
                    val page = write.write { db.messageQueries.exportPage(cid, afterOrder, afterCreated, PAGE).executeAsList() }
                    if (page.isEmpty()) break
                    val text = StringBuilder()
                    page.forEach { row ->
                        val entry = if (includeMedia && row.holdsMedia() && media.size(row.att_local_path.orEmpty()) > 0) {
                            archiveEntryName(++index, row.att_filename, row.att_mime.orEmpty(), row.att_kind).also {
                                entries += ArchiveEntry(it, row.att_local_path.orEmpty())
                            }
                        } else {
                            null
                        }
                        text.append(exportLine(row, names::get, entry, zone)).append('\n')
                    }
                    channel.writeStringUtf8(text.toString())
                    val last = page.last()
                    afterOrder = last.seq ?: Long.MAX_VALUE
                    afterCreated = last.local_created_at
                }
            }.channel
            media.sink(path, transcript)
        }
        return entries
    }

    private companion object {
        /**
         * One page of rows in flight at a time. Large enough that a long conversation is not a
         * thousand round trips to SQLite, small enough that a page is a few hundred kilobytes.
         */
        const val PAGE = 200L
        const val TEXT_MIME = "text/plain"
        const val ARCHIVE_MIME = "application/zip"
    }
}
