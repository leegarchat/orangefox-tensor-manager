package com.orangefox.tensor.manager.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring

/**
 * Flight-morph primitives ported from the reference implementations
 * (PixelExtraParts thermal section / LeeGarUpdater ui.pep):
 * tactile press feedback + shared morph math and anchor-coordinate helpers.
 * Used as-is by FlightMorphOverlay — do not re-implement.
 */
/** Shrinks content while pressed, springs back on release. */
fun Modifier.tactilePressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.965f,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) pressedScale else 1f,
        animationSpec = spring(
            stiffness = Spring.StiffnessMedium,
            dampingRatio = Spring.DampingRatioNoBouncy,
        ),
        label = "TactilePressScale",
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}


/** Smoothstep easing shared by every morph curve. */
internal fun sstepE(x: Float, edge0: Float, edge1: Float): Float {
    if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** Mutable holder for anchor coordinates measured during flight. */
@Stable
internal class StudioCoordsRef(var value: LayoutCoordinates? = null)

/** Root-relative bounds ignoring clip viewports. */
internal fun LayoutCoordinates.unclippedBoundsInRoot(): Rect {
    if (!isAttached) return Rect.Zero
    val pos = positionInRoot()
    return Rect(
        offset = Offset(pos.x, pos.y),
        size = Size(size.width.toFloat(), size.height.toFloat()),
    )
}
