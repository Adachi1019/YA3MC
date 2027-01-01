package org.yaqmc.android.nativeui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.isActive
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.yaqmc.amll.model.LyricLine as AmllLine
import dev.yaqmc.amll.model.LyricWord as AmllWord
import dev.yaqmc.amll.state.AMLLPlayerState
import dev.yaqmc.amll.ui.AMLLPlayer
import dev.yaqmc.amll.ui.AMLLStyle

/**
 * Converts the provider lyric document into AMLL lines on the same timeline as [Lyrics.time]:
 * display time = media position + user adjustment - document offset. Line/word timestamps therefore
 * stay in document time while the playback clock is shifted before being pushed to the renderer.
 */
internal fun Lyrics.amllLines(settings: NativeLyricPreferences): List<AmllLine> {
    val result = ArrayList<AmllLine>(lines.size)
    for (index in lines.indices) {
        val line = lines[index]
        val start = line.start ?: continue
        if (line.text.isBlank()) continue
        val rawEnd = end(index)
        val cappedEnd = if (rawEnd == Long.MAX_VALUE) start + MAX_AMLL_LINE_MS
        else rawEnd.coerceAtMost(start + MAX_AMLL_LINE_MS)
        val lineStart = start.coerceAtLeast(0L)
        val lineEnd = cappedEnd.coerceAtLeast(lineStart)
        result += AmllLine(
            words = line.amllWords(lineStart, lineEnd, wordSynchronized),
            translatedLyric = line.translation.takeIf { showLyricSecondary(settings.translation, it, line.text, false) }.orEmpty(),
            romanLyric = line.romanization.takeIf { showLyricSecondary(settings.romanization, it, line.text, true) }.orEmpty(),
            startTimeMs = lineStart,
            endTimeMs = lineEnd,
        )
    }
    return result
}

private const val MAX_AMLL_LINE_MS = 60_000L
private const val AMLL_SPRING_LINE_LEAD_MS = 100L
private const val AMLL_SNAP_LINE_LEAD_MS = 60L
private const val AMLL_MAX_WORD_OVERLAP_MS = 60L

/**
 * Anticipates AMLL line-focus switches slightly ahead of the vocal onset so AMLL's spring scroll
 * glides the incoming line into focus cleanly on the beat, while clamping the previous line's
 * `endTimeMs` so adjacent lines never overlap and fight for active focus during transitions.
 * Individual [AmllWord] timestamps remain untouched so word-by-word karaoke stays dead-on-beat.
 */
internal fun anticipateAmllLineSwitches(
    lines: List<AmllLine>,
    enableSpring: Boolean,
    wordSynchronized: Boolean,
): List<AmllLine> {
    if (lines.isEmpty()) return lines
    val leadMs = if (enableSpring) AMLL_SPRING_LINE_LEAD_MS else AMLL_SNAP_LINE_LEAD_MS
    val out = ArrayList<AmllLine>(lines.size)
    for (i in lines.indices) {
        val cur = lines[i]
        val prev = out.lastOrNull()
        val prevOrig = lines.getOrNull(i - 1)
        val rawLeadStart = (cur.startTimeMs - leadMs).coerceAtLeast(0L)
        val minAllowed = if (prev != null && prevOrig != null) {
            if (wordSynchronized) {
                val prevLastWordEnd = prevOrig.words.lastOrNull()?.endTimeMs ?: prevOrig.endTimeMs
                val wordSafeFloor = (prevLastWordEnd - AMLL_MAX_WORD_OVERLAP_MS).coerceAtLeast(prev.startTimeMs + 1L)
                maxOf(prev.startTimeMs + 1L, minOf(wordSafeFloor, cur.startTimeMs))
            } else {
                // Line-synced LRC sets prev.endTimeMs == cur.startTimeMs synthetically; allow full lead
                // as long as line order remains strictly monotonic.
                prev.startTimeMs + 1L
            }
        } else {
            0L
        }
        val anticipatedStart = rawLeadStart.coerceIn(minAllowed, cur.startTimeMs)
        // Shrink previous line's endTimeMs so two lines never collide as active at the same time.
        if (prev != null && prevOrig != null && prev.endTimeMs > anticipatedStart) {
            val prevMinEnd = if (wordSynchronized) {
                val prevLastWordEnd = prevOrig.words.lastOrNull()?.endTimeMs ?: prev.startTimeMs
                maxOf(prev.startTimeMs, minOf(prevLastWordEnd, prev.endTimeMs))
            } else {
                prev.startTimeMs
            }
            val clampedEnd = maxOf(prevMinEnd, anticipatedStart).coerceAtMost(prev.endTimeMs)
            if (clampedEnd != prev.endTimeMs) {
                out[out.lastIndex] = prev.copy(endTimeMs = clampedEnd)
            }
        }
        val safeEnd = cur.endTimeMs.coerceAtLeast(anticipatedStart)
        out += if (anticipatedStart != cur.startTimeMs || safeEnd != cur.endTimeMs) {
            cur.copy(startTimeMs = anticipatedStart, endTimeMs = safeEnd)
        } else {
            cur
        }
    }
    return out
}

private fun LyricLine.amllWords(start: Long, end: Long, wordSynchronized: Boolean): List<AmllWord> {
    // AMLL renders the line by joining word texts, so punctuation/spacing that the provider left
    // between timed words must ride on the preceding word instead of being dropped.
    val spans = if (wordSynchronized && words.isNotEmpty()) wordSpans() else emptyList()
    if (spans.isEmpty()) return listOf(AmllWord(start, end, text))
    return spans.mapIndexed { index, span ->
        val wordStart = span.word.start.coerceAtLeast(0L)
        val sliceStart = if (index == 0) 0 else span.start
        val sliceEnd = spans.getOrNull(index + 1)?.start ?: text.length
        AmllWord(wordStart, span.word.end.coerceAtLeast(wordStart), text.substring(sliceStart, sliceEnd))
    }
}

@Composable
internal fun AmllLyricList(
    lyrics: Lyrics, clock: State<Long>, playing: Boolean, settings: NativeLyricPreferences,
    seek: (Long) -> Unit, modifier: Modifier = Modifier, baseSize: Float? = null, fadeEdges: Boolean = false,
    active: Boolean = true,
    livePlayer: StateFlow<PlayerState>? = null,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lines = remember(lyrics, settings.translation, settings.romanization, lyrics.wordSynchronized, settings.spring) {
        anticipateAmllLineSwitches(
            lines = lyrics.amllLines(settings),
            enableSpring = settings.spring,
            wordSynchronized = lyrics.wordSynchronized,
        )
    }
    val state = remember(lyrics.songId) {
        val initPos = ((livePlayer?.value?.position ?: clock.value) + settings.timingOffsetMs - lyrics.offset).coerceAtLeast(0L)
        AMLLPlayerState(initialPositionMs = initPos, initialIsPlaying = playing)
    }
    LaunchedEffect(lines) { state.setLyricLines(lines) }
    // Single vsync-aligned frame driver directly from livePlayer (via LyricClock), avoiding
    // double withFrameNanos loops and high-rate Compose MutableLongState snapshot invalidations
    // across any adaptive display refresh rate (60/90/120/144/145/165/240 Hz+).
    LaunchedEffect(lyrics.songId, livePlayer, clock, playing, active, settings.timingOffsetMs, lyrics.offset, lifecycle) {
        fun display(position: Long): Long =
            (position + settings.timingOffsetMs - lyrics.offset).coerceAtLeast(0L)
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!active) {
                // Offscreen pager page: park the lyric canvas without spinning a frame loop.
                state.update(display(livePlayer?.value?.position ?: clock.value), false)
                return@repeatOnLifecycle
            }
            if (!playing) {
                if (livePlayer != null) {
                    livePlayer.map { it.position }.distinctUntilChanged().collect {
                        state.update(display(it), false)
                    }
                } else {
                    snapshotFlow { clock.value }.collect { state.update(display(it), false) }
                }
                return@repeatOnLifecycle
            }
            if (livePlayer != null) {
                val initWall = System.currentTimeMillis()
                val initState = livePlayer.value
                val initAge = if (initState.sampledAt > 0L) (initWall - initState.sampledAt).coerceIn(0L, 2_000L) else 0L
                val initRaw = initState.position + initAge
                val initClamped = if (initState.duration > 0L) initRaw.coerceAtMost(initState.duration) else initRaw
                var lastDispatchedMs = display(initClamped)
                state.update(lastDispatchedMs, true)
                var anchorNanos = Long.MIN_VALUE
                var anchorWall = 0L
                val lyricClock = LyricClock()
                var lastSampledAt = Long.MIN_VALUE
                var lastSamplePosition = Long.MIN_VALUE
                while (isActive) {
                    withFrameNanos { frameNanos ->
                        val current = livePlayer.value
                        if (anchorNanos == Long.MIN_VALUE) {
                            anchorNanos = frameNanos
                            anchorWall = System.currentTimeMillis()
                            val initialAgeMs = if (current.sampledAt > 0L) {
                                (anchorWall - current.sampledAt).coerceIn(0L, 2_000L)
                            } else {
                                0L
                            }
                            lyricClock.reset(current.position + initialAgeMs, frameNanos)
                            lastSampledAt = current.sampledAt
                            lastSamplePosition = current.position
                        } else if (current.sampledAt != lastSampledAt || current.position != lastSamplePosition) {
                            lastSampledAt = current.sampledAt
                            lastSamplePosition = current.position
                            val frameWall = anchorWall + (frameNanos - anchorNanos) / 1_000_000L
                            val sampleAgeMs = if (current.sampledAt > 0L) {
                                (frameWall - current.sampledAt).coerceIn(0L, 2_000L)
                            } else {
                                0L
                            }
                            lyricClock.sync(current.position, sampleAgeMs, frameNanos)
                        }
                        val raw = lyricClock.valueAt(frameNanos)
                        val clamped = if (current.duration > 0L) raw.coerceAtMost(current.duration) else raw
                        val displayMs = display(clamped)
                        if (displayMs != lastDispatchedMs) {
                            lastDispatchedMs = displayMs
                            state.update(displayMs)
                        }
                    }
                }
            } else {
                state.updatePlaybackState(true)
                var lastDispatchedMs = Long.MIN_VALUE
                while (isActive) {
                    withFrameNanos {
                        val displayMs = display(clock.value)
                        if (displayMs != lastDispatchedMs) {
                            lastDispatchedMs = displayMs
                            state.update(displayMs)
                        }
                    }
                }
            }
        }
    }
    // AMLL draws lines on a Canvas, so mirror the renderer's active line into semantics for
    // accessibility and UI checks without invalidating on every position tick.
    val activeText by remember(state) { derivedStateOf { state.lyricLines.getOrNull(state.activeLineIndex)?.text.orEmpty() } }
    BoxWithConstraints(modifier.fillMaxHeight().testTag("lyrics-viewport")) {
        val size = (baseSize ?: (maxHeight.value * 0.085f).coerceIn(22f, 48f)) * settings.fontScale
        val activeColor = MaterialTheme.colorScheme.primary
        val onBgColor = MaterialTheme.colorScheme.onBackground
        val inactiveColor = remember(onBgColor) { onBgColor.copy(alpha = 0.62f) }
        val secondary = remember(onBgColor) { onBgColor.copy(alpha = 0.72f) }
        val style = remember(activeColor, inactiveColor, secondary, size, settings) {
            AMLLStyle(
                activeColor = activeColor,
                inactiveColor = inactiveColor,
                secondaryActiveColor = secondary,
                secondaryInactiveColor = secondary,
                lineFontSize = size.sp,
                secondaryFontSize = (size * 0.55f).sp,
                lyricFontWeight = FontWeight(settings.fontWeight),
                enableScale = settings.scale,
                enableBlur = settings.blur,
                enableSpring = settings.spring,
                hidePassedLines = settings.hidePassed,
                wordFadeWidthEm = (settings.fadeWidth * 2f).coerceIn(0.2f, 2f),
                lineHeight = (size * settings.lineHeight).sp,
                enableWordEmphasis = false,
            )
        }
        // Two-strip cached DstIn alpha fade: zero per-frame allocations, skips 88% of middle pixels,
        // and fades seamlessly over any blurred artwork or custom wallpaper without color seams.
        val edgeFade = remember(fadeEdges) {
            if (fadeEdges) {
                Modifier
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithCache {
                        val edgeHeight = this.size.height * 0.06f
                        val topBrush = Brush.verticalGradient(
                            0f to Color.Transparent,
                            1f to Color.Black,
                            startY = 0f,
                            endY = edgeHeight,
                        )
                        val bottomBrush = Brush.verticalGradient(
                            0f to Color.Black,
                            1f to Color.Transparent,
                            startY = this.size.height - edgeHeight,
                            endY = this.size.height,
                        )
                        onDrawWithContent {
                            drawContent()
                            drawRect(
                                brush = topBrush,
                                size = Size(this.size.width, edgeHeight),
                                blendMode = BlendMode.DstIn,
                            )
                            drawRect(
                                brush = bottomBrush,
                                topLeft = Offset(0f, this.size.height - edgeHeight),
                                size = Size(this.size.width, edgeHeight),
                                blendMode = BlendMode.DstIn,
                            )
                        }
                    }
            } else {
                Modifier
            }
        }
        Box(Modifier.fillMaxSize().then(edgeFade).testTag("lyrics-surface").semantics {
            if (activeText.isNotEmpty()) contentDescription = activeText
        }) {
            AMLLPlayer(
                state = state,
                modifier = Modifier.fillMaxSize(),
                style = style,
                onLineClick = { line ->
                    val targetLineStart = line.words.firstOrNull()?.startTimeMs ?: line.startTimeMs
                    val media = (targetLineStart - settings.timingOffsetMs + lyrics.offset).coerceAtLeast(0L)
                    seek(media)
                    state.seekTo((media + settings.timingOffsetMs - lyrics.offset).coerceAtLeast(0L))
                },
            )
        }
    }
}
