package io.github.kjh8078.voiceoverlay

import kotlin.math.cos
import kotlin.math.sin

/**
 * Which horizontal screen edge the floating button is currently docked near.
 * - [RIGHT]: button sits near the right edge, so the fan opens toward the LEFT.
 * - [LEFT]: button sits near the left edge, so the fan opens toward the RIGHT.
 */
enum class EdgeSide {
    RIGHT,
    LEFT
}

/**
 * Pure radial offset from the floating button center in Android screen coordinates
 * (`+x` = right, `+y` = down).
 */
data class FanPoint(
    val index: Int,
    val offsetX: Float,
    val offsetY: Float,
    val angleDeg: Float
)

/**
 * Pure coordinate calculator for the fan-out (arc) icon layout around the floating button.
 *
 * No Android framework imports are used so the geometry can be unit-verified directly.
 */
object FanLayoutCalculator {

    /**
     * Determines which horizontal edge the anchor is closer to so the fan always
     * expands inward toward the visible center of the screen.
     */
    fun determineEdgeSide(anchorCenterX: Float, screenWidth: Float): EdgeSide {
        return if (anchorCenterX >= screenWidth / 2f) EdgeSide.RIGHT else EdgeSide.LEFT
    }

    /**
     * Computes arc positions for [count] items ordered from top (index 0) to bottom (index count - 1).
     *
     * Screen-space angle convention:
     * - `0°` = right (`+x`), `90°` = down (`+y`), `180°` = left (`-x`), `270° / -90°` = up (`-y`).
     *
     * For [EdgeSide.RIGHT], items sweep across the left-facing arc from `180° + halfSpread` (upper-left)
     * down to `180° - halfSpread` (lower-left).
     * For [EdgeSide.LEFT], items mirror horizontally across the right-facing arc from `-halfSpread`
     * (upper-right) down to `+halfSpread` (lower-right).
     */
    fun calculateFanPoints(
        count: Int,
        radiusPx: Float,
        edgeSide: EdgeSide,
        maxSpreadDeg: Float = 150f
    ): List<FanPoint> {
        if (count <= 0 || radiusPx <= 0f) return emptyList()

        if (count == 1) {
            val singleAngle = if (edgeSide == EdgeSide.RIGHT) 180f else 0f
            return listOf(pointForAngle(0, radiusPx, singleAngle))
        }

        // Scale spread modestly for small counts (2..5) and use full spread for 6..7 icons.
        val effectiveSpread = when {
            count <= 2 -> minOf(60f, maxSpreadDeg)
            count == 3 -> minOf(96f, maxSpreadDeg)
            count == 4 -> minOf(120f, maxSpreadDeg)
            count == 5 -> minOf(136f, maxSpreadDeg)
            count == 6 -> minOf(144f, maxSpreadDeg)
            else -> maxSpreadDeg
        }

        val halfSpread = effectiveSpread / 2f
        val startAngle = if (edgeSide == EdgeSide.RIGHT) 180f + halfSpread else -halfSpread
        val endAngle = if (edgeSide == EdgeSide.RIGHT) 180f - halfSpread else halfSpread
        val step = (endAngle - startAngle) / (count - 1).toFloat()

        return List(count) { index ->
            val angleDeg = startAngle + step * index
            pointForAngle(index, radiusPx, angleDeg)
        }
    }

    /**
     * Clamps the anchor's Y coordinate so a fan of radius [radiusPx] + [itemHalfSizePx] + [marginPx]
     * stays vertically within `[topSafePx, screenHeight - bottomSafePx]`.
     */
    fun clampAnchorY(
        anchorCenterY: Float,
        screenHeight: Float,
        radiusPx: Float,
        itemHalfSizePx: Float,
        topSafePx: Float,
        bottomSafePx: Float
    ): Float {
        val minY = topSafePx + radiusPx + itemHalfSizePx
        val maxY = screenHeight - bottomSafePx - radiusPx - itemHalfSizePx
        return if (minY >= maxY) {
            screenHeight / 2f
        } else {
            anchorCenterY.coerceIn(minY, maxY)
        }
    }

    private fun pointForAngle(index: Int, radiusPx: Float, angleDeg: Float): FanPoint {
        val rad = Math.toRadians(angleDeg.toDouble())
        val x = (cos(rad) * radiusPx).toFloat()
        val y = (sin(rad) * radiusPx).toFloat()
        return FanPoint(
            index = index,
            offsetX = x,
            offsetY = y,
            angleDeg = angleDeg
        )
    }
}
