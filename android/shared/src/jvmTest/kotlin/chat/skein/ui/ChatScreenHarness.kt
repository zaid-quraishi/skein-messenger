package chat.skein.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.backhandler.LocalCompatNavigationEventDispatcherOwner
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventInput
import chat.skein.AppContainer
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode

/**
 * A real `ConversationScreen` over a seeded store, with the platform's side effects recorded
 * instead of performed: haptics, the clipboard, links, and the system Back gesture (the same
 * `NavigationEventDispatcher` a real `BackHandler` registers on, as `AuthBackHandlerTest`
 * drives).
 */
internal class ChatScreenHarness {
    val booted = mutableListOf<AppContainer>()
    val haptics = HapticSpy()
    val clipboard = FakeClipboard()
    val uris = FakeUris()
    val keyboard = KeyboardSpy()
    val back = BackInput()
    private val dispatcher = NavigationEventDispatcher().also { it.addInput(back) }
    private val owner = object : NavigationEventDispatcherOwner {
        override val navigationEventDispatcher: NavigationEventDispatcher = dispatcher
    }

    suspend fun container(messages: List<WireMessage>, onRequest: suspend () -> Unit = {}): AppContainer {
        val platform = TestPlatform()
        platform.handler = {
            onRequest()
            respondError(HttpStatusCode.ServiceUnavailable)
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = HARNESS_ME, deviceId = "d1")
        c.messages.applyServerMessages(HARNESS_CID, messages)
        return c
    }

    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    @Composable
    fun Screen(
        vm: ConversationViewModel,
        onBack: () -> Unit = {},
        onViewImage: (String) -> Unit = {},
        onOpenThread: (String) -> Unit = {},
        rtl: Boolean = false,
    ) {
        Frame(onBack, rtl) { ConversationScreen(vm = vm, onBack = onBack, onViewImage = onViewImage, onOpenThread = onOpenThread) }
    }

    /**
     * Any screen inside the recorded platform, with the NavHost's own Back ([onBack]) below
     * it.
     */
    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    @Composable
    fun Frame(onBack: () -> Unit = {}, rtl: Boolean = false, content: @Composable () -> Unit) {
        val base = LocalViewConfiguration.current
        val density = LocalDensity.current
        val phone = remember(base, density) {
            object : ViewConfiguration by base {
                override val touchSlop: Float = with(density) { 8.dp.toPx() }
            }
        }
        CompositionLocalProvider(
            LocalViewConfiguration provides phone,
            LocalCompatNavigationEventDispatcherOwner provides owner,
            LocalHapticFeedback provides haptics,
            LocalClipboardManager provides clipboard,
            LocalUriHandler provides uris,
            LocalSoftwareKeyboardController provides keyboard,
            LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            // The NavHost's own Back, below everything the screen registers: it leaves the
            // screen.
            BackHandler { onBack() }
            Themed { content() }
        }
    }

    class BackInput : NavigationEventInput() {
        fun pressBack() = dispatchOnBackCompleted()
    }

    class HapticSpy : HapticFeedback {
        val events = mutableListOf<HapticFeedbackType>()

        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            events += hapticFeedbackType
        }
    }

    class FakeClipboard : ClipboardManager {
        var copied: AnnotatedString? = null

        override fun getText(): AnnotatedString? = copied

        override fun setText(annotatedString: AnnotatedString) {
            copied = annotatedString
        }
    }

    class KeyboardSpy : SoftwareKeyboardController {
        var shows = 0
        var hides = 0

        override fun show() {
            shows++
        }

        override fun hide() {
            hides++
        }
    }

    class FakeUris : UriHandler {
        val opened = mutableListOf<String>()

        override fun openUri(uri: String) {
            opened += uri
        }
    }
}

/** The bubble whose own text is [text], and not a quote of it elsewhere. */
internal fun SemanticsNodeInteractionsProvider.bubbleWith(text: String) = onNode(hasText(text) and hasTestTag(BubbleTags.BUBBLE))

/** Waits for the selection bar to show [count]. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.awaitSelected(count: Int) = waitUntil("the bar shows $count", 5_000) {
    onAllNodes(hasTestTag(SelectionTags.COUNT), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .singleOrNull()
        ?.config
        ?.getOrNull(SemanticsProperties.Text)
        ?.joinToString("") == "$count"
}

internal const val HARNESS_CID = "c1"
internal const val HARNESS_ME = "me"

/** A seeded message from [sender] (default the peer) at [seq]. */
internal fun wire(
    seq: Long,
    body: String? = "line $seq",
    sender: String? = "peer",
    parent: String? = null,
    type: String = "text",
    attachment: chat.skein.net.WireAttachment? = null,
    poll: chat.skein.net.WirePoll? = null,
    createdAt: String = "2026-09-23T10:%02d:00.000Z".format(seq.toInt() % 60),
    reactions: List<chat.skein.net.WireReaction>? = null,
) = WireMessage(
    id = "srv-$seq",
    clientId = if (sender == HARNESS_ME) "mine-$seq" else null,
    senderId = sender,
    parentMessageId = parent,
    seq = seq,
    rev = seq,
    type = type,
    body = body,
    createdAt = createdAt,
    attachment = attachment,
    poll = poll,
    reactions = reactions,
)
