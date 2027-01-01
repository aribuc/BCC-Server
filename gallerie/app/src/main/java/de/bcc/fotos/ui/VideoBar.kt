package de.bcc.fotos.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import de.bcc.fotos.R
import kotlinx.coroutines.delay

/**
 * Controls of the running video. They belong to the bar of the view (shown and hidden with it, above share/delete)
 * instead of lying below it as a second bar of the player.
 */
@Stable
class VideoState(val player: Player) {
    var playing by mutableStateOf(player.isPlaying)
    var waiting by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)
    var speed by mutableFloatStateOf(1f)
    /** The sound does not work here: name of its format (empty = unknown). null = it works, or there is none. */
    var silent by mutableStateOf<String?>(null)
    /** Target when dragging the slider (null = not dragged). */
    var drag by mutableStateOf<Float?>(null)

    fun read() {
        playing = player.isPlaying
        waiting = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
        failed = player.playerError != null
        position = player.currentPosition.coerceAtLeast(0)
        duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
        val sound = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        silent = if (sound.isEmpty() || sound.any { it.isSupported(true) }) null else soundName(sound.first().getTrackFormat(0))
    }

    fun toggle() {
        when {
            player.playbackState == Player.STATE_ENDED -> { player.seekTo(0); player.play() }
            player.playerError != null -> { player.prepare(); player.play() }
            player.playWhenReady -> player.pause()
            else -> player.play()
        }
        read()
    }

    fun skip(ms: Long) {
        player.seekTo((player.currentPosition + ms).coerceIn(0, if (duration > 0) duration else Long.MAX_VALUE))
        read()
    }

    fun nextSpeed() { speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]; player.setPlaybackSpeed(speed) }

    private companion object { val SPEEDS = listOf(1f, 1.5f, 2f, 0.5f) }
}

@Composable
fun rememberVideoState(player: Player): VideoState {
    val state = remember(player) { VideoState(player) }
    DisposableEffect(player) {
        val l = object : Player.Listener { override fun onEvents(p: Player, events: Player.Events) = state.read() }
        player.addListener(l)
        onDispose { player.removeListener(l) }
    }
    return state
}

/** Play/pause in the centre; while loading the player shows its circle there. */
@Composable
fun VideoButton(v: VideoState, modifier: Modifier = Modifier) {
    if (v.waiting) return
    IconButton(onClick = { v.toggle() }, modifier = modifier.size(72.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape)) {
        Icon(
            if (v.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            stringResource(if (v.playing) R.string.mem_pause else R.string.play), Modifier.size(44.dp), tint = Color.White,
        )
    }
}

/** Time, slider, length and speed in one row. */
@Composable
fun VideoBar(v: VideoState, modifier: Modifier = Modifier) {
    // Only as long as the bar is visible
    LaunchedEffect(v, v.playing) { while (true) { v.read(); if (!v.playing) break; delay(250) } }
    val total = v.duration
    val at = v.drag?.let { (it * total).toLong() } ?: v.position
    val label = stringResource(R.string.video_position)
    v.silent?.let {
        Text(
            if (it.isEmpty()) stringResource(R.string.video_silent_any) else stringResource(R.string.video_silent, it),
            Modifier.padding(horizontal = 16.dp), color = Color.White, style = MaterialTheme.typography.labelMedium,
        )
    }
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(videoTime(at), color = Color.White, style = MaterialTheme.typography.labelMedium)
        Slider(
            value = v.drag ?: if (total > 0) (v.position.toFloat() / total).coerceIn(0f, 1f) else 0f,
            onValueChange = { v.drag = it },
            onValueChangeFinished = { v.drag?.let { v.player.seekTo((it * total).toLong()) }; v.read(); v.drag = null },
            enabled = total > 0,
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.3f)),
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp).semantics { contentDescription = label },
        )
        Text(videoTime(total), color = Color.White, style = MaterialTheme.typography.labelMedium)
        TextButton(onClick = { v.nextSpeed() }) {
            Text("${if (v.speed % 1f == 0f) v.speed.toInt().toString() else v.speed.toString().replace('.', ',')}×", color = Color.White)
        }
    }
}

/** What the sound format is called, as far as it occurs here. */
@OptIn(UnstableApi::class)
private fun soundName(f: Format): String = if (f.containerMimeType == MimeTypes.VIDEO_AVI) f.label.orEmpty() else when (f.sampleMimeType) {
    MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_X -> "DTS"
    MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus"
    MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
    MimeTypes.AUDIO_AC4 -> "AC-4"
    else -> ""
}

/** 65 s → "1:05", from an hour on "1:01:05". */
internal fun videoTime(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
