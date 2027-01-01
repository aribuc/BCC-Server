package de.bcc.fotos.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.effect.Crop
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Editing videos in the app (stage 3) with the media3 Transformer: reads the video decrypted through https://store.bcc/n/..
 * (StoreWeb, only on the phone), writes H.264/AAC MP4 into a file under cacheDir/video-edit, which is deleted right after
 * uploading or cancelling (any left over are cleaned up by [clearVideoTemp] after an hour).
 */
const val VIDEO_NOPE = "Dieses Video kann das Handy nicht bearbeiten."

/** Error when computing a video: the message can be shown like this. */
class VideoEditException(message: String, cause: Throwable? = null) : Exception(message, cause)

fun videoTempDir(c: Context): File = File(c.cacheDir, "video-edit").apply { mkdirs() }

/** Delete leftovers older than `maxAgeMs` (a running edit is younger). */
fun clearVideoTemp(c: Context, maxAgeMs: Long = 3_600_000L, now: Long = System.currentTimeMillis()) {
    File(c.cacheDir, "video-edit").listFiles()?.forEach { if (now - it.lastModified() > maxAgeMs) it.deleteRecursively() }
}

/**
 * Effects in this order: stabilise (if `stab` was measured), turn (clockwise), crop
 * (on the turned picture), to an even size, speed.
 */
internal fun videoEffects(r: VideoRecipe, srcW: Int, srcH: Int, stab: StabPlan? = null): List<Effect> {
    val (w, h) = videoOut(r, srcW, srcH)
    val (x0, y0, x1, y1) = r.crop.map { it.toFloat() }
    return buildList {
        if (stab != null) add(stabEffect(stab, ((r.trim?.get(0) ?: 0.0) * 1e6).roundToLong()))
        // media3 turns anticlockwise
        if (r.rot != 0) add(ScaleAndRotateTransformation.Builder().setRotationDegrees((360 - r.rot).toFloat()).build())
        if (!(x0 == 0f && y0 == 0f && x1 == 1f && y1 == 1f)) add(Crop(2 * x0 - 1, 2 * x1 - 1, 1 - 2 * y1, 1 - 2 * y0))
        add(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_STRETCH_TO_FIT))
        if (r.speed != 1.0) add(SpeedChangeEffect(r.speed.toFloat()))
    }
}

/** The measured correction as a matrix per frame. media3 counts the time from the start of the trimmed piece. */
private fun stabEffect(p: StabPlan, fromUs: Long): MatrixTransformation {
    val m = Matrix()
    return MatrixTransformation { t ->
        m.setValues(ndcMatrix(correctionAt(p.corr, p.timesUs, t + fromUs), p.w, p.h, STAB_ZOOM))
        m
    }
}

/**
 * Makes the edited video. `srcW`/`srcH` = size as shown (x.w/x.h). `onProgress` 0..1 (on the main thread).
 * Cancelling = cancel the coroutine: the transformer stops and the file is deleted. With `r.stab` the motion is
 * measured first (progress 0..0.45), then it computes (0.45..1).
 */
suspend fun exportVideo(ctx: Context, http: OkHttpClient, srcUrl: String, srcW: Int, srcH: Int, r: VideoRecipe,
                        onProgress: (Float) -> Unit): File = withContext(Dispatchers.Main) {
    val stab = if (r.stab) measureShake(http, srcUrl, r) { p -> main(onProgress, p * STAB_PART) } else null
    val part = if (stab != null) STAB_PART else 0f
    val out = File(videoTempDir(ctx), "${System.currentTimeMillis()}-${(Math.random() * 1e9).toLong()}.mp4")
    val clip = MediaItem.ClippingConfiguration.Builder().apply {
        r.trim?.let { setStartPositionMs((it[0] * 1000).roundToLong()); setEndPositionMs((it[1] * 1000).roundToLong()) }
    }.build()
    val item = MediaItem.Builder().setUri(srcUrl).setClippingConfiguration(clip).build()
    val edited = EditedMediaItem.Builder(item).setRemoveAudio(!hasSound(r))
        .setEffects(Effects(emptyList(), videoEffects(r, srcW, srcH, stab))).build()
    val data = DefaultDataSource.Factory(ctx, OkHttpDataSource.Factory(http))
    val loader = DefaultAssetLoaderFactory(ctx, DefaultDecoderFactory.Builder(ctx).build(), Clock.DEFAULT,
        DefaultMediaSourceFactory(data), DataSourceBitmapLoader(ctx))
    val main = Handler(Looper.getMainLooper())
    coroutineScope {
        suspendCancellableCoroutine<File> { cont ->
            val t = Transformer.Builder(ctx).setVideoMimeType(MimeTypes.VIDEO_H264).setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setAssetLoaderFactory(loader)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) {
                        if (cont.isActive) cont.resume(out)
                    }
                    override fun onError(composition: Composition, result: ExportResult, e: ExportException) {
                        out.delete()
                        if (cont.isActive) cont.resumeWithException(VideoEditException(VIDEO_NOPE, e))
                    }
                }).build()
            cont.invokeOnCancellation { main.post { t.cancel(); out.delete() } }
            try {
                t.start(edited, out.path)
            } catch (e: Exception) {
                out.delete()
                cont.resumeWithException(VideoEditException(VIDEO_NOPE, e))
                return@suspendCancellableCoroutine
            }
            val holder = ProgressHolder()
            launch {
                while (cont.isActive) {
                    if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(part + (1 - part) * holder.progress / 100f)
                    delay(250)
                }
            }
        }
    }
}

private const val STAB_PART = 0.45f

private fun main(f: (Float) -> Unit, p: Float) = Handler(Looper.getMainLooper()).post { f(p) }

/** Turn and crop a frame as shown `b` by the recipe; `maxSide` scales down. */
fun applyToFrame(b: Bitmap, r: VideoRecipe, maxSide: Int? = null): Bitmap {
    val turned = if (r.rot == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(r.rot.toFloat()) }, true)
    val w = turned.width
    val h = turned.height
    val (ow, oh) = videoOut(r, b.width, b.height)
    val left = (w * r.crop[0]).toInt().coerceIn(0, maxOf(0, w - ow))
    val top = (h * r.crop[1]).toInt().coerceIn(0, maxOf(0, h - oh))
    val cut = Bitmap.createBitmap(turned, left, top, minOf(ow, w - left), minOf(oh, h - top))
    val f = maxSide?.let { minOf(1f, it.toFloat() / maxOf(cut.width, cut.height)) } ?: 1f
    return if (f < 1f) Bitmap.createScaledBitmap(cut, maxOf(1, (cut.width * f).roundToInt()), maxOf(1, (cut.height * f).roundToInt()), true) else cut
}

fun jpegOf(b: Bitmap, quality: Int = 92): ByteArray =
    ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
