package screen.party.game.local.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import screen.party.game.local.domain.ConnectionStatus
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.PlayerIdentityCatalog
import screen.party.game.local.domain.PlayerSymbol
import screen.party.game.local.ui.theme.AccentAmber
import screen.party.game.local.ui.theme.AccentCoral
import screen.party.game.local.ui.theme.AccentCyan
import screen.party.game.local.ui.theme.AccentMint
import screen.party.game.local.ui.theme.AccentViolet
import screen.party.game.local.ui.theme.StatusConnected
import screen.party.game.local.ui.theme.StatusDisconnected
import screen.party.game.local.ui.theme.StatusReconnecting
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

fun playerTileColor(slotIndex: Int): Color =
    Color(PlayerIdentityCatalog.slotFor(slotIndex).colorArgb.toULong().toLong())

fun playerOnColor(slotIndex: Int): Color =
    Color(PlayerIdentityCatalog.slotFor(slotIndex).onColorArgb.toULong().toLong())

@Composable
fun PlayerSymbolBadge(
    slotIndex: Int,
    size: Dp = 40.dp,
    showHighContrastRing: Boolean = true,
    modifier: Modifier = Modifier
) {
    val slot = PlayerIdentityCatalog.slotFor(slotIndex)
    val bg = Color(slot.colorArgb.toULong().toLong())
    val fg = Color(slot.onColorArgb.toULong().toLong())

    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.3f))
            .background(bg)
            .then(
                if (showHighContrastRing) {
                    Modifier.border(
                        width = 1.5.dp,
                        color = Color.White.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(size * 0.3f)
                    )
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(size * 0.56f)) {
            drawPlayerSymbol(slot.symbol, fg)
        }
    }
}

fun DrawScope.drawPlayerSymbol(symbol: PlayerSymbol, color: Color) {
    val w = size.width
    val h = size.height
    val cx = w / 2f
    val cy = h / 2f
    val r = minOf(w, h) * 0.44f

    when (symbol) {
        PlayerSymbol.CIRCLE -> drawCircle(color = color, radius = r * 0.85f, center = Offset(cx, cy))
        PlayerSymbol.TRIANGLE -> {
            val p = Path().apply {
                moveTo(cx, cy - r)
                lineTo(cx + r, cy + r * 0.8f)
                lineTo(cx - r, cy + r * 0.8f)
                close()
            }
            drawPath(p, color)
        }
        PlayerSymbol.DIAMOND -> {
            val p = Path().apply {
                moveTo(cx, cy - r)
                lineTo(cx + r, cy)
                lineTo(cx, cy + r)
                lineTo(cx - r, cy)
                close()
            }
            drawPath(p, color)
        }
        PlayerSymbol.STAR -> {
            val p = Path()
            val outer = r
            val inner = r * 0.45f
            for (i in 0 until 10) {
                val angle = -PI / 2 + i * (PI / 5)
                val rad = if (i % 2 == 0) outer else inner
                val x = cx + (cos(angle) * rad).toFloat()
                val y = cy + (sin(angle) * rad).toFloat()
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            p.close()
            drawPath(p, color)
        }
        PlayerSymbol.HEXAGON -> {
            val p = Path()
            for (i in 0 until 6) {
                val angle = -PI / 2 + i * (PI / 3)
                val x = cx + (cos(angle) * r).toFloat()
                val y = cy + (sin(angle) * r).toFloat()
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            p.close()
            drawPath(p, color)
        }
        PlayerSymbol.BOLT -> {
            val p = Path().apply {
                moveTo(cx + r * 0.15f, cy - r)
                lineTo(cx - r * 0.6f, cy + r * 0.1f)
                lineTo(cx + r * 0.05f, cy + r * 0.1f)
                lineTo(cx - r * 0.2f, cy + r)
                lineTo(cx + r * 0.6f, cy - r * 0.12f)
                lineTo(cx - r * 0.02f, cy - r * 0.12f)
                close()
            }
            drawPath(p, color)
        }
        PlayerSymbol.SHIELD -> {
            val p = Path().apply {
                moveTo(cx, cy - r)
                lineTo(cx + r * 0.85f, cy - r * 0.5f)
                lineTo(cx + r * 0.65f, cy + r * 0.45f)
                lineTo(cx, cy + r)
                lineTo(cx - r * 0.65f, cy + r * 0.45f)
                lineTo(cx - r * 0.85f, cy - r * 0.5f)
                close()
            }
            drawPath(p, color)
        }
        PlayerSymbol.HEART -> {
            val p = Path().apply {
                moveTo(cx, cy + r * 0.9f)
                cubicTo(cx - r * 1.15f, cy + r * 0.1f, cx - r * 1.0f, cy - r * 0.95f, cx, cy - r * 0.25f)
                cubicTo(cx + r * 1.0f, cy - r * 0.95f, cx + r * 1.15f, cy + r * 0.1f, cx, cy + r * 0.9f)
                close()
            }
            drawPath(p, color)
        }
        PlayerSymbol.CROWN -> {
            val p = Path().apply {
                moveTo(cx - r, cy + r * 0.65f)
                lineTo(cx - r, cy - r * 0.4f)
                lineTo(cx - r * 0.35f, cy + r * 0.05f)
                lineTo(cx, cy - r * 0.7f)
                lineTo(cx + r * 0.35f, cy + r * 0.05f)
                lineTo(cx + r, cy - r * 0.4f)
                lineTo(cx + r, cy + r * 0.65f)
                close()
            }
            drawPath(p, color)
        }
        PlayerSymbol.CROSS -> {
            val stroke = r * 0.48f
            drawRoundRect(
                color = color,
                topLeft = Offset(cx - stroke / 2f, cy - r),
                size = Size(stroke, r * 2f),
                cornerRadius = CornerRadius(stroke / 3f)
            )
            drawRoundRect(
                color = color,
                topLeft = Offset(cx - r, cy - stroke / 2f),
                size = Size(r * 2f, stroke),
                cornerRadius = CornerRadius(stroke / 3f)
            )
        }
        PlayerSymbol.LEAF -> {
            val p = Path().apply {
                moveTo(cx, cy - r)
                quadraticTo(cx + r * 1.15f, cy - r * 0.1f, cx, cy + r)
                quadraticTo(cx - r * 1.15f, cy - r * 0.1f, cx, cy - r)
                close()
            }
            drawPath(p, color)
        }
        PlayerSymbol.CLOVER -> {
            val d = r * 0.42f
            val cr = r * 0.42f
            drawCircle(color, cr, Offset(cx - d, cy - d))
            drawCircle(color, cr, Offset(cx + d, cy - d))
            drawCircle(color, cr, Offset(cx - d, cy + d))
            drawCircle(color, cr, Offset(cx + d, cy + d))
        }
        PlayerSymbol.MOON -> {
            drawArc(
                color = color,
                startAngle = 40f,
                sweepAngle = 280f,
                useCenter = false,
                topLeft = Offset(cx - r * 0.8f, cy - r * 0.8f),
                size = Size(r * 1.6f, r * 1.6f),
                style = Stroke(width = r * 0.55f, cap = StrokeCap.Round)
            )
        }
        PlayerSymbol.SUN -> {
            drawCircle(color, r * 0.5f, Offset(cx, cy))
            for (i in 0 until 8) {
                val angle = i * (PI / 4)
                val x1 = cx + (cos(angle) * r * 0.65f).toFloat()
                val y1 = cy + (sin(angle) * r * 0.65f).toFloat()
                val x2 = cx + (cos(angle) * r).toFloat()
                val y2 = cy + (sin(angle) * r).toFloat()
                drawLine(color, Offset(x1, y1), Offset(x2, y2), strokeWidth = r * 0.22f, cap = StrokeCap.Round)
            }
        }
        PlayerSymbol.FLAME -> {
            val p = Path().apply {
                moveTo(cx, cy - r)
                cubicTo(cx + r * 0.9f, cy - r * 0.2f, cx + r * 0.9f, cy + r * 0.85f, cx, cy + r)
                cubicTo(cx - r * 0.9f, cy + r * 0.85f, cx - r * 0.9f, cy - r * 0.2f, cx, cy - r)
                close()
            }
            drawPath(p, color)
        }
        PlayerSymbol.SPARK -> {
            val p = Path().apply {
                moveTo(cx, cy - r)
                lineTo(cx + r * 0.28f, cy - r * 0.28f)
                lineTo(cx + r, cy)
                lineTo(cx + r * 0.28f, cy + r * 0.28f)
                lineTo(cx, cy + r)
                lineTo(cx - r * 0.28f, cy + r * 0.28f)
                lineTo(cx - r, cy)
                lineTo(cx - r * 0.28f, cy - r * 0.28f)
                close()
            }
            drawPath(p, color)
        }
    }
}

@Composable
fun ConnectionDot(status: ConnectionStatus, modifier: Modifier = Modifier) {
    val color = when (status) {
        ConnectionStatus.CONNECTED -> StatusConnected
        ConnectionStatus.RECONNECTING -> StatusReconnecting
        ConnectionStatus.DISCONNECTED -> StatusDisconnected
    }
    Box(
        modifier = modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color)
    )
}

/**
 * Explicit LTR wrapper for IP addresses, ports, room codes, and numeric timers
 * so BiDi rendering in Persian RTL mode never reverses octets or colons.
 */
@Composable
fun LtrMonoText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    fontWeight: FontWeight = FontWeight.Bold
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Text(
            text = text,
            modifier = modifier,
            color = color,
            fontWeight = fontWeight,
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")
        )
    }
}

@Composable
fun ModePreviewGraphic(
    mode: GameModeId,
    modifier: Modifier = Modifier
) {
    val accent = modeAccentColor(mode)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(accent.copy(alpha = 0.16f))
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(60.dp)) {
            val w = size.width
            val h = size.height
            when (mode) {
                GameModeId.RUSH -> {
                    drawCircle(AccentCoral, radius = w * 0.22f, center = Offset(w * 0.3f, h * 0.3f))
                    drawCircle(AccentCyan, radius = w * 0.16f, center = Offset(w * 0.72f, h * 0.35f))
                    drawCircle(AccentAmber, radius = w * 0.2f, center = Offset(w * 0.5f, h * 0.72f))
                }
                GameModeId.HOLD -> {
                    drawCircle(
                        color = AccentMint.copy(alpha = 0.28f),
                        radius = w * 0.36f,
                        style = Stroke(width = w * 0.12f)
                    )
                    drawArc(
                        color = AccentMint,
                        startAngle = -90f,
                        sweepAngle = 250f,
                        useCenter = false,
                        topLeft = Offset(w * 0.14f, h * 0.14f),
                        size = Size(w * 0.72f, h * 0.72f),
                        style = Stroke(width = w * 0.12f, cap = StrokeCap.Round)
                    )
                    drawCircle(AccentMint, radius = w * 0.12f)
                }
                GameModeId.ECHO -> {
                    val gap = w * 0.08f
                    val box = (w - gap) / 2f
                    drawRoundRect(AccentCoral, Offset(0f, 0f), Size(box, box), CornerRadius(10f))
                    drawRoundRect(AccentCyan.copy(alpha = 0.35f), Offset(box + gap, 0f), Size(box, box), CornerRadius(10f))
                    drawRoundRect(AccentAmber.copy(alpha = 0.35f), Offset(0f, box + gap), Size(box, box), CornerRadius(10f))
                    drawRoundRect(AccentViolet, Offset(box + gap, box + gap), Size(box, box), CornerRadius(10f))
                }
                GameModeId.DUEL -> {
                    drawRoundRect(AccentCoral, Offset(0f, h * 0.22f), Size(w * 0.4f, h * 0.56f), CornerRadius(14f))
                    drawRoundRect(AccentCyan, Offset(w * 0.6f, h * 0.22f), Size(w * 0.4f, h * 0.56f), CornerRadius(14f))
                    drawLine(
                        color = AccentAmber,
                        start = Offset(w * 0.5f, h * 0.1f),
                        end = Offset(w * 0.5f, h * 0.9f),
                        strokeWidth = 6f,
                        cap = StrokeCap.Round
                    )
                }
                else -> {
                    drawCircle(accent, radius = w * 0.28f)
                }
            }
        }
    }
}

fun modeAccentColor(mode: GameModeId): Color = when (mode) {
    GameModeId.RUSH -> AccentCoral
    GameModeId.HOLD -> AccentMint
    GameModeId.ECHO -> AccentViolet
    GameModeId.DUEL -> AccentAmber
    else -> AccentCyan
}

@Composable
fun StatusPill(
    label: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(accent.copy(alpha = 0.16f))
            .border(1.dp, accent.copy(alpha = 0.45f), CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(accent)
        )
        Text(
            text = label,
            color = accent,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold
        )
    }
}
