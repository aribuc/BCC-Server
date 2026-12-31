package de.bcc.fotos.editor

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * Collage: layouts (cells in 0..1 of the square), the pixel boxes with the white border, and which part of a photo
 * fills a cell (cover, no stretching). Same code as collage.ts on the website.
 */
data class Cell(val x: Double, val y: Double, val w: Double, val h: Double)

/** rows from top to bottom: height to number of equal cells */
private fun rows(vararg spec: Pair<Double, Int>): List<Cell> {
    val out = ArrayList<Cell>()
    var y = 0.0
    for ((h, n) in spec) {
        for (i in 0 until n) out += Cell(i.toDouble() / n, y, 1.0 / n, h)
        y += h
    }
    return out
}
/** columns from left to right */
private fun cols(vararg spec: Pair<Double, Int>) = rows(*spec).map { Cell(it.y, it.x, it.h, it.w) }
private const val T = 1.0 / 3

val COLLAGE_LAYOUTS: Map<Int, List<List<Cell>>> = mapOf(
    2 to listOf(cols(0.5 to 1, 0.5 to 1), rows(0.5 to 1, 0.5 to 1)),
    3 to listOf(listOf(Cell(0.0, 0.0, 0.5, 1.0), Cell(0.5, 0.0, 0.5, 0.5), Cell(0.5, 0.5, 0.5, 0.5)), rows(0.5 to 1, 0.5 to 2)),
    4 to listOf(rows(0.5 to 2, 0.5 to 2), rows(2 * T to 1, T to 3)),
    5 to listOf(rows(0.5 to 2, 0.5 to 3), listOf(Cell(0.0, 0.0, 0.5, 1.0), Cell(0.5, 0.0, 0.25, 0.5), Cell(0.75, 0.0, 0.25, 0.5),
        Cell(0.5, 0.5, 0.25, 0.5), Cell(0.75, 0.5, 0.25, 0.5))),
    6 to listOf(rows(0.5 to 3, 0.5 to 3), rows(T to 2, T to 2, T to 2)),
    7 to listOf(rows(T to 3, T to 1, T to 3), listOf(Cell(0.0, 0.0, 0.5, 2 * T), Cell(0.5, 0.0, 0.5, T), Cell(0.5, T, 0.5, T)) +
        rows(T to 4).map { Cell(it.x, 2 * T, it.w, it.h) }),
    8 to listOf(rows(0.5 to 4, 0.5 to 4), rows(T to 3, T to 2, T to 3)),
    9 to listOf(rows(T to 3, T to 3, T to 3), rows(T to 4, T to 1, T to 4)),
)

/** Pixel boxes [x, y, w, h] in a size x size square. With border: 1.5 % of the width around and between the cells. */
fun cellRects(layout: List<Cell>, size: Int, border: Boolean): List<IntArray> {
    val b = if (border) size * 0.015 else 0.0
    fun edge(v: Double) = abs(v) < 1e-9 || abs(v - 1) < 1e-9
    return layout.map { c ->
        val x0 = Math.round(c.x * size + (if (edge(c.x)) b else b / 2)).toInt()
        val x1 = Math.round((c.x + c.w) * size - (if (edge(c.x + c.w)) b else b / 2)).toInt()
        val y0 = Math.round(c.y * size + (if (edge(c.y)) b else b / 2)).toInt()
        val y1 = Math.round((c.y + c.h) * size - (if (edge(c.y + c.h)) b else b / 2)).toInt()
        intArrayOf(x0, y0, x1 - x0, y1 - y0)
    }
}

/** Part of the photo [sx, sy, sw, sh] that fills a cellW x cellH cell: same shape as the cell, zoom 1..4, centred on
 *  (cx, cy) in 0..1 of the photo but never past its edge. */
fun cellSource(imgW: Int, imgH: Int, cellW: Double, cellH: Double, zoom: Double, cx: Double, cy: Double): DoubleArray {
    val s = max(cellW / imgW, cellH / imgH) * min(4.0, max(1.0, zoom))
    val sw = min(imgW.toDouble(), cellW / s); val sh = min(imgH.toDouble(), cellH / s)
    fun clamp(v: Double, hi: Double) = min(max(v, 0.0), hi)
    return doubleArrayOf(clamp(cx * imgW - sw / 2, imgW - sw), clamp(cy * imgH - sh / 2, imgH - sh), sw, sh)
}

/** Collage_JJJJMMTT_HHMMSS.jpg (local time) */
fun collageName(now: Date): String = "Collage_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(now) + ".jpg"
