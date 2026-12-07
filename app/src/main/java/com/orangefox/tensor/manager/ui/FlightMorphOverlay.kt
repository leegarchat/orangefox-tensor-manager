package com.orangefox.tensor.manager.ui

import android.os.Build
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp as lerpFloat
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Generic 1:1 full-height flight pseudo-modal.
 *
 * Mechanics integrated as-is from the reference implementation
 * (LeeGarUpdater ReleaseDetailFlightOverlay core): single unified physical
 * curve `t` for geometry, source-rect → full-card morph, scrim/blur/shape
 * curves on sstepE windows, predictive-back with live progress, animated
 * close and collapse-for-removal. Only the domain content is caller-provided.
 */
@Stable
data class FlightMorphTarget(
    val sessionId: Long = System.nanoTime(),
    val source: Rect = Rect.Zero,
    val sourceBoundsProvider: () -> Rect = { source },
)

@Composable
fun FlightMorphOverlay(
    target: FlightMorphTarget?,
    scrollBlur: GraphicsLayerRecordingState,
    topInsetPx: Float,
    bottomReservedPx: Float = 0f,
    closeSignal: Int = 0,
    backBlocked: Boolean = false,
    tintAlpha: Float = 0.62f,
    onProgress: (Float) -> Unit = {},
    onClose: () -> Unit,
    header: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val flight = target ?: return
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    val flightAnim = remember(flight.sessionId) { Animatable(0f) }
    val collapseAnim = remember(flight.sessionId) { Animatable(1f) }
    val backProgress = remember(flight.sessionId) { Animatable(0f) }
    var backEdge by remember(flight.sessionId) { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    var backDyNorm by remember(flight.sessionId) { mutableFloatStateOf(0f) }
    var closing by remember(flight.sessionId) { mutableStateOf(false) }
    var closingForRemoval by remember(flight.sessionId) { mutableStateOf(false) }

    val hostCoordsRef = remember(flight.sessionId) { StudioCoordsRef() }
    val cardCoordsRef = remember(flight.sessionId) { StudioCoordsRef() }

    LaunchedEffect(flight.sessionId) {
        withFrameNanos { }
        if (!closing) {
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            flightAnim.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    stiffness = 260f,
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    visibilityThreshold = 0.002f,
                ),
            )
        }
    }

    fun closeAnimated(afterClose: (() -> Unit)? = null) {
        if (closing) return
        closing = true
        scope.launch {
            if (backProgress.value > 0.001f) {
                launch {
                    backProgress.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(
                            stiffness = 340f,
                            dampingRatio = Spring.DampingRatioNoBouncy,
                        ),
                    )
                }
            }
            flightAnim.stop()
            try {
                flightAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        stiffness = 300f,
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        visibilityThreshold = 0.004f,
                    ),
                )
            } finally {
                onProgress(0f)
                afterClose?.invoke()
                onClose()
            }
        }
    }

    fun closeForRemoval(afterClose: (() -> Unit)? = null) {
        if (closing) return
        closing = true
        closingForRemoval = true
        scope.launch {
            flightAnim.stop()
            try {
                collapseAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                )
            } finally {
                onProgress(0f)
                afterClose?.invoke()
                onClose()
            }
        }
    }

    PredictiveBackHandler(enabled = !closing && !backBlocked) { progress ->
        var startY = Float.NaN
        try {
            progress.collect { event ->
                if (startY.isNaN()) startY = event.touchY
                backEdge = event.swipeEdge
                backDyNorm = ((event.touchY - startY) / 420f).coerceIn(-1f, 1f)
                backProgress.snapTo(event.progress.coerceIn(0f, 1f))
            }
            closeAnimated()
        } catch (_: CancellationException) {
            if (backProgress.value > 0f) {
                scope.launch {
                    backProgress.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(
                            stiffness = 380f,
                            dampingRatio = Spring.DampingRatioNoBouncy,
                        ),
                    )
                }
            }
        }
    }

    val initialCloseSignal = remember(flight.sessionId) { closeSignal }
    LaunchedEffect(closeSignal) {
        if (closeSignal > initialCloseSignal && !closing) {
            closeAnimated()
        }
    }

    // Single unified physical curve `t` for geometry so position & size stay locked 1:1
    val t = flightAnim.value.coerceIn(0f, 1f)
    val collapseT = collapseAnim.value.coerceIn(0f, 1f)
    val bp = FastOutSlowInEasing.transform(backProgress.value.coerceIn(0f, 1f))
    val backScale = lerpFloat(1f, 0.88f, bp)
    val edgeSign = if (backEdge == BackEventCompat.EDGE_LEFT) 1f else -1f
    val backTx = with(density) { 18.dp.toPx() } * bp * edgeSign
    val backTy = with(density) { 12.dp.toPx() } * bp * backDyNorm
    DisposableEffect(t, collapseT, bp) {
        onProgress(t * collapseT * (1f - 0.35f * bp))
        onDispose {}
    }

    val sourceColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val targetColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val containerColor = lerpColor(sourceColor, targetColor, t)
    val scrimAlpha = 0.42f * t * collapseT * (1f - 0.35f * bp)
    val blurReveal = sstepE(t, 0.35f, 0.95f)
    val modalShape = RoundedCornerShape(lerp(16.dp, 28.dp, t) + (4.dp * bp))
    val cardBorderColor = containerColor.edgeOutline()
    val contentReveal = sstepE(t, 0.22f, 0.88f)

    val topInsetDp = with(density) { topInsetPx.coerceAtLeast(0f).toDp() }
    val navBottomDp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val targetBottomDp = maxOf(navBottomDp, with(density) { bottomReservedPx.coerceAtLeast(0f).toDp() })

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(1f),
    ) {
        val maxW = maxWidth
        val maxH = maxHeight
        val fallbackWpx = with(density) { maxWidth.toPx() }
        val fallbackHpx = with(density) { maxHeight.toPx() }

        val liveSource = flight.sourceBoundsProvider().let {
            if (it.width > 1f && it.height > 1f) it else flight.source
        }
        val endW = (maxW - 16.dp).coerceAtLeast(240.dp).coerceAtMost(maxW)
        val startW = if (liveSource.width > 1f) {
            with(density) { liveSource.width.roundToInt().toDp() }
        } else endW
        val availH = (maxH - topInsetDp - targetBottomDp).coerceAtLeast(160.dp)
        val endH = (availH - 14.dp).coerceAtLeast(140.dp)
        val startH = if (liveSource.height > 1f) {
            // Exact 1:1 with the anchor: no minimum clamp, otherwise the start
            // frame is taller than the selector and the flight visibly jumps.
            with(density) { liveSource.height.roundToInt().toDp() }
        } else 116.dp

        val cardWidth: Dp = lerp(startW.coerceIn(0.dp, maxW), endW, t)
        val cardHeight: Dp = lerp(startH, endH, t)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrimAlpha))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { if (!closing) closeAnimated() },
                ),
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = topInsetDp, bottom = targetBottomDp)
                .onPlaced { hostCoordsRef.value = it }
                .onGloballyPositioned { hostCoordsRef.value = it },
            contentAlignment = Alignment.Center,
        ) {
            val hostBounds = hostCoordsRef.value?.boundsInRoot()
            val targetHost = when {
                hostBounds != null && hostBounds.width > 1f && hostBounds.height > 1f -> hostBounds
                else -> Rect(
                    0f,
                    topInsetPx.coerceAtMost(fallbackHpx),
                    fallbackWpx,
                    (fallbackHpx - with(density) { targetBottomDp.toPx() }).coerceAtLeast(topInsetPx + 1f),
                )
            }
            val src = liveSource
            val dockW = 1f - t
            val cardWpx = with(density) { cardWidth.toPx() }.roundToInt()
            val cardHpx = with(density) { cardHeight.toPx() }.roundToInt().coerceAtLeast(1)
            val hostWpx = targetHost.width.roundToInt()
            val hostHpx = targetHost.height.roundToInt()
            val e0x = (hostWpx - cardWpx) / 2 + cardWpx / 2f - targetHost.width / 2f
            val e0y = (hostHpx - cardHpx) / 2 + cardHpx / 2f - targetHost.height / 2f

            val dx = if (targetHost.width > 1f && src.width > 1f) {
                (src.center.x - targetHost.center.x - e0x) * dockW
            } else 0f
            val dy = if (targetHost.height > 1f && src.height > 1f) {
                (src.center.y - targetHost.center.y - e0y) * dockW
            } else 0f

            val clipViewport = scrollBlur.contentBounds
                .takeIf { it.width > 1f && it.height > 1f }
                ?: Rect(0f, 0f, fallbackWpx, fallbackHpx)

            val removalScale = lerpFloat(0.88f, 1f, collapseT)
            Box(
                modifier = Modifier
                    .requiredWidth(cardWidth)
                    .requiredHeight(cardHeight)
                    .graphicsLayer {
                        translationX = dx + backTx
                        translationY = dy + backTy
                        scaleX = removalScale * backScale
                        scaleY = removalScale * backScale
                        alpha = collapseT
                    }
                    .drawWithContent {
                        if (clipViewport.width > 1f && t < 0.999f) {
                            val w = size.width
                            val h = size.height
                            val rL = src.center.x - w / 2f
                            val rT = src.center.y - h / 2f
                            val keep = 1f - t
                            clipRect(
                                left = (clipViewport.left - rL).coerceIn(0f, w) * keep,
                                top = (clipViewport.top - rT).coerceIn(0f, h) * keep,
                                right = w - (w - (clipViewport.right - rL).coerceIn(0f, w)) * keep,
                                bottom = h - (h - (clipViewport.bottom - rT).coerceIn(0f, h)) * keep,
                            ) {
                                this@drawWithContent.drawContent()
                            }
                        } else {
                            drawContent()
                        }
                    },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(modalShape)
                        .border(1.dp, cardBorderColor, modalShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            enabled = !closing,
                            onClick = {},
                        ),
                ) {
                    Box(Modifier.matchParentSize().background(containerColor))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .graphicsLayer {
                                    clip = true
                                    alpha = blurReveal
                                }
                                .onPlaced { cardCoordsRef.value = it }
                                .onGloballyPositioned { cardCoordsRef.value = it }
                                .cardFlightBlurMask(
                                    state = scrollBlur,
                                    coordsProvider = { cardCoordsRef.value },
                                ),
                        )
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .background(
                                    containerColor.copy(
                                        alpha = (tintAlpha * t).coerceIn(0f, 1f),
                                    ),
                                ),
                        )
                    }

                    val slideUpPx = with(density) { 14.dp.toPx() } * (1f - contentReveal)
                    Column(modifier = Modifier.fillMaxSize()) {
                        // Header mirrors the anchor 1:1 and must be fully visible at t = 0,
                        // so it never inherits the content reveal/fade.
                        if (header != null) {
                            Column(content = header)
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .graphicsLayer {
                                    alpha = contentReveal
                                    translationY = slideUpPx
                                }
                                .verticalScroll(rememberScrollState(), enabled = t > 0.65f),
                            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                            content = content,
                        )
                    }
                }
            }
        }
    }
}
