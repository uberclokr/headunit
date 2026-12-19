package com.xterra.helm.cameras

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import com.xterra.helm.system.HelmSettings

/**
 * Static backup-guide overlay for the rear camera. Everything is expressed as
 * a FRACTION of the drawing surface, and the low-latency pipeline stretches
 * the video to fill its surface — so the guides deform exactly the way the
 * image does between half-pane, full-pane and the reverse overlay. Geometry
 * (widths, reach, offset, curvature) comes from settings; curvature bows the
 * rails outward to follow the Viofo's wide-angle distortion. No steering
 * input on this truck, so the guides are fixed, not trajectory-predicting.
 */
@Composable
fun RearGuideOverlay(
    s: HelmSettings,
    mirror: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // Mirrored video flips left/right under the (unmirrored) overlay, so
        // a lateral offset must flip with it to stay over the same ground.
        val off = (if (mirror) -s.revGuideOffsetPct else s.revGuideOffsetPct) / 100f
        val cx = w * (0.5f + off)
        val yBot = h * 0.97f
        val yTop = yBot - h * (s.revGuideHeightPct / 100f)
        val halfBot = w * s.revGuideBottomPct / 200f
        val halfTop = w * s.revGuideTopPct / 200f
        // Peak sideways bow of a rail, at mid-height (t·(1−t) profile).
        val bowPx = w * s.revGuideCurvePct / 100f * 0.35f

        // t: 0 = bumper, 1 = far end of the guide.
        fun railX(t: Float, side: Int): Float {
            val half = halfBot + (halfTop - halfBot) * t
            return cx + side * (half + bowPx * 4f * t * (1f - t))
        }
        fun railY(t: Float) = yBot + (yTop - yBot) * t

        val lw = (w * 0.008f).coerceIn(3f, 12f)
        val shadow = Color.Black.copy(alpha = 0.55f)
        fun strokePath(p: Path, c: Color) {
            drawPath(p, shadow, style = Stroke(lw + 4f, cap = StrokeCap.Round))
            drawPath(p, c, style = Stroke(lw, cap = StrokeCap.Round))
        }
        fun strokeLine(a: Offset, b: Offset, c: Color) {
            drawLine(shadow, a, b, strokeWidth = lw + 4f, cap = StrokeCap.Round)
            drawLine(c, a, b, strokeWidth = lw, cap = StrokeCap.Round)
        }

        fun rails(t0: Float, t1: Float, c: Color) {
            for (side in intArrayOf(-1, 1)) {
                val p = Path()
                val n = 16
                for (i in 0..n) {
                    val t = t0 + (t1 - t0) * i / n
                    val x = railX(t, side)
                    val y = railY(t)
                    if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                }
                strokePath(p, c)
            }
        }
        // Inward tick on each rail — the distance-band boundary marks.
        fun ticks(t: Float, c: Color) {
            val len = w * 0.045f
            val y = railY(t)
            for (side in intArrayOf(-1, 1)) {
                val x = railX(t, side)
                strokeLine(Offset(x, y), Offset(x - side * len, y), c)
            }
        }

        val near = Color(0xFFFF4545)   // standard automotive bands, not UI accents
        val mid = Color(0xFFFFB454)
        val far = Color(0xFF35D06A)

        // Bumper bar, then the three bands near → far.
        strokeLine(Offset(railX(0f, -1), railY(0f)), Offset(railX(0f, 1), railY(0f)), near)
        rails(0f, 0.40f, near)
        rails(0.40f, 0.75f, mid)
        rails(0.75f, 1f, far)
        ticks(0.40f, mid)
        ticks(0.75f, far)
        ticks(1f, far)
    }
}
