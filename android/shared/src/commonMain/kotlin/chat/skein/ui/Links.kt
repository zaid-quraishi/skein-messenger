package chat.skein.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Email
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import chat.skein.format.Markdown
import chat.skein.resources.Res
import chat.skein.resources.cd_link_action
import chat.skein.resources.copied
import chat.skein.resources.email_copy
import chat.skein.resources.email_send
import chat.skein.resources.link_copy
import chat.skein.resources.link_open
import chat.skein.resources.phone_call
import chat.skein.resources.phone_copy
import org.jetbrains.compose.resources.stringResource

/**
 * The screen's one-line notices: "Copied" and its kin, posted to the screen's one
 * `SnackbarHost`. A no-op where a surface draws none.
 */
internal val LocalNotice = staticCompositionLocalOf<(String) -> Unit> { {} }

internal object SelectTextTags {
    const val SHEET = "selectTextSheet"
}

/** The annotation a link's span carries its target under. */
internal const val LINK_TAG = "link"

/**
 * A message body as drawn in a bubble: [styledBody] with its links in the side's link colour
 * and underlined. Where it has links, the text owns its own taps: a tap on a link opens it
 * through [LocalUriHandler] (`https:`, `mailto:`, `tel:`), a long-press on one offers
 * [LinkSheet], and a long-press anywhere else is the bubble's own [longPress]. A body without
 * links draws as plain text and leaves every gesture to the bubble, double tap included.
 *
 * Links are string annotations and not `LinkAnnotation`s on purpose: a `LinkAnnotation` is a
 * clickable node that consumes the pointer, which would take the long-press from the bubble
 * and open a link in selection mode.
 */
@Composable
internal fun BodyText(body: String, mine: Boolean, longPress: (() -> Unit)?, onTextLayout: (TextLayoutResult) -> Unit = {}) {
    val colors = LocalBubbleColors.current
    val monoGround = LocalContentColor.current.copy(alpha = MONO_GROUND_ALPHA)
    val linkColour = if (mine) colors.linkOnMine else colors.linkOnTheirs
    // Once per body, not per composition: the link pass scans the whole text.
    val text = remember(body, monoGround, linkColour) { styledBody(body, monoGround, link = linkColour) }
    val links = remember(text) { text.getStringAnnotations(LINK_TAG, 0, text.length) }
    if (links.isEmpty()) {
        Text(text, onTextLayout = onTextLayout)
        return
    }
    val uri = LocalUriHandler.current
    val select by rememberUpdatedState(longPress)
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var sheetFor by remember { mutableStateOf<String?>(null) }
    fun linkAt(position: Offset): String? {
        val at = layout?.getOffsetForPosition(position) ?: return null
        return text.getStringAnnotations(LINK_TAG, at, at).firstOrNull()?.item
    }
    Text(
        text,
        modifier = Modifier.pointerInput(text) {
            detectTapGestures(
                onTap = { position -> linkAt(position)?.let { runCatching { uri.openUri(it) } } },
                onLongPress = { position ->
                    val link = linkAt(position)
                    if (link != null) sheetFor = link else select?.invoke()
                },
            )
        },
        onTextLayout = {
            layout = it
            onTextLayout(it)
        },
    )
    sheetFor?.let { LinkSheet(it) { sheetFor = null } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkSheet(target: String, onDismiss: () -> Unit) {
    val uri = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    val notice = LocalNotice.current
    val copied = stringResource(Res.string.copied)
    val shown = linkDisplay(target, withScheme = true)
    val (open, copy, icon) = when {
        target.startsWith(MAILTO) -> Triple(Res.string.email_send, Res.string.email_copy, Icons.Filled.Email)
        target.startsWith(TEL) -> Triple(Res.string.phone_call, Res.string.phone_copy, Icons.Filled.Call)
        else -> Triple(Res.string.link_open, Res.string.link_copy, Icons.AutoMirrored.Filled.OpenInNew)
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
            Text(
                shown,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
            ListItem(
                headlineContent = { Text(stringResource(open)) },
                leadingContent = { Icon(icon, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable {
                    runCatching { uri.openUri(target) }
                    onDismiss()
                },
            )
            ListItem(
                headlineContent = { Text(stringResource(copy)) },
                leadingContent = { Icon(Icons.Filled.ContentCopy, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable {
                    clipboard.setText(AnnotatedString(shown))
                    notice(copied)
                    onDismiss()
                },
            )
        }
    }
}

/**
 * The bubble's link actions for TalkBack: links are not nodes of their own, so each is an
 * action on the bubble, "Open link: en.wikipedia.org/…".
 */
@Composable
internal fun linkActions(body: String?): List<Pair<String, String>> {
    if (body.isNullOrEmpty()) return emptyList()
    val runs = remember(body) { linkRuns(Markdown.plain(body)) }
    return runs.map { stringResource(Res.string.cd_link_action, linkDisplay(it.target, withScheme = false)) to it.target }
}

/**
 * A link as a person reads it: no `mailto:` or `tel:`, and no `https://` unless [withScheme].
 */
internal fun linkDisplay(target: String, withScheme: Boolean): String = when {
    target.startsWith(MAILTO) -> target.removePrefix(MAILTO)
    target.startsWith(TEL) -> target.removePrefix(TEL)
    withScheme -> target
    else -> target.substringAfter("://")
}

/**
 * "Select text": the body in a sheet, inside a [SelectionContainer], so the platform's own
 * handles, Copy and Share work on any part of it. Copy in the bar takes the whole message;
 * this is for the part.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelectTextSheet(body: String, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag(SelectTextTags.SHEET)) {
        SelectionContainer {
            Text(
                styledBody(body, LocalContentColor.current.copy(alpha = MONO_GROUND_ALPHA)),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            )
        }
    }
}

private const val MAILTO = "mailto:"
private const val TEL = "tel:"
