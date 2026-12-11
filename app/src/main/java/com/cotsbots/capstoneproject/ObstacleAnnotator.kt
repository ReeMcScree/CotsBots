package com.cotsbots.capstoneproject

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc

/**
 * Runs OpenCV on a camera frame:
 *  - edge detection + three proximity zones (FAR / MID / CLOSE)
 *  - finds obstacle blobs and outlines the big ones in RED
 *  - reports whether the CLOSE zone is dense enough to be a danger
 *
 * The annotated bitmap is shown live on screen AND sent to the LLM.
 */
class ObstacleAnnotator {

    data class Result(
        val annotated: Bitmap,   // frame with zones + red obstacle boxes
        val farEdges: Int,
        val midEdges: Int,
        val closeEdges: Int,
        val obstacleCount: Int,  // number of red obstacle boxes drawn
        val danger: Boolean,     // CLOSE zone too dense -> immediate stop
        // Left/Center/Right edge density. A doorway/opening is the column with
        // the FEWEST edges (open space), so these let the LLM steer toward gaps.
        val leftEdges: Int = 0,
        val centerEdges: Int = 0,
        val rightEdges: Int = 0,
        val openingSide: String = "CENTER"  // which column is most open
    )

    /** Danger threshold on the (smoothed) CLOSE-zone edge count.
     *  NOTE: scaled for the 480x360 processing size below. If you change PROC_W/H,
     *  retune this (fewer pixels = lower counts). */
    var dangerThreshold = 40000

    /** Minimum contour area (pixels) to be drawn as an obstacle box.
     *  Also scaled for the smaller processing frame. */
    var minObstacleArea = 2000.0

    /** Rotation applied to every frame before processing. 0/90/180/270.
     *  Portrait usually needs 90; LANDSCAPE usually needs 0.
     *  If the preview looks sideways/upside-down, try the other values. */
    var rotateDegrees = 90

    companion object {
        // Frame is downscaled to this size (with OpenCV) before processing, so edge
        // detection / contours run faster. Smaller = faster but coarser detection.
        private const val PROC_W = 480.0
        private const val PROC_H = 360.0
    }

    // ── Frame smoothing: average the last N readings so one noisy frame
    //    can't swing the navigation. Bigger N = smoother but slower to react. ──
    private val smoothWindow = 5
    private val farHist = ArrayDeque<Int>()
    private val midHist = ArrayDeque<Int>()
    private val closeHist = ArrayDeque<Int>()
    private val leftHist = ArrayDeque<Int>()
    private val centerHist = ArrayDeque<Int>()
    private val rightHist = ArrayDeque<Int>()

    private fun smooth(hist: ArrayDeque<Int>, value: Int): Int {
        hist.addLast(value)
        if (hist.size > smoothWindow) hist.removeFirst()
        // copy to a plain list before averaging so iteration can't collide
        // with another thread modifying the deque.
        return hist.toList().average().toInt()
    }

    // process() can be called from the camera thread AND the nav loop at the
    // same time; both touch the shared history deques. @Synchronized serializes
    // them so they can't corrupt each other (was crashing with
    // ConcurrentModificationException).
    @Synchronized
    fun process(input: Bitmap): Result {
        val rgba = Mat()
        Utils.bitmapToMat(input, rgba)

        // Rotate the frame upright using OpenCV (reliable across devices).
        when (rotateDegrees) {
            90 -> Core.rotate(rgba, rgba, Core.ROTATE_90_CLOCKWISE)
            180 -> Core.rotate(rgba, rgba, Core.ROTATE_180)
            270 -> Core.rotate(rgba, rgba, Core.ROTATE_90_COUNTERCLOCKWISE)
        }

        // Downscale with OpenCV before processing — smaller frame = faster edge
        // detection, contours and smoothing. Everything below (zones, columns, the
        // annotated output) is measured from this Mat, so it all scales with it.
        Imgproc.resize(rgba, rgba, org.opencv.core.Size(PROC_W, PROC_H))

        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        // Stronger blur reduces sensor noise so edge counts are steadier.
        Imgproc.GaussianBlur(gray, gray, org.opencv.core.Size(9.0, 9.0), 0.0)

        val edges = Mat()
        // Higher Canny thresholds: only strong edges count (ignores texture/noise).
        Imgproc.Canny(gray, edges, 100.0, 200.0)

        val h = edges.rows()
        val w = edges.cols()
        val third = h / 3

        val far = edges.submat(0, third, 0, w)
        val mid = edges.submat(third, 2 * third, 0, w)
        val close = edges.submat(2 * third, h, 0, w)
        // Smooth each count over the last few frames to stop erratic swings.
        val farCount = smooth(farHist, Core.countNonZero(far))
        val midCount = smooth(midHist, Core.countNonZero(mid))
        val closeCount = smooth(closeHist, Core.countNonZero(close))

        // ── Left/Center/Right columns: find the most OPEN direction (fewest edges).
        //    A doorway is an opening — a column of low edge density. We look at the
        //    upper 2/3 of the frame (ignore the floor right in front) for this.
        val thirdW = w / 3
        val lookH = 2 * third   // upper two-thirds (far + mid), where a doorway shows
        val leftCol   = edges.submat(0, lookH, 0, thirdW)
        val centerCol = edges.submat(0, lookH, thirdW, 2 * thirdW)
        val rightCol  = edges.submat(0, lookH, 2 * thirdW, w)
        val leftCount   = smooth(leftHist, Core.countNonZero(leftCol))
        val centerCount = smooth(centerHist, Core.countNonZero(centerCol))
        val rightCount  = smooth(rightHist, Core.countNonZero(rightCol))
        // The opening is the column with the FEWEST edges (most open space).
        val openingSide = when (minOf(leftCount, centerCount, rightCount)) {
            leftCount -> "LEFT"
            rightCount -> "RIGHT"
            else -> "CENTER"
        }
        leftCol.release(); centerCol.release(); rightCol.release()

        // ── Obstacle blobs: dilate edges, find contours, outline big ones in red ──
        val dilated = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, org.opencv.core.Size(9.0, 9.0))
        Imgproc.dilate(edges, dilated, kernel)
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(
            dilated, contours, Mat(),
            Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
        )
        val red = Scalar(255.0, 0.0, 0.0, 255.0)
        var obstacleCount = 0
        for (c in contours) {
            val pts = c.toArray()
            if (pts.isEmpty()) continue
            // pure-Java bounding box + area (works across OpenCV versions)
            var minX = Double.MAX_VALUE; var minY = Double.MAX_VALUE
            var maxX = -Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
            for (p in pts) {
                if (p.x < minX) minX = p.x; if (p.y < minY) minY = p.y
                if (p.x > maxX) maxX = p.x; if (p.y > maxY) maxY = p.y
            }
            val area = (maxX - minX) * (maxY - minY)
            if (area >= minObstacleArea) {
                Imgproc.rectangle(rgba, Point(minX, minY), Point(maxX, maxY), red, 3)
                obstacleCount++
            }
        }

        // ── Zone lines + labels ──
        val green = Scalar(0.0, 255.0, 0.0, 255.0)
        val yellow = Scalar(255.0, 255.0, 0.0, 255.0)
        Imgproc.line(rgba, Point(0.0, third.toDouble()), Point(w.toDouble(), third.toDouble()), green, 3)
        Imgproc.line(rgba, Point(0.0, (2 * third).toDouble()), Point(w.toDouble(), (2 * third).toDouble()), yellow, 3)
        Imgproc.putText(rgba, "FAR $farCount", Point(10.0, 30.0), Imgproc.FONT_HERSHEY_SIMPLEX, 0.8, green, 2)
        Imgproc.putText(rgba, "MID $midCount", Point(10.0, (third + 30).toDouble()), Imgproc.FONT_HERSHEY_SIMPLEX, 0.8, yellow, 2)
        Imgproc.putText(rgba, "CLOSE $closeCount", Point(10.0, (2 * third + 30).toDouble()), Imgproc.FONT_HERSHEY_SIMPLEX, 0.8, red, 2)

        // ── Vertical column dividers + the detected OPENING (cyan highlight) ──
        val cyan = Scalar(0.0, 255.0, 255.0, 255.0)
        Imgproc.line(rgba, Point(thirdW.toDouble(), 0.0), Point(thirdW.toDouble(), lookH.toDouble()), cyan, 2)
        Imgproc.line(rgba, Point((2 * thirdW).toDouble(), 0.0), Point((2 * thirdW).toDouble(), lookH.toDouble()), cyan, 2)
        // Highlight the open column so you can SEE where the robot thinks the gap is.
        val openX = when (openingSide) {
            "LEFT" -> 0; "RIGHT" -> 2 * thirdW; else -> thirdW
        }
        Imgproc.rectangle(rgba, Point(openX.toDouble(), 0.0),
            Point((openX + thirdW).toDouble(), lookH.toDouble()), cyan, 4)
        Imgproc.putText(rgba, "OPEN: $openingSide", Point(10.0, 60.0),
            Imgproc.FONT_HERSHEY_SIMPLEX, 0.8, cyan, 2)

        val out = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, out)

        val danger = closeCount > dangerThreshold

        far.release(); mid.release(); close.release()
        gray.release(); edges.release(); dilated.release(); rgba.release()

        return Result(out, farCount, midCount, closeCount, obstacleCount, danger,
            leftCount, centerCount, rightCount, openingSide)
    }
}