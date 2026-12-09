package vn.anbioscan.scanner

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class Point2f(val x: Float, val y: Float)

data class DetectedCard(
    val id: Int,
    val answer: String,
    val corners: List<Point2f>,
    val contrast: Int,
    val dist: Int
)

class ArUcoDetector {
    private data class LookupEntry(val id: Int, val rot: Int, val answer: String)

    private val ansByRot = arrayOf("A", "B", "C", "D")
    private val lookup5 = HashMap<Int, LookupEntry>(4096)
    private val lookup4 = HashMap<Int, LookupEntry>(256)

    // Reusable work buffers to avoid per-frame GC stalls
    private var integBuf = IntArray(0)
    private var binBuf = ByteArray(0)
    private var visitedBuf = ByteArray(0)
    private var stackBuf = IntArray(0)

    init {
        MarkerDictionaries.CODES_999.forEachIndexed { idx, baseCode ->
            val id = idx + 1
            var g = codeToGrid(baseCode, 5)
            for (rot in 0 until 4) {
                lookup5[gridToCode(g)] = LookupEntry(id, rot, ansByRot[rot])
                g = rotCCW(g, 5)
            }
        }
        MarkerDictionaries.CODES_60.forEachIndexed { idx, baseCode ->
            val id = idx + 1
            var g = codeToGrid(baseCode, 4)
            for (rot in 0 until 4) {
                lookup4[gridToCode(g)] = LookupEntry(id, rot, ansByRot[rot])
                g = rotCCW(g, 4)
            }
        }
    }

    private fun ensureBuffers(w: Int, h: Int) {
        val pixels = w * h
        val integSize = (w + 1) * (h + 1)
        if (integBuf.size < integSize) integBuf = IntArray(integSize)
        if (binBuf.size < pixels) binBuf = ByteArray(pixels)
        if (visitedBuf.size < pixels) visitedBuf = ByteArray(pixels)
        if (stackBuf.size < pixels) stackBuf = IntArray(pixels)
    }

    private fun codeToGrid(code: Int, n: Int): IntArray {
        val total = n * n
        return IntArray(total) { i -> (code ushr (total - 1 - i)) and 1 }
    }

    private fun gridToCode(g: IntArray): Int {
        var v = 0
        for (bit in g) v = (v shl 1) or bit
        return v
    }

    private fun rotCCW(g: IntArray, n: Int): IntArray {
        val out = IntArray(n * n)
        for (r in 0 until n) {
            for (c in 0 until n) {
                out[r * n + c] = g[c * n + (n - 1 - r)]
            }
        }
        return out
    }

    private fun computeHomography(quad: List<Point2f>): DoubleArray? {
        val src = arrayOf(
            doubleArrayOf(0.0, 0.0),
            doubleArrayOf(1.0, 0.0),
            doubleArrayOf(1.0, 1.0),
            doubleArrayOf(0.0, 1.0)
        )
        val a = Array(8) { DoubleArray(8) }
        val b = DoubleArray(8)
        for (i in 0 until 4) {
            val u = src[i][0]
            val v = src[i][1]
            val x = quad[i].x.toDouble()
            val y = quad[i].y.toDouble()
            val r1 = i * 2
            val r2 = r1 + 1
            a[r1] = doubleArrayOf(u, v, 1.0, 0.0, 0.0, 0.0, -u * x, -v * x)
            b[r1] = x
            a[r2] = doubleArrayOf(0.0, 0.0, 0.0, u, v, 1.0, -u * y, -v * y)
            b[r2] = y
        }
        for (col in 0 until 8) {
            var pivot = col
            for (r in col + 1 until 8) {
                if (abs(a[r][col]) > abs(a[pivot][col])) pivot = r
            }
            if (abs(a[pivot][col]) < 1e-9) return null
            val tmpRow = a[col]; a[col] = a[pivot]; a[pivot] = tmpRow
            val tmpB = b[col]; b[col] = b[pivot]; b[pivot] = tmpB
            val div = a[col][col]
            for (j in col until 8) a[col][j] /= div
            b[col] /= div
            for (r in 0 until 8) {
                if (r == col) continue
                val f = a[r][col]
                for (j in col until 8) a[r][j] -= f * a[col][j]
                b[r] -= f * b[col]
            }
        }
        return doubleArrayOf(b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], 1.0)
    }

    private val qzCoords = arrayOf(
        doubleArrayOf(0.2, -0.10), doubleArrayOf(0.5, -0.10), doubleArrayOf(0.8, -0.10),
        doubleArrayOf(0.2, 1.10),  doubleArrayOf(0.5, 1.10),  doubleArrayOf(0.8, 1.10),
        doubleArrayOf(-0.10, 0.2), doubleArrayOf(-0.10, 0.5), doubleArrayOf(-0.10, 0.8),
        doubleArrayOf(1.10, 0.2),  doubleArrayOf(1.10, 0.5),  doubleArrayOf(1.10, 0.8)
    )

    /**
     * Fast hybrid detector:
     * - Runs adaptive threshold + blob finding on 2x downscaled upright image (small, sw x sh)
     * - Samples sharp 7x7 / 6x6 cells directly from full-res raw sensor buffer (rawY, rawW x rawH)
     */
    fun detectHybrid(
        small: ByteArray,
        sw: Int,
        sh: Int,
        rawY: ByteArray,
        rawW: Int,
        rawH: Int,
        rotDeg: Int,
        scale: Int = 2,
        adaptiveBias: Int = 7
    ): List<DetectedCard> {
        ensureBuffers(sw, sh)
        val iw = sw + 1
        val integ = integBuf
        val bin = binBuf
        val visited = visitedBuf
        val stack = stackBuf
        val totalPixels = sw * sh

        // Clear top row of integral image
        for (x in 0..sw) integ[x] = 0
        for (y in 0 until sh) {
            var rowSum = 0
            val yOff = y * sw
            val iOff = (y + 1) * iw
            val pOff = y * iw
            integ[iOff] = 0
            for (x in 0 until sw) {
                rowSum += (small[yOff + x].toInt() and 0xFF)
                integ[iOff + x + 1] = integ[pOff + x + 1] + rowSum
            }
        }

        // Large adaptive window so close-up cards with thick borders never hollow out
        val rad = max(12, min(48, min(sw, sh) / 7))
        for (y in 0 until sh) {
            val y1 = max(0, y - rad)
            val y2 = min(sh - 1, y + rad)
            val r1 = y1 * iw
            val r2 = (y2 + 1) * iw
            val yOff = y * sw
            for (x in 0 until sw) {
                val x1 = max(0, x - rad)
                val x2 = min(sw - 1, x + rad)
                val area = (x2 - x1 + 1) * (y2 - y1 + 1)
                val sum = integ[r2 + x2 + 1] - integ[r1 + x2 + 1] - integ[r2 + x1] + integ[r1 + x1]
                val pix = small[yOff + x].toInt() and 0xFF
                bin[yOff + x] = if (pix * area < sum - adaptiveBias * area) 1 else 0
                visited[yOff + x] = 0
            }
        }

        val minSide = max(10, (min(sw, sh) * 0.028).toInt())
        val maxSide = (min(sw, sh) * 0.94).toInt()
        val results = ArrayList<DetectedCard>()
        val seenIds = HashSet<Int>()

        for (y in 1 until sh - 1 step 2) {
            for (x in 1 until sw - 1 step 2) {
                val start = y * sw + x
                if (bin[start].toInt() == 0 || visited[start].toInt() != 0) continue

                var sp = 0
                stack[sp++] = start
                visited[start] = 1
                var minX = x; var maxX = x; var minY = y; var maxY = y
                var count = 0
                val borderPts = ArrayList<Point2f>(128)

                while (sp > 0) {
                    val idx = stack[--sp]
                    val cy = idx / sw
                    val cx = idx - cy * sw
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    var isEdge = false
                    if (cx > 0) {
                        val n = idx - 1
                        if (bin[n].toInt() != 0) {
                            if (visited[n].toInt() == 0) { visited[n] = 1; stack[sp++] = n }
                        } else isEdge = true
                    }
                    if (cx < sw - 1) {
                        val n = idx + 1
                        if (bin[n].toInt() != 0) {
                            if (visited[n].toInt() == 0) { visited[n] = 1; stack[sp++] = n }
                        } else isEdge = true
                    }
                    if (cy > 0) {
                        val n = idx - sw
                        if (bin[n].toInt() != 0) {
                            if (visited[n].toInt() == 0) { visited[n] = 1; stack[sp++] = n }
                        } else isEdge = true
                    }
                    if (cy < sh - 1) {
                        val n = idx + sw
                        if (bin[n].toInt() != 0) {
                            if (visited[n].toInt() == 0) { visited[n] = 1; stack[sp++] = n }
                        } else isEdge = true
                    }
                    if (isEdge && (count and 1) == 0) {
                        borderPts.add(Point2f(cx.toFloat(), cy.toFloat()))
                    }
                }

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < minSide || bh < minSide || bw > maxSide || bh > maxSide) continue
                val ratio = bw.toFloat() / bh.toFloat()
                if (ratio < 0.45f || ratio > 2.2f) continue
                if (count < bw * bh * 0.12f || borderPts.size < 12) continue

                var tl: Point2f? = null; var tr: Point2f? = null
                var br: Point2f? = null; var bl: Point2f? = null
                var minSum = Float.MAX_VALUE; var maxSum = -Float.MAX_VALUE
                var minDiff = Float.MAX_VALUE; var maxDiff = -Float.MAX_VALUE
                for (pt in borderPts) {
                    val s = pt.x + pt.y
                    val d = pt.x - pt.y
                    if (s < minSum) { minSum = s; tl = pt }
                    if (s > maxSum) { maxSum = s; br = pt }
                    if (d > maxDiff) { maxDiff = d; tr = pt }
                    if (d < minDiff) { minDiff = d; bl = pt }
                }
                if (tl == null || tr == null || br == null || bl == null) continue
                val quad = listOf(tl, tr, br, bl)
                val H = computeHomography(quad) ?: continue

                fun sampleFullRes(u: Double, v: Double): Double {
                    val hw = H[6] * u + H[7] * v + H[8]
                    val ox = ((H[0] * u + H[1] * v + H[2]) / hw * scale).roundToInt()
                    val oy = ((H[3] * u + H[4] * v + H[5]) / hw * scale).roundToInt()
                    val rx: Int
                    val ry: Int
                    when (rotDeg) {
                        90 -> { rx = oy; ry = rawH - 1 - ox }
                        180 -> { rx = rawW - 1 - ox; ry = rawH - 1 - oy }
                        270 -> { rx = rawW - 1 - oy; ry = ox }
                        else -> { rx = ox; ry = oy }
                    }
                    if (rx < 1 || rx >= rawW - 1 || ry < 1 || ry >= rawH - 1) return -1.0
                    var s = 0
                    for (dy in -1..1) {
                        val rowOff = (ry + dy) * rawW
                        s += (rawY[rowOff + rx - 1].toInt() and 0xFF) +
                             (rawY[rowOff + rx].toInt() and 0xFF) +
                             (rawY[rowOff + rx + 1].toInt() and 0xFF)
                    }
                    return s / 9.0
                }

                fun tryGrid(
                    gridN: Int,
                    map: HashMap<Int, LookupEntry>,
                    minW: Int,
                    maxW: Int,
                    allow1Bit: Boolean,
                    borderTolerance: Int
                ): DetectedCard? {
                    val cells = DoubleArray(gridN * gridN)
                    var minV = 255.0; var maxV = 0.0
                    for (r in 0 until gridN) {
                        for (c in 0 until gridN) {
                            val v = sampleFullRes((c + 0.5) / gridN, (r + 0.5) / gridN)
                            if (v < 0) return null
                            cells[r * gridN + c] = v
                            if (v < minV) minV = v
                            if (v > maxV) maxV = v
                        }
                    }
                    val contrast = maxV - minV
                    if (contrast < 26.0) return null
                    val thresh = (minV + maxV) * 0.5

                    val expBorder = gridN * 4 - 4
                    var borderSum = 0.0; var borderBlack = 0
                    for (r in 0 until gridN) {
                        for (c in 0 until gridN) {
                            if (r == 0 || r == gridN - 1 || c == 0 || c == gridN - 1) {
                                val v = cells[r * gridN + c]
                                borderSum += v
                                if (v < thresh) borderBlack++
                            }
                        }
                    }
                    if (borderBlack < expBorder - borderTolerance) return null
                    val borderMean = borderSum / expBorder

                    var qzWhite = 0; var qzSum = 0.0; var qzValid = 0
                    for (qc in qzCoords) {
                        val v = sampleFullRes(qc[0], qc[1])
                        if (v >= 0) {
                            qzValid++
                            qzSum += v
                            if (v > thresh) qzWhite++
                        }
                    }
                    if (qzValid < 8 || qzWhite < qzValid - 3) return null
                    if ((qzSum / qzValid) - borderMean < 22.0) return null

                    var bits = 0; var ambiguous = 0; var whiteInner = 0
                    val marginBand = contrast * 0.10
                    for (r in 1..gridN - 2) {
                        for (c in 1..gridN - 2) {
                            val v = cells[r * gridN + c]
                            if (abs(v - thresh) < marginBand) ambiguous++
                            val isW = if (v >= thresh) 1 else 0
                            whiteInner += isW
                            bits = (bits shl 1) or isW
                        }
                    }
                    if (ambiguous > 4 || whiteInner < minW - 1 || whiteInner > maxW + 1) return null

                    var hit = map[bits]
                    var dist = 0
                    if (hit == null && allow1Bit) {
                        val totalBits = (gridN - 2) * (gridN - 2)
                        for (b in 0 until totalBits) {
                            val cand = map[bits xor (1 shl b)]
                            if (cand != null) {
                                hit = cand
                                dist = 1
                                break
                            }
                        }
                    }
                    if (hit == null) return null
                    return DetectedCard(hit.id, hit.answer, quad, contrast.toInt(), dist)
                }

                val matched = tryGrid(7, lookup5, 9, 16, true, 1) ?: tryGrid(6, lookup4, 5, 11, false, 0)
                if (matched != null && seenIds.add(matched.id)) {
                    results.add(matched)
                }
            }
        }
        return results
    }
}
