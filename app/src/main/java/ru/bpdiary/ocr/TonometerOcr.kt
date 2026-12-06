package ru.bpdiary.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs

/** Что удалось прочитать с экрана тонометра. */
data class Reading(
    val systolic: Int? = null,
    val diastolic: Int? = null,
    val pulse: Int? = null,
    val raw: String = "",
) {
    val complete: Boolean get() = systolic != null && diastolic != null && pulse != null
    val isEmpty: Boolean get() = systolic == null && diastolic == null && pulse == null
}

/**
 * Распознавание цифр с фото экрана тонометра. ML Kit работает на телефоне, без интернета.
 *
 * Два прохода:
 *  1. весь снимок — находим подписи SYS/DIA/PUL и числа, разбираем по координатам;
 *  2. если чего-то не хватило — вырезаем область экрана рядом с подписями, увеличиваем,
 *     тянем контраст (тёмный LCD и тонкие семисегментные штрихи) и распознаём ещё раз.
 *
 * Подписи привязываются к числам по высоте, куски цифр склеиваются в строки.
 */
object TonometerOcr {
    private const val MAX_SIDE = 4096
    private const val CROP_WIDTH = 1500f

    private val client: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val NUM = Regex("""(?<!\d)\d{2,3}(?!\d)""")
    private val CLOCK = Regex("""\d{1,2}[:.]\d{2}""")
    private val DATE = Regex("""\d{1,2}\s*[./-]\s*\d{1,2}(?:\s*[./-]\s*\d{2,4})?""")
    private val SLASH = Regex("""(\d{2,3})\s*[/\\]\s*(\d{2,3})""")

    private val SYS_LABELS = listOf("SYS", "SIST", "СИС", "ВЕРХ", "САД")
    private val DIA_LABELS = listOf("DIA", "ДИА", "НИЖ", "ДАД")
    private val PUL_LABELS = listOf("PUL", "ПУЛ", "HR", "ЧСС", "BPM", "УД/МИН", "УДАР")

    /** Частые ошибки OCR на семисегментных цифрах: буква вместо похожей цифры. */
    private val GLYPHS = mapOf(
        'O' to '0', 'o' to '0', 'D' to '0', 'Q' to '0',
        'I' to '1', 'l' to '1', 'i' to '1', '|' to '1',
        'Z' to '2', 'z' to '2',
        'S' to '5', 's' to '5',
        'G' to '6', 'b' to '6',
        'T' to '7',
        'B' to '8',
        'g' to '9', 'q' to '9',
    )

    private class Item(val text: String, val box: Rect) {
        val cy: Int get() = (box.top + box.bottom) / 2
        val h: Int get() = (box.bottom - box.top).coerceAtLeast(1)
        val isLabel: Boolean get() = text.length < 24 && text.any { it.isLetter() }
    }

    private class Num(val digits: String, val box: Rect) {
        val value: Int get() = digits.toIntOrNull() ?: -1
        val cy: Int get() = (box.top + box.bottom) / 2
        val h: Int get() = (box.bottom - box.top).coerceAtLeast(1)
    }

    fun recognize(
        ctx: Context,
        uri: Uri,
        onDone: (Reading) -> Unit,
        onError: (String) -> Unit,
    ) {
        val bitmap = try {
            loadUprightBitmap(ctx, uri)
        } catch (t: Throwable) {
            // в том числе OutOfMemoryError на огромных снимках — тогда старый путь ниже
            null
        }
        val image = try {
            if (bitmap != null) InputImage.fromBitmap(bitmap, 0) else InputImage.fromFilePath(ctx, uri)
        } catch (e: Exception) {
            onError(e.message ?: "не удалось открыть фото")
            return
        }

        client.process(image)
            .addOnSuccessListener { text ->
                val first = parse(text)
                if (first.complete || bitmap == null) {
                    onDone(first)
                } else {
                    secondPass(bitmap, text, first, onDone)
                }
            }
            .addOnFailureListener { e -> onError(e.message ?: "текст не распознан") }
    }

    /**
     * Второй проход по вырезанному экрану: когда снимок тёмный, мелкий или цифры
     * не попали в текст всего кадра. Сначала — как есть, затем (если не хватило) —
     * с усиленным контрастом.
     */
    private fun secondPass(bitmap: Bitmap, text: Text, first: Reading, onDone: (Reading) -> Unit) {
        val items = itemsOf(text)
        val wanted = SYS_LABELS + DIA_LABELS + PUL_LABELS
        // Только подписи величин: «B.Well», кнопка «M», «mmHg» в расчёт не идут,
        // иначе вырезка захватывает весь корпус прибора.
        val labels = items.filter { it.isLabel && wanted.any { w -> it.text.uppercase().contains(w) } }
        if (labels.isEmpty()) {
            onDone(first)
            return
        }

        val top = labels.minOf { it.box.top }
        val bottom = labels.maxOf { it.box.bottom }
        val left = labels.minOf { it.box.left }
        val right = labels.maxOf { it.box.right }

        // Шаг строк по подписям: если SYS не распозналась, вырезка всё равно
        // должна захватить строку выше DIA, иначе верхнее давление теряется.
        val centers = labels.map { it.cy }.distinct().sorted()
        val rowPitch = when {
            centers.size >= 2 -> {
                val gaps = (1 until centers.size).map { centers[it] - centers[it - 1] }.sorted()
                gaps[gaps.size / 2]
            }
            else -> (labels.maxOf { it.h } * 4).coerceAtLeast(60)
        }
        val pad = (rowPitch * 0.75f).toInt().coerceAtLeast(20)

        // Слева от подписей — весь экран: 1.9 шага строки даёт место всем трём цифрам.
        val cropLeft = (left - rowPitch * 1.9f).toInt().coerceAtLeast(0)
        val cropRight = (right + rowPitch * 0.1f).toInt().coerceAtMost(bitmap.width - 1)
        val cropTop = (top - pad).coerceAtLeast(0)
        val cropBottom = (bottom + pad).coerceAtMost(bitmap.height - 1)
        if (cropRight - cropLeft < 80 || cropBottom - cropTop < 80) {
            onDone(first)
            return
        }

        val crop = try {
            Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropRight - cropLeft, cropBottom - cropTop)
        } catch (e: Exception) {
            onDone(first)
            return
        }
        // Полный кадр больше не нужен — освобождаем память до обработки вырезки.
        bitmap.recycle()

        val scale = (CROP_WIDTH / crop.width).coerceIn(1f, 3f)
        val prepared = if (scale > 1.001f) {
            Bitmap.createScaledBitmap(crop, (crop.width * scale).toInt(), (crop.height * scale).toInt(), true)
        } else crop

        // Свой распознаватель семисегментных цифр — по позициям подписей SYS/DIA/PUL.
        val seg = readBySegments(labels, prepared, cropLeft, cropTop, scale, crop.height)
        val segMerged = merge(first, seg.first)
        val withDigits = if (seg.second.isBlank()) segMerged
        else segMerged.copy(raw = segMerged.raw + "\n" + seg.second)
        if (withDigits.complete) {
            prepared.recycle()
            onDone(withDigits)
            return
        }

        client.process(InputImage.fromBitmap(prepared, 0))
            .addOnSuccessListener { text2 ->
                val plain = merge(
                    withDigits,
                    parseItems(labels + itemsOf(text2).map { it.move(cropLeft, cropTop, scale) },
                        withDigits.raw + "\n" + rawOf(text2)),
                )
                if (plain.complete) {
                    onDone(plain)
                    prepared.recycle()
                } else {
                    enhancedPass(prepared, cropLeft, cropTop, scale, labels, plain, onDone)
                }
            }
            .addOnFailureListener { onDone(withDigits) }
    }

    /** Позиции подписей дают строки, по ним сегментный распознаватель читает цифры. */
    private fun readBySegments(
        labels: List<Item>,
        prepared: Bitmap,
        cropLeft: Int,
        cropTop: Int,
        scale: Float,
        cropHeight: Int,
    ): Pair<Reading, String> {
        val byField = labels
            .mapNotNull { l -> fieldOf(l.text).takeIf { it >= 0 }?.let { it to l } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, list) -> list.minByOrNull { it.text.length } ?: list.first() }
        if (byField.isEmpty()) return Reading() to ""

        val centersOriginal = byField.values.map { it.cy }.sorted()
        val pitchOriginal = if (centersOriginal.size >= 2) {
            val gaps = (1 until centersOriginal.size).map { centersOriginal[it] - centersOriginal[it - 1] }.sorted()
            gaps[gaps.size / 2]
        } else {
            0
        }
        val pitch = (if (pitchOriginal > 0) (pitchOriginal * scale).toInt()
        else (cropHeight * scale * 0.30f).toInt()).coerceAtLeast(24)

        // Подсказки для всех трёх строк: если подпись не распозналась, строку
        // достраиваем по шагу — иначе верхнее давление теряется.
        val hints = ArrayList<SegmentReader.Hint>()
        for (field in 0..2) {
            val known = byField[field]
            if (known != null) {
                hints.add(
                    SegmentReader.Hint(
                        field = field,
                        centerY = ((known.cy - cropTop) * scale).toInt(),
                        pitch = pitch,
                        maxX = ((known.box.left - cropLeft) * scale).toInt(),
                    )
                )
                continue
            }
            val ref = byField.minByOrNull { kotlin.math.abs(it.key - field) } ?: continue
            val cyOriginal = if (pitchOriginal > 0) ref.value.cy + (field - ref.key) * pitchOriginal else ref.value.cy
            hints.add(
                SegmentReader.Hint(
                    field = field,
                    centerY = ((cyOriginal - cropTop) * scale).toInt(),
                    pitch = pitch,
                    maxX = ((ref.value.box.left - cropLeft) * scale).toInt(),
                )
            )
        }

        val rows = try {
            SegmentReader.read(prepared, hints)
        } catch (t: Throwable) {
            emptyList<SegmentReader.Row>()
        }
        if (rows.isEmpty()) return Reading() to "сегм: нет данных"

        val values = IntArray(3) { -1 }
        val report = StringBuilder()
        for (row in rows) {
            if (row.value > 0) values[row.field] = row.value
            if (report.isNotEmpty()) report.append(" | ")
            report.append(fieldName(row.field)).append(": ")
            report.append(if (row.value > 0) row.value.toString() else "—")
            report.append(" (")
                .append(row.digits.ifBlank { "?" })
                .append(", ")
                .append(String.format(java.util.Locale.US, "%.1f", row.penalty))
                .append(", ")
                .append(row.groups)
                .append("гр)")
        }
        val reading = Reading(
            systolic = values[0].takeIf { it > 0 },
            diastolic = values[1].takeIf { it > 0 },
            pulse = values[2].takeIf { it > 0 },
        )
        return reading to ("сегм ${prepared.width}x${prepared.height} шаг $pitch: $report")
    }

    private fun fieldName(field: Int) = when (field) {
        0 -> "верх"
        1 -> "низ"
        else -> "пульс"
    }

    private fun fieldOf(text: String): Int {
        val t = text.uppercase()
        return when {
            SYS_LABELS.any { t.contains(it) } -> 0
            DIA_LABELS.any { t.contains(it) } -> 1
            PUL_LABELS.any { t.contains(it) } -> 2
            else -> -1
        }
    }

    private fun enhancedPass(
        src: Bitmap,
        dx: Int,
        dy: Int,
        scale: Float,
        labels: List<Item>,
        base: Reading,
        onDone: (Reading) -> Unit,
    ) {
        // Сначала серый вариант: он выглядит как обычное фото прибора.
        val gray = try {
            enhance(src, binary = false)
        } catch (e: Exception) {
            onDone(base)
            return
        }
        client.process(InputImage.fromBitmap(gray, 0))
            .addOnSuccessListener { text2 ->
                val r = merge(
                    base,
                    parseItems(labels + itemsOf(text2).map { it.move(dx, dy, scale) },
                        base.raw + "\n" + rawOf(text2)),
                )
                gray.recycle()
                if (r.complete) {
                    src.recycle()
                    onDone(r)
                    return@addOnSuccessListener
                }
                // Последняя попытка — чёрно-белая вырезка, как скан.
                val bin = try {
                    enhance(src, binary = true)
                } catch (e: Exception) {
                    src.recycle()
                    onDone(r)
                    return@addOnSuccessListener
                }
                client.process(InputImage.fromBitmap(bin, 0))
                    .addOnSuccessListener { text3 ->
                        val r2 = merge(
                            r,
                            parseItems(labels + itemsOf(text3).map { it.move(dx, dy, scale) },
                                r.raw + "\n" + rawOf(text3)),
                        )
                        bin.recycle()
                        src.recycle()
                        onDone(r2)
                    }
                    .addOnFailureListener {
                        bin.recycle()
                        src.recycle()
                        onDone(r)
                    }
            }
            .addOnFailureListener {
                gray.recycle()
                src.recycle()
                onDone(base)
            }
    }

    private fun merge(base: Reading, extra: Reading) = Reading(
        systolic = extra.systolic ?: base.systolic,
        diastolic = extra.diastolic ?: base.diastolic,
        pulse = extra.pulse ?: base.pulse,
        raw = extra.raw.ifBlank { base.raw },
    )

    /**
     * Выравнивание подсветки («flat field»): каждый пиксель делится на локальное среднее.
     * Убирает неравномерность LCD, блики и тёмные края, после чего растягивает диапазон.
     * На тёмном семисегментном экране это даёт чёткие тёмные цифры на ровном фоне.
     */
    private fun enhance(src: Bitmap, binary: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 4 || h < 4) return src
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        val gray = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            gray[i] = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 151 + (c and 0xFF) * 28) shr 8
        }

        // интегральное изображение для локального среднего
        val stride = w + 1
        val integral = LongArray(stride * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0L
            for (x in 0 until w) {
                rowSum += gray[y * w + x]
                integral[(y + 1) * stride + (x + 1)] = integral[y * stride + (x + 1)] + rowSum
            }
        }
        fun boxSum(x0: Int, y0: Int, x1: Int, y1: Int): Long =
            integral[y1 * stride + x1] - integral[y0 * stride + x1] -
                integral[y1 * stride + x0] + integral[y0 * stride + x0]

        val radius = (minOf(w, h) / 22).coerceIn(10, 40)
        val norm = IntArray(gray.size)
        for (y in 0 until h) {
            val y0 = maxOf(0, y - radius)
            val y1 = minOf(h, y + radius + 1)
            for (x in 0 until w) {
                val x0 = maxOf(0, x - radius)
                val x1 = minOf(w, x + radius + 1)
                val mean = boxSum(x0, y0, x1, y1).toFloat() / ((x1 - x0) * (y1 - y0))
                val v = (gray[y * w + x] / maxOf(mean, 1f) * 128f).toInt()
                norm[y * w + x] = v.coerceIn(0, 255)
            }
        }

        // растяжка по 2–98 перцентилям, чтобы не терять детали на выбросах
        val hist = IntArray(256)
        for (v in norm) hist[v]++
        var acc = 0
        var lo = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= norm.size * 0.02f) { lo = v; break }
        }
        acc = 0
        var hi = 255
        for (v in 255 downTo 0) {
            acc += hist[v]
            if (acc >= norm.size * 0.02f) { hi = v; break }
        }
        val range = (hi - lo).coerceAtLeast(8)

        // Чёрно-белая картинка: для OCR это как скан документа, сегменты цифр становятся
        // плотными чёрными штрихами — так они читаются заметно лучше серых.
        val out = IntArray(norm.size)
        for (i in norm.indices) {
            val v = (((norm[i] - lo) * 255) / range).coerceIn(0, 255)
            if (binary) {
                val b = if (v < 115) 0 else 255
                out[i] = (0xFF shl 24) or (b shl 16) or (b shl 8) or b
            } else {
                out[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    fun parse(text: Text): Reading = parseItems(itemsOf(text), rawOf(text))

    private fun parseItems(items: List<Item>, raw: String): Reading {
        val labels = items.filter { it.isLabel }
        val nums = mergeRows(items.flatMap { numbersIn(it) }).filter { it.digits.length in 2..3 }

        // Подписи и числа сопоставляем глобально: каждой подписи — ближайшее по высоте число,
        // причём пара с наименьшим расстоянием забирает число первой. Иначе DIA может
        // «утащить» пульс, если верхнее число не распозналось.
        val pick = assign(labels, nums)
        fun pickValue(g: Int): Int? = pick[g].takeIf { it >= 0 }?.let { nums[it].value }
        var sys = pickValue(0)
        var dia = pickValue(1)
        var pul = pickValue(2)

        val slash = SLASH.find(raw)
        if (sys == null) sys = slash?.groupValues?.get(1)?.toIntOrNull()
        if (dia == null) dia = slash?.groupValues?.get(2)?.toIntOrNull()

        val usedIdx = pick.filter { it >= 0 }.toSet()
        val rest = nums.filterIndexed { i, _ -> i !in usedIdx }

        // Без подписей: числа сверху вниз — верхнее, нижнее, пульс.
        if (sys == null && dia == null && rest.size >= 2) {
            val top = rest.sortedBy { it.cy }
            sys = top[0].value
            dia = top[1].value
            if (pul == null && top.size > 2) pul = top[2].value
        }
        if (sys == null && dia != null) {
            sys = rest.filter { it.value in 60..300 && it.value > dia!! }.minByOrNull { it.cy }?.value
        }
        if (dia == null && sys != null) {
            dia = rest.filter { it.value in 30..200 && it.value < sys!! }.maxByOrNull { it.cy }?.value
        }
        if (pul == null && sys != null && dia != null) {
            pul = rest.firstOrNull { it.value in 25..250 && it.value != sys && it.value != dia }?.value
        }

        return Reading(
            systolic = sys?.takeIf { it in 60..300 },
            diastolic = dia?.takeIf { it in 30..200 },
            pulse = pul?.takeIf { it in 25..250 },
            raw = raw,
        )
    }

    private fun itemsOf(text: Text): List<Item> =
        text.textBlocks.flatMap { it.lines }.flatMap { it.elements }
            .mapNotNull { el -> el.boundingBox?.let { b -> Item(el.text, Rect(b)) } }
            .ifEmpty {
                text.textBlocks.flatMap { it.lines }
                    .mapNotNull { line -> line.boundingBox?.let { b -> Item(line.text, Rect(b)) } }
            }

    private fun rawOf(text: Text): String =
        text.textBlocks.flatMap { it.lines }
            .sortedWith(compareBy({ it.boundingBox?.top ?: 0 }, { it.boundingBox?.left ?: 0 }))
            .joinToString("\n") { it.text }

    private fun Item.move(dx: Int, dy: Int, scale: Float): Item = Item(
        text,
        Rect(
            (dx + box.left / scale).toInt(),
            (dy + box.top / scale).toInt(),
            (dx + box.right / scale).toInt(),
            (dy + box.bottom / scale).toInt(),
        ),
    )

    /**
     * Сопоставление «подпись → число» по вертикали. Возвращает индекс числа для
     * каждой группы [верхнее, нижнее, пульс], -1 если не нашли.
     */
    private fun assign(labels: List<Item>, nums: List<Num>): IntArray {
        val groups = listOf(SYS_LABELS, DIA_LABELS, PUL_LABELS)
        class Pair(val group: Int, val num: Int, val diff: Int)

        val pairs = ArrayList<Pair>()
        for (g in groups.indices) {
            val hits = labels.filter { l -> groups[g].any { w -> l.text.uppercase().contains(w) } }
            for (label in hits) {
                for (i in nums.indices) {
                    val d = abs(nums[i].cy - label.cy)
                    if (d <= 1.5f * maxOf(nums[i].h, label.h)) pairs.add(Pair(g, i, d))
                }
            }
        }

        val byGroup = IntArray(groups.size) { -1 }
        val taken = BooleanArray(nums.size)
        for (p in pairs.sortedBy { it.diff }) {
            if (byGroup[p.group] >= 0 || taken[p.num]) continue
            byGroup[p.group] = p.num
            taken[p.num] = true
        }
        return byGroup
    }

    /** Все числа из элемента: «139», «l39», «PUL 75» → 139/75. Одиночные цифры тоже нужны — их склеит mergeRows. */
    private fun numbersIn(item: Item): List<Num> {
        if (CLOCK.containsMatchIn(item.text) || DATE.containsMatchIn(item.text)) return emptyList()
        val t = item.text.trim()
        if (t.isEmpty() || t.none { it.isDigit() }) return emptyList()

        val whole = buildString {
            for (ch in t) {
                when {
                    ch.isDigit() -> append(ch)
                    ch == '.' || ch == ',' || ch == '\'' || ch == ' ' -> Unit
                    else -> GLYPHS[ch]?.let { append(it) }
                }
            }
        }
        if (whole.length in 1..3) return listOf(Num(whole, item.box))

        return NUM.findAll(t).map { m ->
            val digits = m.value.map { c -> GLYPHS[c] ?: c }.joinToString("")
            Num(digits, item.box)
        }.filter { it.digits.length in 2..3 }.toList()
    }

    /**
     * Склеивает куски одной строки экрана: «13» + «9» → 139.
     * Сливаем только пока суммарно не больше трёх цифр — чтобы «120 80» осталось двумя числами.
     */
    private fun mergeRows(nums: List<Num>): List<Num> {
        val rows = ArrayList<MutableList<Num>>()
        for (n in nums.sortedWith(compareBy({ it.cy }, { it.box.left }))) {
            val row = rows.lastOrNull()
            val ref = row?.lastOrNull()
            if (row != null && ref != null && abs(n.cy - ref.cy) < 0.5f * minOf(n.h, ref.h)) {
                row.add(n)
            } else {
                rows.add(mutableListOf(n))
            }
        }

        val out = ArrayList<Num>()
        for (row in rows) {
            val merged = ArrayList<Num>()
            for (n in row.sortedBy { it.box.left }) {
                val prev = merged.lastOrNull()
                val gap = if (prev != null) n.box.left - prev.box.right else Int.MAX_VALUE
                if (prev != null && prev.digits.length + n.digits.length <= 3 && gap < 1.2f * maxOf(prev.h, n.h)) {
                    val digits = prev.digits + n.digits
                    val box = Rect(
                        prev.box.left,
                        minOf(prev.box.top, n.box.top),
                        n.box.right,
                        maxOf(prev.box.bottom, n.box.bottom),
                    )
                    merged[merged.size - 1] = Num(digits, box)
                } else {
                    merged.add(n)
                }
            }
            out.addAll(merged)
        }
        return out
    }

    /** Растровое изображение в нормальной ориентации; для очень больших фото уменьшаем. */
    private fun loadUprightBitmap(ctx: Context, uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { decoder, info, _ ->
                var sample = 1
                while (maxOf(info.size.width, info.size.height) / sample > MAX_SIDE) sample *= 2
                decoder.setTargetSampleSize(sample)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return null

        val orientation = try {
            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return bmp
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
    }
}
