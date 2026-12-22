package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.skein.call.CallController
import chat.skein.call.CallState
import chat.skein.call.RelayPolicy
import chat.skein.resources.Res
import chat.skein.resources.call_answer
import chat.skein.resources.call_camera_off
import chat.skein.resources.call_camera_on
import chat.skein.resources.call_cd_voice_call
import chat.skein.resources.call_connecting
import chat.skein.resources.call_decline
import chat.skein.resources.call_ended_busy
import chat.skein.resources.call_ended_cancelled
import chat.skein.resources.call_ended_completed
import chat.skein.resources.call_ended_declined
import chat.skein.resources.call_ended_failed
import chat.skein.resources.call_ended_missed
import chat.skein.resources.call_ended_relay_unavailable
import chat.skein.resources.call_flip_camera
import chat.skein.resources.call_hang_up
import chat.skein.resources.call_incoming_title
import chat.skein.resources.call_incoming_video_title
import chat.skein.resources.call_mute
import chat.skein.resources.call_outgoing
import chat.skein.resources.call_speaker
import chat.skein.resources.call_unmute
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

@Composable
fun CallOverlay(controller: CallController, video: chat.skein.call.CallVideoUi = chat.skein.call.NoCallVideoUi) {
    val state by controller.state.collectAsState()

    when (val call = state) {
        is CallState.Idle -> Unit

        is CallState.Ended -> {
            // A terminal reason is worth two seconds of the user's eyes, then the surface
            // returns itself to idle — no Dismiss chore on a phone screen. The relay refusal
            // gets five: every other reason is a label of one or two words, that one is a
            // sentence, and two seconds dismisses it before it has been read.
            LaunchedEffect(call.callId, call.reason) {
                delay(if (call.reason == RelayPolicy.UNAVAILABLE_REASON) 5_000 else 2_000)
                controller.acknowledgeEnded()
            }
            CallScaffold {
                Text(endedLabel(call.reason), style = MaterialTheme.typography.titleLarge)
            }
        }

        is CallState.IncomingRinging -> CallScaffold {
            PeerBadge(call.callerName)
            Text(
                stringResource(if (call.video) Res.string.call_incoming_video_title else Res.string.call_incoming_title),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(40.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Button(
                    onClick = { controller.answer() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary),
                ) { Text(stringResource(Res.string.call_answer)) }
                Button(
                    onClick = { controller.decline() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                ) { Text(stringResource(Res.string.call_decline)) }
            }
        }

        is CallState.OutgoingRinging -> {
            if (call.video) {
                VideoScaffold(video, showRemote = false) {
                    Text(call.peerName, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        stringResource(Res.string.call_outgoing),
                        color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.8f),
                    )
                    Spacer(Modifier.height(24.dp))
                    VideoHangUp(controller)
                }
            } else {
                CallScaffold {
                    PeerBadge(call.peerName)
                    Text(stringResource(Res.string.call_outgoing), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(40.dp))
                    HangUp(controller)
                }
            }
        }

        is CallState.Active -> {
            var muted by remember { mutableStateOf(false) }
            var speaker by remember { mutableStateOf(call.video) }
            if (call.video) {
                VideoScaffold(video, showRemote = true) {
                    Text(call.peerName, style = MaterialTheme.typography.titleMedium)
                    Elapsed(
                        call.startedAtMillis,
                        color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.8f),
                    )
                    Spacer(Modifier.height(12.dp))
                    val cameraOn by video.hasLocalVideo.collectAsState()
                    // Icon controls, not text pills: five text buttons overflow a 1080px row,
                    // and any fixed text color loses to some camera frame. White glyphs on a
                    // translucent scrim read over every scene.
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        VideoControl(
                            if (muted) Icons.Filled.MicOff else Icons.Filled.Mic,
                            stringResource(if (muted) Res.string.call_unmute else Res.string.call_mute),
                        ) {
                            muted = !muted
                            controller.setMuted(muted)
                        }
                        VideoControl(
                            if (cameraOn) Icons.Filled.Videocam else Icons.Filled.VideocamOff,
                            stringResource(if (cameraOn) Res.string.call_camera_off else Res.string.call_camera_on),
                        ) { controller.setCameraEnabled(!cameraOn) }
                        VideoControl(
                            Icons.Filled.Cameraswitch,
                            stringResource(Res.string.call_flip_camera),
                        ) { controller.switchCamera() }
                        VideoControl(
                            if (speaker) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                            stringResource(Res.string.call_speaker),
                        ) {
                            speaker = !speaker
                            controller.setSpeaker(speaker)
                        }
                        VideoHangUp(controller)
                    }
                }
            } else {
                CallScaffold {
                    PeerBadge(call.peerName)
                    Elapsed(call.startedAtMillis)
                    Spacer(Modifier.height(40.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        OutlinedButton(onClick = {
                            muted = !muted
                            controller.setMuted(muted)
                        }) { Text(stringResource(if (muted) Res.string.call_unmute else Res.string.call_mute)) }
                        OutlinedButton(onClick = {
                            speaker = !speaker
                            controller.setSpeaker(speaker)
                        }) { Text(stringResource(Res.string.call_speaker)) }
                        HangUp(controller)
                    }
                }
            }
        }
    }
}

/**
 * The video call canvas: remote full-bleed (or the local camera while outgoing rings), local
 * preview pinned to the top corner once a remote exists, and the [overlay] content anchored to
 * the bottom over a black ground — video composes over black, never over the linen theme
 * surface, because camera frames against a pale background read as a broken layout the moment
 * the track pauses.
 */
@Composable
private fun VideoScaffold(video: chat.skein.call.CallVideoUi, showRemote: Boolean, overlay: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = androidx.compose.ui.graphics.Color.Black) {
        Box(Modifier.fillMaxSize()) {
            if (showRemote) {
                video.RemoteVideo(Modifier.fillMaxSize())
                video.LocalPreview(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(16.dp)
                        .size(width = 108.dp, height = 144.dp),
                )
            } else {
                video.LocalPreview(Modifier.fillMaxSize())
            }
            Column(
                Modifier.align(Alignment.BottomCenter).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.material3.LocalContentColor provides androidx.compose.ui.graphics.Color.White,
                ) {
                    androidx.compose.material3.ProvideTextStyle(
                        MaterialTheme.typography.bodyMedium.copy(color = androidx.compose.ui.graphics.Color.White),
                    ) { overlay() }
                }
            }
        }
    }
}

@Composable
private fun CallScaffold(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) { content() }
    }
}

@Composable
private fun PeerBadge(name: String) {
    Box(
        Modifier.size(96.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.take(2).uppercase().ifBlank { "?" },
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
    Spacer(Modifier.height(16.dp))
    Text(
        name.ifBlank { stringResource(Res.string.call_cd_voice_call) },
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun HangUp(controller: CallController) {
    Button(
        onClick = { controller.end() },
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
    ) { Text(stringResource(Res.string.call_hang_up)) }
}

/** One round white-on-scrim control of the video row. */
@Composable
private fun VideoControl(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit) {
    FilledIconButton(
        onClick = onClick,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.45f),
            contentColor = androidx.compose.ui.graphics.Color.White,
        ),
    ) { Icon(icon, contentDescription = description) }
}

@Composable
private fun VideoHangUp(controller: CallController) {
    FilledIconButton(
        onClick = { controller.end() },
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = MaterialTheme.colorScheme.secondary,
            contentColor = androidx.compose.ui.graphics.Color.White,
        ),
    ) { Icon(Icons.Filled.CallEnd, contentDescription = stringResource(Res.string.call_hang_up)) }
}

/**
 * mm:ss off the controller's start stamp; the server row stays the referee of what a call was.
 */
@Composable
private fun Elapsed(startedAtMillis: Long, color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified) {
    var now by remember { mutableLongStateOf(startedAtMillis) }
    LaunchedEffect(startedAtMillis) {
        while (true) {
            now = kotlin.time.Clock.System.now().toEpochMilliseconds()
            delay(1_000)
        }
    }
    val seconds = ((now - startedAtMillis) / 1_000).coerceAtLeast(0)
    val mm = (seconds / 60).toString().padStart(2, '0')
    val ss = (seconds % 60).toString().padStart(2, '0')
    Text(
        "$mm:$ss",
        color = color.takeIf { it != androidx.compose.ui.graphics.Color.Unspecified }
            ?: MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun endedLabel(reason: String): String = stringResource(
    when (reason) {
        "declined" -> Res.string.call_ended_declined
        "missed" -> Res.string.call_ended_missed
        "cancelled" -> Res.string.call_ended_cancelled
        "busy" -> Res.string.call_ended_busy
        "failed" -> Res.string.call_ended_failed
        RelayPolicy.UNAVAILABLE_REASON -> Res.string.call_ended_relay_unavailable
        else -> Res.string.call_ended_completed
    },
)
