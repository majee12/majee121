package com.example.imgmounter

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas

// The "genie" minimize of the macOS Dock: a picture of the window is bent into a funnel that ends at the
// bubble, then pulled down it. Running the progress backwards opens the window again.

private const val COLS = 16
private const val ROWS = 48

private fun smooth(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

/** Mesh points, as x,y pairs row by row, for a [width] by [height] window on its way to [to]. 0 = open, 1 = docked. */
fun genieMesh(width: Float, height: Float, to: Rect, progress: Float, out: FloatArray) {
    // A bubble dragged to the upper half is a funnel pointing up: work upside down and flip the result.
    val up = to.center.y < height / 2
    val top = if (up) height - to.bottom else to.top
    val bottom = if (up) height - to.top else to.bottom
    val bend = smooth(progress / 0.45f)             // first the sides curve in,
    val slide = smooth((progress - 0.25f) / 0.75f)  // then the window runs down the funnel
    val head = mix(0f, top, slide)
    val foot = mix(height, bottom, bend)
    var i = 0
    for (row in 0..ROWS) {
        val v = row / ROWS.toFloat()
        // Rows are counted from the end that leads into the funnel's neck.
        val y = mix(head, foot, if (up) 1 - v else v)
        val neck = smooth(y / top.coerceAtLeast(1f)) * bend
        val left = mix(0f, to.left, neck)
        val right = mix(width, to.right, neck)
        for (col in 0..COLS) {
            out[i++] = mix(left, right, col / COLS.toFloat())
            out[i++] = if (up) height - y else y
        }
    }
}

/** Draws [shot] part of the way into [to]. [progress] is read while drawing, so a frame costs no recomposition. */
@Composable
fun GenieFlight(shot: ImageBitmap, to: Rect, progress: () -> Float) {
    val mesh = remember { FloatArray((COLS + 1) * (ROWS + 1) * 2) }
    val paint = remember { android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG) }
    Canvas(Modifier.fillMaxSize()) {
        val p = progress()
        genieMesh(size.width, size.height, to, p, mesh)
        paint.alpha = (255 * (1f - smooth((p - 0.85f) / 0.15f))).toInt()
        drawIntoCanvas { it.nativeCanvas.drawBitmapMesh(shot.asAndroidBitmap(), COLS, ROWS, mesh, 0, null, 0, paint) }
    }
}
