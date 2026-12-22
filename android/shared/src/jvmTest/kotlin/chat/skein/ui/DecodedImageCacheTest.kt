package chat.skein.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DecodedImageCacheTest {

    private val log = mutableListOf<Pair<String, Int>>()
    private val decode: suspend (String, Int) -> ImageBitmap? = { path, edge ->
        synchronized(log) { log += path to edge }
        ImageBitmap(edge, edge)
    }

    @Test
    fun `the parent's bubble decodes at its own size after the quote decoded it small`() = runComposeUiTest {
        val path = "/cache/media/${UUID.randomUUID()}"
        var quote by mutableStateOf(true)
        var bubble: ImageBitmap? = null
        setContent {
            if (quote) rememberDecodedImage(path, QUOTE_EDGE, decode) else bubble = rememberDecodedImage(path, BUBBLE_EDGE, decode)
        }
        waitUntil("the quote decoded", 5_000) { synchronized(log) { log.isNotEmpty() } }
        quote = false
        waitUntil("the bubble has its picture", 5_000) { bubble != null }

        assertTrue((path to BUBBLE_EDGE) in synchronized(log) { log.toList() }, "the bubble asked for its own size: $log")
        assertEquals(BUBBLE_EDGE, bubble?.width, "and paints it")
    }

    @Test
    fun `one call site asked for a larger size decodes again`() = runComposeUiTest {
        val path = "/cache/media/${UUID.randomUUID()}"
        var edge by mutableStateOf(QUOTE_EDGE)
        var got: ImageBitmap? = null
        setContent { got = rememberDecodedImage(path, edge, decode) }
        waitUntil("the small one", 5_000) { got?.width == QUOTE_EDGE }
        edge = BUBBLE_EDGE
        waitUntil("the large one", 5_000) { got?.width == BUBBLE_EDGE }
    }

    private companion object {
        const val QUOTE_EDGE = 160
        const val BUBBLE_EDGE = 512
    }
}
