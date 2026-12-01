package com.nuvio.app.features.player.skip

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_back
import nuvio.composeapp.generated.resources.player_skip
import nuvio.composeapp.generated.resources.player_skip_intro
import nuvio.composeapp.generated.resources.player_skip_outro
import nuvio.composeapp.generated.resources.player_skip_recap
import nuvio.composeapp.generated.resources.player_skip_movie_credits
import nuvio.composeapp.generated.resources.player_skip_to_post_credits
import org.jetbrains.compose.resources.stringResource
import com.nuvio.app.core.ui.glass.ambientLiquidGlass
import com.nuvio.app.features.analysis.SegmentGuess

/** A Guess is an outline. Detected and the other sources stay filled. */
internal fun skipButtonUsesOutline(provider: String?): Boolean = provider == SegmentGuess.PROVIDER

@Composable
fun SkipIntroButton(
    interval: SkipInterval?,
    dismissed: Boolean,
    controlsVisible: Boolean,
    onSkip: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    skipsToPostCredits: Boolean = false,
    showUndo: Boolean = false,
    onUndo: () -> Unit = {},
    reduceMotion: Boolean = false,
) {
    var lastType by remember { mutableStateOf(interval?.type) }
    var lastSkipsToPostCredits by remember { mutableStateOf(skipsToPostCredits) }
    val canSkip = interval?.internalSkipAction(emptyList()) != null
    var lastRange by remember { mutableStateOf<String?>(null) }
    if (canSkip) {
        lastType = interval?.type
        lastSkipsToPostCredits = skipsToPostCredits
        lastRange = skipRangeLabel(interval.startTime, interval.endTime)
    }
    val shouldShow = canSkip && (!dismissed || controlsVisible)

    var autoHidden by remember { mutableStateOf(false) }
    var manuallyDismissed by remember { mutableStateOf(false) }
    val progress = remember { Animatable(0f) }

    // Reset auto-hide and progress when interval category changes (opening/ending/recap),
    // but not when the same category switches provider (e.g. op[aniskip] -> intro[chapters]).
    val intervalCategory = interval?.type?.let { segmentCategory(it) }
    LaunchedEffect(intervalCategory) {
        autoHidden = false
        manuallyDismissed = false
        progress.snapTo(0f)
    }

    LaunchedEffect(dismissed) {
        if (!dismissed) {
            if (!manuallyDismissed) {
                autoHidden = false
                progress.snapTo(0f)
            }
        } else {
            manuallyDismissed = true
        }
    }

    LaunchedEffect(shouldShow, autoHidden, controlsVisible) {
        if (shouldShow && !autoHidden && !controlsVisible) {
            progress.animateTo(
                1f,
                animationSpec = tween(
                    durationMillis = ((1f - progress.value) * 10000).toInt().coerceAtLeast(1),
                    easing = LinearEasing,
                ),
            )
            autoHidden = true
        }
    }

    val isVisible = shouldShow && (!autoHidden || controlsVisible) && !showUndo
    val snapUndo = skipUndoMotionSnaps(reduceMotion)
    val undoEnter = if (snapUndo) EnterTransition.None else fadeIn(tween(300)) + scaleIn(tween(300), initialScale = 0.8f)
    val undoExit = if (snapUndo) ExitTransition.None else fadeOut(tween(200)) + scaleOut(tween(200), targetScale = 0.8f)

    Box(modifier) {
    AnimatedVisibility(
        visible = showUndo,
        enter = undoEnter,
        exit = undoExit,
    ) {
        val label = stringResource(Res.string.action_back)
        val shape = RoundedCornerShape(16.dp)
        Row(
            modifier = Modifier
                .clip(shape)
                .ambientLiquidGlass(
                    shape = shape,
                    tint = Color(0xFF1E1E1E).copy(alpha = 0.6f),
                    fallback = Color(0xFF1E1E1E).copy(alpha = 0.85f),
                    blurRadius = 18.dp,
                    refractionHeight = 10.dp,
                    refractionAmount = 14.dp,
                )
                .clickable(role = Role.Button, onClick = onUndo)
                .semantics { contentDescription = label }
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.ArrowBack,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = label,
                color = Color.White,
                fontSize = 14.sp,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }

    val outlined = skipButtonUsesOutline(interval?.provider)
    val enter = if (reduceMotion) {
        fadeIn(tween(0))
    } else {
        fadeIn(tween(300)) + scaleIn(tween(300), initialScale = 0.8f)
    }
    val exit = if (reduceMotion) {
        fadeOut(tween(0))
    } else {
        fadeOut(tween(200)) + scaleOut(tween(200), targetScale = 0.8f)
    }
    AnimatedVisibility(
        visible = isVisible,
        enter = enter,
        exit = exit,
    ) {
        val shape = RoundedCornerShape(16.dp)
        val surface = if (outlined) {
            Modifier
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f), shape)
                .border(1.5.dp, Color.White.copy(alpha = 0.85f), shape)
        } else {
            Modifier.ambientLiquidGlass(
                shape = shape,
                tint = Color(0xFF1E1E1E).copy(alpha = 0.6f),
                fallback = Color(0xFF1E1E1E).copy(alpha = 0.85f),
                blurRadius = 18.dp,
                refractionHeight = 10.dp,
                refractionAmount = 14.dp,
            )
        }
        Column(
            modifier = Modifier
                .width(IntrinsicSize.Max)
                .clip(shape)
                .then(surface)
                .clickable(enabled = canSkip) { onSkip() },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.SkipNext,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = skipLabel(lastType, lastSkipsToPostCredits),
                    color = Color.White,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(start = 8.dp),
                )
                lastRange?.let { range ->
                    Text(
                        text = range,
                        color = Color.White.copy(alpha = 0.75f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
                skipSourceLabel(interval?.provider)?.let { tag ->
                    Text(
                        text = tag,
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.White.copy(alpha = 0.12f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp))
                    .background(Color.White.copy(alpha = if (controlsVisible || autoHidden || dismissed) 0f else 0.15f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.value)
                        .height(3.dp)
                        .background(
                            Color(0xFF1E1E1E).copy(
                                alpha = if (controlsVisible || autoHidden || dismissed) 0f else 0.85f,
                            ),
                        ),
                )
            }
        }
    }
    }
}

@Composable
private fun skipLabel(type: String?, skipsToPostCredits: Boolean): String =
    when (type?.lowercase()) {
        "intro", "op", "mixed-op" -> stringResource(Res.string.player_skip_intro)
        "outro", "ed", "mixed-ed", "credits" -> stringResource(
            if (skipsToPostCredits) Res.string.player_skip_to_post_credits else Res.string.player_skip_outro,
        )
        "recap" -> stringResource(Res.string.player_skip_recap)
        "preview" -> "Skip Preview"
        "movie-credits" -> stringResource(
            if (skipsToPostCredits) Res.string.player_skip_to_post_credits else Res.string.player_skip_movie_credits,
        )
        else -> stringResource(Res.string.player_skip)
    }

/** "1:12–2:41" (or "1:02:05–1:03:40" past an hour) for the Skip button. */
internal fun skipRangeLabel(startSec: Double, endSec: Double): String? {
    if (endSec <= startSec || startSec < 0) return null
    return "${compactTime(startSec)}\u2013${compactTime(endSec)}"
}

private fun compactTime(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    val ss = s.toString().padStart(2, '0')
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$ss" else "$m:$ss"
}
