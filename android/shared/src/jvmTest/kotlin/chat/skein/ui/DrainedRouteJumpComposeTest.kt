package chat.skein.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class DrainedRouteJumpComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun ComposeUiTest.drainedJump(deliveredDelayMs: Long) {
        val c = runBlocking { harness.container((1..HELD).map { wire(it) }) }
        val release = CompletableDeferred<Unit>()
        (c.platform as TestPlatform).handler = { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/sync") -> {
                    release.await()
                    respond(DRAIN, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                }

                path.endsWith("/delivered") -> {
                    delay(deliveredDelayMs)
                    respondError(HttpStatusCode.ServiceUnavailable)
                }

                else -> respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID, jumpToServerId = "srv-$TARGET", markerSource = { null }))
        setContent { harness.Screen(vm) }
        waitUntil("the held newest shows", 10_000) { shown("line $HELD") }

        release.complete(Unit)
        waitUntil("the drain resolves the target", 10_000) { vm.jumpSeq.value == TARGET }
        waitUntil("line $TARGET shows", 6_000) { shown("line $TARGET") }
    }

    @Test
    fun `a search hit the device lacks is on screen once the drain brings it`() = runComposeUiTest {
        drainedJump(deliveredDelayMs = 0)
    }

    @Test
    fun `it lands though the newest page arrives before the window moves`() = runComposeUiTest {
        drainedJump(deliveredDelayMs = 300)
    }

    /** Whether the bubble reading [text] is on screen: composed, and inside the window. */
    private fun ComposeUiTest.shown(text: String): Boolean {
        val root = onRoot().fetchSemanticsNode().boundsInRoot
        return onAllNodes(hasText(text) and hasTestTag(BubbleTags.BUBBLE)).fetchSemanticsNodes().any { node ->
            val bounds: Rect = node.boundsInRoot
            bounds.height > 0f && bounds.bottom > root.top && bounds.top < root.bottom
        }
    }

    private companion object {
        const val HELD = 100L
        const val TARGET = 200L
        const val NEWEST = 300L

        /** Sync's answer: the rows the device lacks, continuing its run. */
        val DRAIN: String = run {
            val messages = ((HELD + 1)..NEWEST).joinToString(",") { seq ->
                """{"id":"srv-$seq","sender_id":"peer","seq":$seq,"rev":$seq,"type":"text","body":"line $seq","created_at":"2026-09-23T11:00:00.000Z"}"""
            }
            """{"v":1,"t":"sync.request","d":{"server_time":"2026-09-23T12:00:00Z","batches":[""" +
                """{"cid":"$HARNESS_CID","messages":[$messages],"last_rev":$NEWEST,"last_seq":$NEWEST,"has_more":false}]}}"""
        }
    }
}
