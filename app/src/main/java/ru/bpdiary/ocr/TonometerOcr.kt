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
        val band = (bottom - top).coerceAtLeast(1)
        val pad = (band * 0.3f).toInt()

        val cropLeft = (left - band * 1.35f).toInt().coerceAtLeast(0)
        val cropRight = (right + band * 0.15f).toInt().coerceAtMost(bitmap.width - 1)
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

        client.process(InputImage.fromBitmap(prepared, 0))
            .addOnSuccessListener { text2 ->
                val plain = merge(
                    first,
                    parseItems(labels + itemsOf(text2).map { it.move(cropLeft, cropTop, scale) },
                        first.raw + "\n" + rawOf(text2)),
                )
                if (plain.complete) {
                    onDone(plain)
                    prepared.recycle()
                } else {
                    enhancedPass(prepared, cropLeft, cropTop, scale, labels, plain, onDone)
                }
            }
            .addOnFailureListener { onDone(first) }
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
        val ready = try {
            enhance(src)
        } catch (e: Exception) {
            onDone(base)
            return
        }
        if (ready !== src) src.recycle()
        client.process(InputImage.fromBitmap(ready, 0))
            .addOnSuccessListener { text2 ->
                val r = merge(
                    base,
                    parseItems(labels + itemsOf(text2).map { it.move(dx, dy, scale) },
                        base.raw + "\n" + rawOf(text2)),
                )
                onDone(r)
                ready.recycle()
            }
            .addOnFailureListener {
                ready.recycle()
                onDone(base)
            }
    }

    private fun merge(base: Reading, extra: Reading) = Reading(
        systolic = extra.systolic ?: base.systolic,
        diastolic = extra.diastolic ?: base.diastolic,
        pulse = extra.pulse ?: base.pulse,
        raw = extra.raw,
    )

    /** Серый + растяжка контраста: тёмные штрихи LCD становятся чёрными, фон — светлым. */
    private fun enhance(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 2 || h < 2) return src
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        var min = 255
        var max = 0
        for (i in px.indices) {
            val c = px[i]
            val g = ((((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 151 + (c and 0xFF) * 28) shr 8)
            px[i] = g
            if (g < min) min = g
            if (g > max) max = g
        }
        val range = (max - min).coerceAtLeast(1)
        val out = IntArray(px.size)
        for (i in px.indices) {
            val v = (((px[i] - min) * 255) / range).coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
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
