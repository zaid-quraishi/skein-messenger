package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.UpdateState
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UpdatePromptViewModelTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private var latest = 12

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun signedIn(): AppContainer {
        val platform = TestPlatform(appBuild = 11)
        platform.handler = {
            respond(
                """{"protocol_version":1,"update":{"android":{"latest_build":$latest,"download_url":"https://x/skein.apk"}}}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        return AppContainer(platform).also {
            booted += it
            it.session.save(token = "t", userId = "me", deviceId = "d1")
            it.refreshUpdateState()
        }
    }

    private suspend fun ChatListViewModel.awaitPrompt(predicate: (UpdateState.Available?) -> Boolean): UpdateState.Available? =
        withContext(Dispatchers.Default) {
            val collector = launch { updatePrompt.collect { } }
            try {
                withTimeout(5_000) {
                    while (!predicate(updatePrompt.value)) delay(5)
                    // Settle: a prompt that would wrongly appear late gets the chance to.
                    delay(200)
                    updatePrompt.value
                }
            } finally {
                collector.cancel()
            }
        }

    @Test
    fun `offered once, recorded by Not now, and offered again for a higher build`() = runTest {
        val c = signedIn()
        val first = screens.open(ChatListViewModel(c))
        val offer = first.awaitPrompt { it != null }
        assertEquals(UpdateState.Available("https://x/skein.apk", latestBuild = 12), offer)

        first.updatePromptAnswered(offer!!, update = false)
        assertNull(first.awaitPrompt { it == null }, "gone once answered")

        // A relaunch: a new view model reads the stored build and offers nothing for it.
        val relaunched = screens.open(ChatListViewModel(c))
        withContext(Dispatchers.Default) { delay(300) }
        assertNull(relaunched.awaitPrompt { true }, "Not now holds across a relaunch")

        latest = 13
        c.refreshUpdateState()
        assertEquals(13L, relaunched.awaitPrompt { it != null }?.latestBuild, "a higher build is offered again")
    }
}
