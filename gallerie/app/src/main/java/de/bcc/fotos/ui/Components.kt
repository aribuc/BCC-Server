package de.bcc.fotos.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Short fade-in + slight move up. Springs overshoot → limit alpha (design.md §3). */
@Composable
fun Modifier.enterAnim(): Modifier {
    val progress = remember { Animatable(0f) }
    val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    LaunchedEffect(Unit) { progress.animateTo(1f, spec) }
    return graphicsLayer {
        alpha = progress.value.coerceIn(0f, 1f)
        translationY = (1f - progress.value) * 24.dp.toPx()
    }
}

/** Empty state: large icon in a primaryContainer circle, title, short sentence, everything centred. */
@Composable
fun EmptyState(icon: ImageVector, title: String, text: String, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(96.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Spacer(Modifier.padding(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.padding(4.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.padding(12.dp))
        action()
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Loading(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
}

/** Profile picture without a photo: circle in primary with the first letter. */
@Composable
fun Avatar(name: String, size: Int = 32) {
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        // nobody is signed in
        if (name.isBlank()) Icon(Icons.Outlined.Person, null, Modifier.size((size * 0.6f).dp), tint = MaterialTheme.colorScheme.onPrimary)
        else Text(
            name.trim().take(1).uppercase(),
            color = MaterialTheme.colorScheme.onPrimary,
            style = if (size >= 40) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge,
        )
    }
}

/** Title of a group (titleSmall, primary, 20dp above) + rows in a rounded area. */
@Composable
fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).enterAnim()) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp),
        )
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column { content() }
        }
    }
}

/** Icon in a 40dp circle (primaryContainer). */
@Composable
fun RowIcon(icon: ImageVector) {
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

/** Settings row: icon on the left, title + subtitle, something on the right if wanted. The whole row can be clicked. */
@Composable
fun SettingRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    leading: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    role: Role? = null,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .then(if (onClick != null) Modifier.clickable(role = role, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            leading != null -> leading()
            icon != null -> RowIcon(icon)
        }
        if (leading != null || icon != null) Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        trailing()
    }
}

@Composable
fun SwitchRow(title: String, subtitle: String, icon: ImageVector, checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingRow(title, subtitle, icon, onClick = { onChange(!checked) }, role = Role.Switch) {
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            thumbContent = if (checked) {
                { Icon(Icons.Filled.Check, null, Modifier.size(SwitchDefaults.IconSize)) }
            } else {
                null
            },
        )
    }
}

// ------------------------------------------------------------------ motion

/** Scope for "shared elements" (the photo zooms from the grid to full screen) and the page visible at the moment. */
@OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)
val LocalSharedScope = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.animation.SharedTransitionScope?> { null }
val LocalPageScope = androidx.compose.runtime.compositionLocalOf<androidx.compose.animation.AnimatedVisibilityScope?> { null }

/** Marks a photo, so that it flies between grid and full screen when opening/closing. */
@OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.sharedPhoto(key: String): Modifier {
    val shared = LocalSharedScope.current ?: return this
    val page = LocalPageScope.current ?: return this
    return with(shared) {
        this@sharedPhoto.sharedElement(rememberSharedContentState("photo-$key"), page)
    }
}

/** Key of the photo that is flying between grid and full screen at the moment. Only this tile is a "shared element": with all of them scrolling would be sluggish. */
class Flight { var key by androidx.compose.runtime.mutableStateOf<String?>(null) }
val LocalFlight = androidx.compose.runtime.staticCompositionLocalOf { Flight() }

/** Press feedback as in Google's apps (and the BCC app): the element sinks in slightly and springs back. Costs nothing as long as nobody presses. */
fun Modifier.pressScale(source: androidx.compose.foundation.interaction.InteractionSource, pressed: Float = 0.96f): Modifier =
    this then PressScale(source, pressed)

private data class PressScale(val source: androidx.compose.foundation.interaction.InteractionSource, val pressed: Float) :
    androidx.compose.ui.node.ModifierNodeElement<PressScaleNode>() {
    override fun create() = PressScaleNode(source, pressed)
    override fun update(node: PressScaleNode) = node.follow(source, pressed)
}

private class PressScaleNode(private var source: androidx.compose.foundation.interaction.InteractionSource, private var pressed: Float) :
    Modifier.Node(), androidx.compose.ui.node.LayoutModifierNode {
    private val scale = Animatable(1f)
    private var job: kotlinx.coroutines.Job? = null

    override fun onAttach() { listen() }
    fun follow(s: androidx.compose.foundation.interaction.InteractionSource, p: Float) {
        pressed = p
        if (s !== source) { source = s; if (isAttached) listen() }
    }
    private fun listen() {
        job?.cancel()
        job = coroutineScope.launch {
            val down = HashSet<androidx.compose.foundation.interaction.PressInteraction.Press>()
            source.interactions.collect { i ->
                when (i) {
                    is androidx.compose.foundation.interaction.PressInteraction.Press -> down += i
                    is androidx.compose.foundation.interaction.PressInteraction.Release -> down -= i.press
                    is androidx.compose.foundation.interaction.PressInteraction.Cancel -> down -= i.press
                    else -> return@collect
                }
                val to = if (down.isEmpty()) 1f else pressed
                launch { scale.animateTo(to, androidx.compose.animation.core.spring(dampingRatio = 0.5f, stiffness = 700f)) }
            }
        }
    }
    override fun androidx.compose.ui.layout.MeasureScope.measure(
        measurable: androidx.compose.ui.layout.Measurable, constraints: androidx.compose.ui.unit.Constraints,
    ): androidx.compose.ui.layout.MeasureResult {
        val p = measurable.measure(constraints)
        return layout(p.width, p.height) { p.placeWithLayer(0, 0) { scaleX = scale.value; scaleY = scale.value } }
    }
}

/**
 * One line that gets smaller instead of being cut when the person has set a very large font (never below 9 dp). [calm] = grows
 * only a little with it: for words next to each other that should look alike.
 */
@Composable
fun FitText(
    text: String, style: androidx.compose.ui.text.TextStyle, modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified, calm: Boolean = false,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val smallest = with(density) { 9.dp.toSp() }
    val size = if (calm && density.fontScale > 1.3f) with(density) { (style.fontSize.value * 1.3f).dp.toSp() } else style.fontSize
    Text(
        text, modifier, color = color, style = style.copy(fontSize = size, lineHeight = androidx.compose.ui.unit.TextUnit.Unspecified), maxLines = 1, softWrap = false,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        autoSize = if (size.value > smallest.value) androidx.compose.foundation.text.TextAutoSize.StepBased(smallest, size) else null,
    )
}
