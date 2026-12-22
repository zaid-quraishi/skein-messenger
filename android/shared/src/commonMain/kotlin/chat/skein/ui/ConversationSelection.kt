package chat.skein.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Comment
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import chat.skein.resources.Res
import chat.skein.resources.action_copy
import chat.skein.resources.action_edit
import chat.skein.resources.action_forward
import chat.skein.resources.action_pin
import chat.skein.resources.action_reply
import chat.skein.resources.action_reply_in_thread
import chat.skein.resources.action_report_message
import chat.skein.resources.action_select_text
import chat.skein.resources.action_star
import chat.skein.resources.action_view_thread
import chat.skein.resources.action_view_thread_at_least
import chat.skein.resources.copied
import chat.skein.resources.delete
import chat.skein.resources.message_info
import chat.skein.resources.poll_close_action
import chat.skein.resources.quote_you
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The conversation's contextual bar: [selectionActions] drawn as the [SelectionBar]'s icons
 * and overflow, each wired to the ViewModel. Every action ends selection mode; Delete asks
 * first. [extraActions] join the overflow.
 */
@Composable
internal fun ConversationSelectionBar(
    vm: ConversationViewModel,
    state: ConversationUi,
    chosen: Set<String>,
    canPin: Boolean,
    copy: (List<Bubble>) -> Unit,
    onOpenThread: (String) -> Unit,
    extraActions: List<BarAction> = emptyList(),
) {
    val pinnedIds by vm.pinnedIds.collectAsState()
    val mayReply by vm.mayReply.collectAsState()
    val selected = state.bubbles.filter { it.localId in chosen }
    val offer = selectionActions(selected, state.isGroup, canPin, pinnedIds, state.partiallySynced, canReply = mayReply)
    var confirmDelete by remember { mutableStateOf(false) }
    val one = selected.singleOrNull()
    val done = { action: () -> Unit ->
        {
            action()
            vm.clearSelection()
        }
    }
    val bar = buildList {
        if (offer.reply && one != null) {
            add(BarAction(Icons.AutoMirrored.Filled.Reply, stringResource(Res.string.action_reply), done { vm.replyTo(one) }))
        }
        offer.star?.let { label ->
            val starring = label == Res.string.action_star
            val icon = if (starring) Icons.Filled.Star else Icons.Filled.StarBorder
            add(BarAction(icon, stringResource(label), done { selected.forEach { vm.star(it.localId, starring) } }))
        }
        if (offer.copy) add(BarAction(Icons.Filled.ContentCopy, stringResource(Res.string.action_copy), done { copy(selected) }))
        if (offer.forward) {
            add(
                BarAction(
                    Icons.AutoMirrored.Filled.Forward,
                    stringResource(Res.string.action_forward),
                    done {
                        vm.beginForward(selected.sortedBy { it.seq }.map { it.localId })
                    },
                ),
            )
        }
        if (offer.delete) add(BarAction(Icons.Filled.Delete, stringResource(Res.string.delete), { confirmDelete = true }))
    }
    val overflow = one?.let { threadActions(it, offer, onOpenThread, done) + overflowActions(vm, it, offer, done) }.orEmpty() + extraActions
    SelectionBar(selected.size, vm::clearSelection, bar, overflow)
    if (confirmDelete) {
        DeleteConfirmDialog(
            count = selected.size,
            unsent = false,
            onConfirm = {
                confirmDelete = false
                selected.forEach { vm.deleteMessage(it.localId) }
                vm.clearSelection()
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

/**
 * The thread's two entries: Reply in thread, and View thread (N) when it has replies. Both
 * open the thread.
 */
@Composable
private fun threadActions(one: Bubble, offer: SelectionActions, open: (String) -> Unit, done: (() -> Unit) -> () -> Unit): List<BarAction> =
    buildList {
        offer.viewThread?.let { count ->
            val n = count.replies.toInt()
            val label = if (count.atLeast) {
                pluralStringResource(Res.plurals.action_view_thread_at_least, n, n)
            } else {
                pluralStringResource(Res.plurals.action_view_thread, n, n)
            }
            add(BarAction(Icons.Filled.Forum, label, done { open(one.localId) }))
        }
        if (offer.replyInThread) {
            add(BarAction(Icons.AutoMirrored.Filled.Comment, stringResource(Res.string.action_reply_in_thread), done { open(one.localId) }))
        }
    }

/** The overflow for one selected message: Info, Edit, Pin, Close poll and Report. */
@Composable
private fun overflowActions(
    vm: ConversationViewModel,
    one: Bubble,
    offer: SelectionActions,
    done: (() -> Unit) -> () -> Unit,
): List<BarAction> = buildList {
    val id = one.serverId
    if (offer.info && id != null) add(BarAction(Icons.Filled.Info, stringResource(Res.string.message_info), done { vm.openInfo(id) }))
    if (offer.edit) add(BarAction(Icons.Filled.Edit, stringResource(Res.string.action_edit), done { vm.beginEdit(one) }))
    val body = one.body
    if (offer.selectText && body != null) {
        add(BarAction(Icons.Filled.SelectAll, stringResource(Res.string.action_select_text), done { vm.openSelectText(body) }))
    }
    offer.pin?.let { label ->
        val pinning = label == Res.string.action_pin
        add(BarAction(Icons.Filled.PushPin, stringResource(label), done { vm.pin(one.localId, pinning) }))
    }
    if (offer.closePoll) {
        add(
            BarAction(
                Icons.Filled.Lock,
                stringResource(Res.string.poll_close_action),
                done {
                    vm.closePoll(one.localId)
                },
            ),
        )
    }
    val author = one.senderId
    if (offer.report && author != null) {
        add(
            BarAction(
                Icons.Filled.Flag,
                stringResource(Res.string.action_report_message),
                done {
                    vm.openReport(ReportTarget(userId = author, name = one.senderName ?: one.authorName ?: author, messageId = id))
                },
            ),
        )
    }
}

/**
 * Copy, as the bar does it on every screen: one message's text, or several as transcript lines
 * ([copiedText]), on the clipboard, then "Copied" on the screen's snackbar. Remembered by the
 * SCREEN, whose scope outlives the bar that calls it.
 */
@Composable
internal fun rememberCopy(notice: (String) -> Unit): (List<Bubble>) -> Unit {
    val clipboard = LocalClipboardManager.current
    val you = stringResource(Res.string.quote_you)
    val copied = stringResource(Res.string.copied)
    return { selected ->
        clipboard.setText(AnnotatedString(copiedText(selected, you, TimeZone.currentSystemDefault())))
        notice(copied)
    }
}

/**
 * A screen's one-line notices: each posted to its [snackbar] in the screen's own scope, so it
 * outlives whatever posted it (the selection bar, a link sheet). Screens provide it as
 * [LocalNotice] too. A new notice replaces the one showing, as the chat list's archive
 * snackbar does, rather than waiting four seconds behind it.
 */
@Composable
internal fun rememberNotice(snackbar: SnackbarHostState): (String) -> Unit {
    val scope = rememberCoroutineScope()
    return remember(snackbar, scope) {
        { message ->
            scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(message)
            }
        }
    }
}
