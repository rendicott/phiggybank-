package com.bitester.phiggybank

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.roundToInt

internal class PiggyBankState {
    var lastBalance: BigDecimal? = null
}

private fun BigDecimal.coins() = min(BigDecimal.valueOf(90))
    .setScale(0, RoundingMode.HALF_UP).toInt()

// Fill each row from the middle out, leaving a mound under the slot.
private val pile = buildList {
    listOf(5, 9, 11, 12, 13, 12, 11, 10, 7).forEachIndexed { row, width ->
        for (i in 0 until width) {
            val column = (i + width % 2) / 2 + if (width % 2 == 0) 0.5f else 0f
            val side = if (i % 2 == 0) 1 else -1
            add(Offset(139f + side * column * 15f, 187f - row * 14f + (i * 7 + row) % 3 - 1))
        }
    }
}

private const val FlightMs = 620
private const val StaggerMs = 105
private val ink = Color(0xFF802449)
private val glass = Color(0x28FF789C)
private val outline = Stroke(3f, cap = StrokeCap.Round)

@Composable
internal fun PiggyBank(balance: BigDecimal, state: PiggyBankState) {
    val previous = remember(balance) { state.lastBalance ?: balance }
    SideEffect { state.lastBalance = balance }
    val delta = balance - previous
    val from = previous.coins()
    val to = balance.coins()
    val flights = if (delta.signum() == 0) 0 else delta.abs().coins().coerceIn(1, 12)
    val duration = FlightMs + (flights - 1) * StaggerMs
    val elapsed = remember(balance) { Animatable(0f) }
    LaunchedEffect(balance) {
        if (flights > 0) elapsed.animateTo(duration.toFloat(), tween(duration, easing = LinearEasing))
    }
    val tears = if (balance.signum() == 0) {
        rememberInfiniteTransition(label = "Crying").animateFloat(
            0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
            label = "Falling tears"
        )
    } else null

    Canvas(Modifier.fillMaxWidth().height(190.dp)) {
        val zoom = minOf(size.width / 320f, size.height / 220f)
        withTransform({
            translate((size.width - 320f * zoom) / 2, (size.height - 220f * zoom) / 2)
            scale(zoom, zoom, Offset.Zero)
        }) {
            val time = elapsed.value
            val moving = flights > 0 && time < duration
            drawGlass()
            if (moving) {
                drawTransfer(from, to, flights, time, delta.signum() < 0)
            } else {
                repeat(to) { drawCoin(pile[it]) }
            }
            drawFace(moving && delta.signum() < 0, if (moving) null else tears?.value)
        }
    }
}

private fun DrawScope.drawTransfer(from: Int, to: Int, flights: Int, time: Float, withdrawing: Boolean) {
    // A large transfer moves a group per flight. Remove at launch, add at landing.
    fun countAfter(n: Int) = from + ((to - from) * n.toFloat() / flights).roundToInt()
    val completed = if (withdrawing) time else time - FlightMs
    val steps = if (completed < 0) 0 else (1 + (completed / StaggerMs).toInt()).coerceAtMost(flights)
    repeat(countAfter(steps)) { drawCoin(pile[it]) }

    repeat(flights) { i ->
        val progress = (time - i * StaggerMs) / FlightMs
        if (progress >= 0f && progress < 1f) {
            val t = if (withdrawing) 1f - progress else progress
            val slot = Offset(139f, 53f)
            val index = if (withdrawing) countAfter(i) else countAfter(i + 1)
            val target = pile[(index - 1).coerceAtLeast(0)]
            val position = if (t < 0.45f) {
                val u = t / 0.45f
                val start = Offset(48f + i % 3 * 18f, 26f)
                lerp(start, slot, u) - Offset(0f, 96f * u * (1f - u))
            } else {
                val u = (t - 0.45f) / 0.55f
                lerp(slot, target, u * u)
            }
            drawCoin(position, (t * 4f).coerceAtMost(1f))
        }
    }
}

private fun DrawScope.drawCoin(at: Offset, opacity: Float = 1f) {
    drawCircle(Color(0xFFFDBB30), 7.4f, at, alpha = opacity)
    drawCircle(Color(0xFFAC570E), 7.4f, at, alpha = opacity, style = Stroke(1.2f))
    drawCircle(Color(0xFFFFE992), 4.8f, at, alpha = opacity, style = Stroke(1.3f))
    drawLine(Color.White, at + Offset(-4f, -3f), at + Offset(-2f, -5f),
        strokeWidth = 1.5f, cap = StrokeCap.Round, alpha = opacity)
}

private fun DrawScope.drawGlass() {
    drawOval(ink.copy(alpha = 0.08f), Offset(42f, 201f), Size(219f, 16f))
    val tail = Path().apply {
        moveTo(42f, 110f)
        cubicTo(6f, 112f, 16f, 78f, 29f, 92f)
        cubicTo(38f, 105f, 7f, 112f, 8f, 83f)
    }
    drawPath(tail, ink, style = outline)
    for (x in listOf(79f, 182f)) {
        val foot = Path().apply {
            moveTo(x, 181f)
            lineTo(x + 3f, 208f)
            lineTo(x + 25f, 208f)
            lineTo(x + 29f, 181f)
            close()
        }
        drawPath(foot, glass)
        drawPath(foot, ink, style = outline)
    }
    val body = Path().apply {
        moveTo(139f, 52f)
        cubicTo(80f, 52f, 37f, 81f, 37f, 125f)
        cubicTo(37f, 170f, 79f, 198f, 139f, 198f)
        cubicTo(210f, 198f, 286f, 178f, 286f, 123f)
        cubicTo(286f, 90f, 259f, 52f, 139f, 52f)
        close()
    }
    drawPath(body, glass)
    drawPath(body, ink, style = outline)
    drawLine(ink, Offset(118f, 53f), Offset(160f, 53f), 7f, StrokeCap.Round)
    drawArc(Color.White, 202f, 45f, false, Offset(46f, 61f), Size(186f, 129f),
        style = Stroke(6f, cap = StrokeCap.Round))
    val ear = Path().apply {
        moveTo(195f, 62f)
        cubicTo(207f, 48f, 231f, 32f, 234f, 44f)
        cubicTo(238f, 65f, 229f, 82f, 213f, 84f)
    }
    drawPath(ear, Color(0xB8FFAAC0))
    drawPath(ear, ink, style = outline)
}

private fun DrawScope.drawFace(worried: Boolean, tears: Float?) {
    drawOval(Color(0xFFFFACC2), Offset(270f, 112f), Size(39f, 35f))
    drawOval(ink, Offset(270f, 112f), Size(39f, 35f), style = outline)
    for (x in listOf(283f, 296f)) {
        drawOval(ink, Offset(x - 2.5f, 124f), Size(5f, 11f))
    }
    drawOval(Color(0x80FF7999), Offset(227f, 125f), Size(26f, 13f))
    drawCircle(ink, 6f, Offset(247f, 111f))
    drawCircle(Color.White, 2f, Offset(249f, 109f))
    if (worried || tears != null) {
        drawLine(ink, Offset(237f, 101f), Offset(250f, 95f), 3f, StrokeCap.Round)
        drawArc(ink, 200f, 140f, false, Offset(239f, 148f), Size(23f, 17f), style = outline)
    } else {
        drawArc(ink, 15f, 150f, false, Offset(237f, 135f), Size(27f, 23f), style = outline)
    }
    if (worried) drawDrop(Offset(267f, 97f), 1f)
    if (tears != null) {
        repeat(2) {
            val t = (tears + it * 0.5f) % 1f
            drawDrop(Offset(244f - 13f * t, 123f + 57f * t * t), 1f - t * t)
        }
    }
}

private fun DrawScope.drawDrop(at: Offset, opacity: Float) {
    val drop = Path().apply {
        moveTo(at.x, at.y - 7f)
        relativeCubicTo(-15f, 19f, 15f, 19f, 0f, 0f)
    }
    drawPath(drop, Color(0xFF219AD6), alpha = opacity)
    drawCircle(Color.White, 1.5f, at + Offset(-1f, 2f), alpha = opacity)
}
