package com.opensource.svgaplayer.entities

import android.graphics.Path
import com.opensource.svgaplayer.utils.SVGAPoint
import java.util.StringTokenizer

private val VALID_METHODS: Set<String> = setOf("M", "L", "H", "V", "C", "S", "Q", "R", "A", "Z", "m", "l", "h", "v", "c", "s", "q", "r", "a", "z")

class SVGAPathEntity(originValue: String) {

    private val replacedValue: String = if (originValue.contains(",")) originValue.replace(",", " ") else originValue

    private var cachedPath: Path? = null

    fun buildPath(toPath: Path) {
        cachedPath?.let {
            toPath.set(it)
            return
        }
        val cachedPath = Path()
        val segments = StringTokenizer(this.replacedValue, "MLHVCSQRAZmlhvcsqraz", true)
        var currentMethod = ""
        //笔迹位置必须跨参数段跟踪：大写 H/V 以"前一段终点"作为缺省坐标，
        //历史上每段重置为 (0,0)，"M 0 0 H w V h H 0 Z" 这类矩形会被画成退化三角形
        var currentPoint = SVGAPoint(0.0f, 0.0f, 0.0f)
        while (segments.hasMoreTokens()) {
            val segment = segments.nextToken()
            if (segment.isEmpty()) { continue }
            if (VALID_METHODS.contains(segment)) {
                currentMethod = segment
                if (currentMethod == "Z" || currentMethod == "z") { currentPoint = operate(cachedPath, currentMethod, StringTokenizer("", ""), currentPoint) }
            }
            else {
                currentPoint = operate(cachedPath, currentMethod, StringTokenizer(segment, " "), currentPoint)
            }
        }
        this.cachedPath = cachedPath
        toPath.set(cachedPath)
    }

    private fun operate(finalPath: Path, method: String, args: StringTokenizer, lastPoint: SVGAPoint): SVGAPoint {
        var x0 = 0.0f
        var y0 = 0.0f
        var x1 = 0.0f
        var y1 = 0.0f
        var x2 = 0.0f
        var y2 = 0.0f
        try {
            var index = 0
            while (args.hasMoreTokens()) {
                val s = args.nextToken()
                if (s.isEmpty()) {continue}
                if (index == 0) { x0 = s.toFloat() }
                if (index == 1) { y0 = s.toFloat() }
                if (index == 2) { x1 = s.toFloat() }
                if (index == 3) { y1 = s.toFloat() }
                if (index == 4) { x2 = s.toFloat() }
                if (index == 5) { y2 = s.toFloat() }
                index++
            }
        } catch (e: Exception) {}
        var currentPoint = lastPoint
        when (method) {
            "M" -> {
                finalPath.moveTo(x0, y0)
                currentPoint = SVGAPoint(x0, y0, 0.0f)
            }
            "m" -> {
                finalPath.rMoveTo(x0, y0)
                currentPoint = SVGAPoint(currentPoint.x + x0, currentPoint.y + y0, 0.0f)
            }
            "L" -> {
                finalPath.lineTo(x0, y0)
                currentPoint = SVGAPoint(x0, y0, 0.0f)
            }
            "l" -> {
                finalPath.rLineTo(x0, y0)
                currentPoint = SVGAPoint(currentPoint.x + x0, currentPoint.y + y0, 0.0f)
            }
            "C" -> {
                finalPath.cubicTo(x0, y0, x1, y1, x2, y2)
                currentPoint = SVGAPoint(x2, y2, 0.0f)
            }
            "c" -> {
                finalPath.rCubicTo(x0, y0, x1, y1, x2, y2)
                currentPoint = SVGAPoint(currentPoint.x + x2, currentPoint.y + y2, 0.0f)
            }
            "Q" -> {
                finalPath.quadTo(x0, y0, x1, y1)
                currentPoint = SVGAPoint(x1, y1, 0.0f)
            }
            "q" -> {
                finalPath.rQuadTo(x0, y0, x1, y1)
                currentPoint = SVGAPoint(currentPoint.x + x1, currentPoint.y + y1, 0.0f)
            }
            "H" -> {
                finalPath.lineTo(x0, currentPoint.y)
                currentPoint = SVGAPoint(x0, currentPoint.y, 0.0f)
            }
            "h" -> {
                finalPath.rLineTo(x0, 0f)
                currentPoint = SVGAPoint(currentPoint.x + x0, currentPoint.y, 0.0f)
            }
            "V" -> {
                finalPath.lineTo(currentPoint.x, x0)
                currentPoint = SVGAPoint(currentPoint.x, x0, 0.0f)
            }
            "v" -> {
                finalPath.rLineTo(0f, x0)
                currentPoint = SVGAPoint(currentPoint.x, currentPoint.y + x0, 0.0f)
            }
            "Z", "z" -> finalPath.close()
        }
        return currentPoint
    }

}
