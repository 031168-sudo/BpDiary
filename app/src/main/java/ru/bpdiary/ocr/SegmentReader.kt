package ru.bpdiary.ocr

import android.graphics.Bitmap

/**
 * Распознавание семисегментных цифр по горящим сегментам.
 *
 * Нужно для экранов, которые обычный OCR не читает (ML Kit видит подписи SYS/DIA/PUL,
 * но не сами цифры). Работает по вырезанному экрану: строки подсказывает тот, кто знает
 * позиции подписей ([Hint]).
 *
 * Число отдаётся только если все цифры распознаны уверенно — иначе -1, поле остаётся пустым.
 */
object SegmentReader {
    private val DIGITS = mapOf(
        '0' to "1111110", '1' to "0110000", '2' to "1101101", '3' to "1111001",
        '4' to "0110011", '5' to "1011011", '6' to "1011111", '7' to "1110000",
        '8' to "1111111", '9' to "1111011",
    )

    /** Зоны сегментов в долях от рамки цифры: x0, x1, y0, y1 (a, b, c, d, e, f, g). */
    private val SEG = arrayOf(
        floatArrayOf(0.16f, 0.84f, 0.00f, 0.12f),
        floatArrayOf(0.84f, 1.00f, 0.05f, 0.45f),
        floatArrayOf(0.84f, 1.00f, 0.55f, 0.95f),
        floatArrayOf(0.16f, 0.84f, 0.88f, 1.00f),
        floatArrayOf(0.00f, 0.16f, 0.55f, 0.95f),
        floatArrayOf(0.00f, 0.16f, 0.05f, 0.45f),
        floatArrayOf(0.16f, 0.84f, 0.44f, 0.56f),
    )
    private val SHIFTS = floatArrayOf(-0.05f, 0f, 0.05f)
    private val SLANTS = floatArrayOf(-0.12f, 0f, 0.12f)

    /** Строка экрана: поле (0 верхнее, 1 нижнее, 2 пульс), центр по y, шаг строк и граница подписей. */
    data class Hint(val field: Int, val centerY: Int, val pitch: Int, val maxX: Int)

    /** Что получилось по одной строке — для подсказки и отладки. */
    data class Row(val field: Int, val value: Int, val digits: String, val penalty: Double, val groups: Int)

    fun read(src: Bitmap, hints: List<Hint>): List<Row> {
        val out = ArrayList<Row>()
        if (hints.isEmpty()) return out
        val w = src.width
        val h = src.height
        if (w < 40 || h < 40) return out

        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            gray[i] = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 151 + (c and 0xFF) * 28) shr 8
        }

        // локальное среднее через интегральное изображение
        val stride = w + 1
        val integral = LongArray(stride * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0L
            for (x in 0 until w) {
                rowSum += gray[y * w + x]
                integral[(y + 1) * stride + (x + 1)] = integral[y * stride + (x + 1)] + rowSum
            }
        }
        val radius = (minOf(w, h) / 22).coerceIn(6, 40)
        val bin = BooleanArray(gray.size)
        for (y in 0 until h) {
            val y0 = maxOf(0, y - radius)
            val y1 = minOf(h, y + radius + 1)
            for (x in 0 until w) {
                val x0 = maxOf(0, x - radius)
                val x1 = minOf(w, x + radius + 1)
                val sum = integral[y1 * stride + x1] - integral[y0 * stride + x1] -
                    integral[y1 * stride + x0] + integral[y0 * stride + x0]
                val mean = sum.toFloat() / ((x1 - x0) * (y1 - y0))
                bin[y * w + x] = gray[y * w + x] < mean * 0.92f
            }
        }

        // длинные горизонтальные штрихи (царапина, блик) склеивают цифры — убираем
        val maxRun = (w * 0.5f).toInt()
        for (y in 0 until h) {
            var x = 0
            while (x < w) {
                if (bin[y * w + x]) {
                    val start = x
                    while (x < w && bin[y * w + x]) x++
                    if (x - start > maxRun) for (i in start until x) bin[y * w + i] = false
                } else {
                    x++
                }
            }
        }

        for (hint in hints) {
            val pitch = hint.pitch.coerceAtLeast(24)
            val bandTop = (hint.centerY - pitch * 0.45f).toInt().coerceIn(0, h - 1)
            val bandBottom = (hint.centerY + pitch * 0.45f).toInt().coerceIn(bandTop + 1, h)
            val maxX = hint.maxX.coerceIn(1, w)

            val prof = IntArray(maxX)
            for (x in 0 until maxX) {
                var c = 0
                for (y in bandTop until bandBottom) if (bin[y * w + x]) c++
                prof[x] = c
            }
            val threshold = maxOf(3, ((bandBottom - bandTop) * 0.05f).toInt())
            val groups = ArrayList<IntArray>()
            var x = 0
            while (x < maxX) {
                if (prof[x] > threshold) {
                    val start = x
                    while (x < maxX && prof[x] > threshold) x++
                    if (x - start >= maxOf(6, (pitch * 0.12f).toInt())) {
                        groups.add(intArrayOf(start, x))
                    }
                } else {
                    x++
                }
            }

            // точные рамки цифр + отсев рамки экрана и мелких значков
            val cells = ArrayList<IntArray>()
            for (g in groups) {
                var cy0 = bandBottom
                var cy1 = bandTop
                for (y in bandTop until bandBottom) {
                    var any = false
                    for (xx in g[0] until g[1]) {
                        if (bin[y * w + xx]) {
                            any = true
                            break
                        }
                    }
                    if (any) {
                        if (y < cy0) cy0 = y
                        if (y > cy1) cy1 = y
                    }
                }
                val box = intArrayOf(g[0], cy0, g[1], cy1 + 1)
                val bw = box[2] - box[0]
                val bh = box[3] - box[1]
                if (bh >= pitch * 0.35f && bw >= pitch * 0.12f) cells.add(box)
            }
            if (cells.isEmpty()) {
                out.add(Row(hint.field, -1, "", 9.0, groups.size))
                continue
            }

            val heights = cells.map { it[3] - it[1] }.sorted()
            val median = heights[heights.size / 2]
            val kept = cells.filter { it[3] - it[1] >= median * 0.6f }.sortedBy { it[0] }

            // Цифры могут слипнуться в одну группу (блики, отражения). Если группа
            // заметно шире одной цифры — делим её на 2–3 части по ожидаемой ширине.
            val boxes: List<IntArray> = when {
                kept.size in 2..3 -> kept
                kept.size == 1 -> {
                    val b = kept[0]
                    val bw = b[2] - b[0]
                    val bh = (b[3] - b[1]).coerceAtLeast(1)
                    if (bw / bh.toFloat() > 1.4f) {
                        val k = Math.round(bw / (0.6f * bh)).coerceIn(2, 3)
                        splitBox(b, k, prof)
                    } else {
                        emptyList()
                    }
                }
                else -> emptyList()
            }
            if (boxes.isEmpty()) {
                out.add(Row(hint.field, -1, "", 9.0, groups.size))
                continue
            }

            val digits = StringBuilder()
            var penalty = 0.0
            for (c in boxes) {
                val r = classify(bin, w, c[0], c[1], c[2], c[3])
                digits.append(r.first)
                penalty += r.second
            }
            val avg = penalty / boxes.size
            val value = digits.toString().toIntOrNull()
            val ok = value != null && avg <= 1.6 && when (hint.field) {
                0 -> value in 60..300
                1 -> value in 30..200
                else -> value in 25..250
            }
            out.add(Row(hint.field, if (ok) value!! else -1, digits.toString(), avg, groups.size))
        }
        return out
    }

    private fun splitBox(box: IntArray, k: Int, prof: IntArray): List<IntArray> {
        val out = ArrayList<IntArray>(k)
        val step = (box[2] - box[0]).toFloat() / k
        val bounds = IntArray(k + 1)
        bounds[0] = box[0]
        bounds[k] = box[2]
        for (i in 1 until k) {
            val target = (box[0] + step * i).toInt()
            val span = (step * 0.25f).toInt().coerceAtLeast(2)
            var best = target
            var bestVal = Int.MAX_VALUE
            val from = (target - span).coerceIn(box[0] + 1, box[2] - 1)
            val to = (target + span).coerceIn(from, box[2] - 1)
            for (x in from..to) {
                if (prof[x] < bestVal) {
                    bestVal = prof[x]
                    best = x
                }
            }
            bounds[i] = best
        }
        // если границы не по порядку — делим ровно
        for (i in 1 until k) if (bounds[i] <= bounds[i - 1]) {
            for (j in 1 until k) bounds[j] = (box[0] + step * j).toInt()
            break
        }
        for (i in 0 until k) {
            out.add(intArrayOf(bounds[i], box[1], bounds[i + 1], box[3]))
        }
        return out
    }

    /** Ближайшая цифра и «штраф» (0 — идеальное совпадение). */
    private fun classify(bin: BooleanArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Pair<Char, Double> {
        val gw = x1 - x0
        val gh = y1 - y0
        if (gh <= 0 || gw <= 0) return '?' to 9.0
        // узкая «1» — единственная цифра с такой узкой рамкой
        if (gw / gh.toFloat() < 0.32f) return '1' to 0.2

        val cy = (y0 + y1) / 2f
        val fracs = DoubleArray(7)
        for (i in SEG.indices) {
            var best = 0.0
            for (dx in SHIFTS) {
                for (dy in SHIFTS) {
                    for (slant in SLANTS) {
                        val ax0 = (x0 + (SEG[i][0] + dx) * gw).toInt()
                        val ax1 = (x0 + (SEG[i][1] + dx) * gw).toInt()
                        val ay0 = (y0 + (SEG[i][2] + dy) * gh).toInt()
                        val ay1 = (y0 + (SEG[i][3] + dy) * gh).toInt()
                        val shift = (slant * (((ay0 + ay1) / 2f) - cy)).toInt()
                        val left = (ax0 + shift).coerceIn(0, w - 1)
                        val rightLimit = maxOf(left + 1, minOf(w, x1 + gw / 2))
                        val right = (ax1 + shift).coerceIn(left + 1, rightLimit)
                        val top = ay0.coerceIn(0, bin.size / w - 1)
                        val bottom = ay1.coerceIn(top + 1, bin.size / w)
                        var dark = 0
                        var total = 0
                        for (yy in top until bottom) {
                            for (xx in left until right) {
                                total++
                                if (bin[yy * w + xx]) dark++
                            }
                        }
                        if (total > 0) best = maxOf(best, dark.toDouble() / total)
                    }
                }
            }
            fracs[i] = best
        }

        var bestDigit = '?'
        var bestScore = Double.MAX_VALUE
        for ((d, pattern) in DIGITS) {
            var score = 0.0
            for (i in 0 until 7) {
                val target = if (pattern[i] == '1') 1.0 else 0.0
                score += kotlin.math.abs(fracs[i] - target)
            }
            if (score < bestScore) {
                bestScore = score
                bestDigit = d
            }
        }
        return bestDigit to bestScore
    }
}
