package net.bcc.app

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.luminance
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.launch

/** Kinds that open inside the app (the rest goes to another app). */
fun opensInApp(k: Kind) = k in setOf(Kind.IMAGE, Kind.VIDEO, Kind.AUDIO, Kind.TABLE)

/** Dialog over the whole screen, also behind the status and navigation bar (nothing of the page below looks out). */
@Composable
fun FullScreen(onClose: () -> Unit, black: Boolean = true, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        val lightIcons = black || MaterialTheme.colorScheme.background.luminance() < 0.5f
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { w ->
                w.isNavigationBarContrastEnforced = false
                WindowCompat.getInsetsController(w, view).run { isAppearanceLightStatusBars = !lightIcons; isAppearanceLightNavigationBars = !lightIcons }
            }
        }
        content()
    }
}

@Composable
private fun ViewerFrame(title: String, onClose: () -> Unit, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    FullScreen(onClose) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            Box(Modifier.fillMaxSize().systemBarsPadding()) { content() }
            Row(Modifier.fillMaxWidth().background(Color(0x88000000)).statusBarsPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Schließen", tint = Color.White) }
                Text(title, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                actions()
            }
        }
    }
}

/** Video/audio streamed from the NAS (no full download first); the same trusted, logged-in connection. */
@OptIn(UnstableApi::class)
@Composable
fun MediaViewer(api: NasApi, item: Item, path: String, onClose: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    val player = remember {
        ExoPlayer.Builder(c).setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(api.client))).build().apply {
            setMediaItem(MediaItem.fromUri(api.fileUrl(path)))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) { error = "Dieses Format kann das Handy hier nicht abspielen." }
        }
        player.addListener(l)
        onDispose { player.removeListener(l); player.release() }
    }
    ViewerFrame(item.name, onClose, actions = {
        IconButton(onClick = { scope.launch { try { openWithApp(c, api.toCache(api.fileUrl(path), item.name), item.mime) } catch (_: Exception) {} } }) {
            Icon(Icons.AutoMirrored.Filled.OpenInNew, "Mit anderer App öffnen", tint = Color.White)
        }
    }) {
        if (error == null) {
            AndroidView(factory = { PlayerView(it).apply { this.player = player; setShowNextButton(false); setShowPreviousButton(false) } },
                modifier = Modifier.fillMaxSize().padding(top = 48.dp))
        } else {
            Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(error!!, color = Color.White)
                TextButton(onClick = { scope.launch { try { openWithApp(c, api.toCache(api.fileUrl(path), item.name), item.mime) } catch (_: Exception) {} } }) {
                    Text("Mit anderer App öffnen")
                }
            }
        }
    }
}

/** CSV/TSV as a scrollable table. */
@Composable
fun TableViewer(api: NasApi, item: Item, path: String, onClose: () -> Unit) {
    var rows by remember { mutableStateOf<List<List<String>>?>(null) }
    LaunchedEffect(path) { rows = try { api.table(path) } catch (e: Exception) { emptyList() } }
    FullScreen(onClose, black = false) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Schließen") }
                    Text(item.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                }
                val r = rows
                when {
                    r == null -> Loading()
                    r.isEmpty() -> Text("Keine Vorschau möglich.", Modifier.padding(16.dp))
                    else -> Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                        LazyColumn(contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
                            itemsIndexed(r) { i, row ->
                                Row(Modifier.background(if (i == 0) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent)) {
                                    row.forEach { cell ->
                                        Text(cell, Modifier.width(140.dp).padding(horizontal = 8.dp, vertical = 6.dp), maxLines = 1,
                                            overflow = TextOverflow.Ellipsis, fontWeight = if (i == 0) FontWeight.SemiBold else FontWeight.Normal,
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
