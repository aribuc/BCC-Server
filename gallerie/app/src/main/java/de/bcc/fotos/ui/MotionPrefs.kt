package de.bcc.fotos.ui

import android.content.Context
import android.provider.Settings

/** Bewegung nur, wenn am Handy nicht „Animationen entfernen“ eingestellt ist (Animator-Dauer 0). */
fun motionOn(scale: Float): Boolean = scale > 0f

fun motionOn(context: Context): Boolean =
    motionOn(runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) }.getOrDefault(1f))

/** Hüpfen nur, wenn [on] beim selben Ding gerade eingeschaltet wurde (nicht beim ersten Anzeigen, nicht beim Weiterblättern). */
fun shouldHop(prevKey: Any?, prevOn: Boolean, key: Any?, on: Boolean): Boolean = prevKey != null && prevKey == key && on && !prevOn

/** Kleiner Hüpfer (Skalierung), wenn [on] für [key] eingeschaltet wird. Ohne Bewegung (Animationen entfernt) bleibt es bei 1. */
@androidx.compose.runtime.Composable
fun rememberHop(key: Any?, on: Boolean): Float {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scale = androidx.compose.runtime.remember { androidx.compose.animation.core.Animatable(1f) }
    val prev = androidx.compose.runtime.remember { arrayOf<Any?>(null, false) }
    androidx.compose.runtime.LaunchedEffect(key, on) {
        val hop = shouldHop(prev[0], prev[1] as Boolean, key, on)
        prev[0] = key; prev[1] = on
        if (!hop || !motionOn(ctx)) return@LaunchedEffect
        scale.snapTo(1f)
        scale.animateTo(1.3f, androidx.compose.animation.core.tween(120))
        scale.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.4f, stiffness = 400f))
    }
    return scale.value
}
