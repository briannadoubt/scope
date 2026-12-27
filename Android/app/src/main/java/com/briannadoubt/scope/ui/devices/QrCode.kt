package com.briannadoubt.scope.ui.devices

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.ByteMatrix
import com.google.zxing.qrcode.encoder.Encoder
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * The dots of a QR code. A third of it can be covered or dirty and it still scans, which
 * leaves room for the logo.
 */
class QrCode(text: String) {
    private val dots: ByteMatrix = Encoder.encode(text, ErrorCorrectionLevel.H).matrix
    val size: Int = dots.width

    fun isDark(x: Int, y: Int) = dots.get(x, y) == 1.toByte()

    /** The three big squares scanners look for first. */
    val corners = listOf(0 to 0, size - 7 to 0, 0 to size - 7)

    fun isInCorner(x: Int, y: Int) = corners.any { (left, top) -> x - left in 0..6 && y - top in 0..6 }

    companion object {
        /** What a picture says, or null if there is no QR code in it. */
        fun read(picture: LuminanceSource): String? = try {
            val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true)
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(picture)), hints).text
        } catch (_: ReaderException) {
            null
        }
    }
}

private val ink = Color(0.09f, 0.10f, 0.24f)
private val accent = Color(0.23f, 0.25f, 0.78f)

/**
 * A friendly QR code: round dots, soft corners and Scope's logo. It is always dark on white,
 * because many scanners don't read light codes on dark. [leaving], from 0 to 1, lets the
 * dots fly off when a device joins.
 */
@Composable
fun QrCodeView(code: QrCode, modifier: Modifier = Modifier, leaving: () -> Float = { 0f }) {
    val label = Modifier.semantics {
        contentDescription = "QR code for your other device"
        role = Role.Image
    }
    Canvas(modifier.then(label).aspectRatio(1f).background(Color.White, RoundedCornerShape(32.dp)).padding(20.dp)) { drawCode(code, leaving()) }
}

internal fun DrawScope.drawCode(code: QrCode, leaving: Float = 0f) {
    val dot = size.minDimension / code.size
    val middle = code.size / 2f
    for (y in 0 until code.size) for (x in 0 until code.size) {
        if (!code.isDark(x, y) || code.isInCorner(x, y)) continue
        val dx = x + 0.5f - middle
        val dy = y + 0.5f - middle
        // The logo's place, small enough for the rest to make up for it.
        if (max(abs(dx), abs(dy)) < code.size * 0.11f) continue
        val gone = (leaving * 2 - hypot(dx, dy) / middle * 0.7f).coerceIn(0f, 1f)
        val push = 1 + gone * 0.5f
        drawCircle(ink, dot * 0.46f * (1 - gone), Offset((middle + dx * push) * dot, (middle + dy * push) * dot))
    }
    val alpha = 1 - leaving
    for ((left, top) in code.corners) {
        fun corner(inset: Float) = Offset((left + inset) * dot, (top + inset) * dot)
        drawRoundRect(ink, corner(0.5f), Size(6 * dot, 6 * dot), CornerRadius(1.8f * dot), Stroke(dot), alpha)
        drawRoundRect(accent, corner(2f), Size(3 * dot, 3 * dot), CornerRadius(dot), alpha = alpha)
    }
    drawLogo(Offset(middle * dot, middle * dot), code.size * 0.18f * dot, alpha)
}

/** Three layers, one above the other. */
private fun DrawScope.drawLogo(center: Offset, width: Float, alpha: Float) {
    val half = width / 2
    val rise = width * 0.26f
    val step = width * 0.2f
    val line = Stroke(width * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val top = center.y - step
    val sheet = Path().apply {
        moveTo(center.x - half, top)
        lineTo(center.x, top - rise)
        lineTo(center.x + half, top)
        lineTo(center.x, top + rise)
        close()
    }
    drawPath(sheet, accent, alpha)
    drawPath(sheet, accent, alpha, line)
    for (below in 1..2) {
        val y = top + step * below * 1.1f
        val edge = Path().apply {
            moveTo(center.x - half, y)
            lineTo(center.x, y + rise)
            lineTo(center.x + half, y)
        }
        drawPath(edge, accent, alpha, line)
    }
}
