package ru.bpdiary.ocr

import android.content.Context
import android.graphics.Rect
import android.net.Uri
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
 * Разбор идёт по координатам, а не по порядку текста: подписи SYS/DIA/PUL стоят сбоку
 * от цифр, а крупные семисегментные цифры OCR часто режет на куски («13» + «9»).
 * Поэтому сначала куски цифр склеиваются в строки по вертикали, затем каждая подпись
 * привязывается к числу на своей высоте. Если подписей нет — берём числа сверху вниз.
 */
object TonometerOcr {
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
        val image = try {
            InputImage.fromFilePath(ctx, uri)
        } catch (e: Exception) {
            onError(e.message ?: "не удалось открыть фото")
            return
        }
        client.process(image)
            .addOnSuccessListener { text -> onDone(parse(text)) }
            .addOnFailureListener { e -> onError(e.message ?: "текст не распознан") }
    }

    fun parse(text: Text): Reading {
        val raw = text.textBlocks.flatMap { it.lines }
            .sortedWith(compareBy({ it.boundingBox?.top ?: 0 }, { it.boundingBox?.left ?: 0 }))
            .joinToString("\n") { it.text }

        val items = text.textBlocks.flatMap { it.lines }.flatMap { it.elements }
            .mapNotNull { el -> el.boundingBox?.let { b -> Item(el.text, Rect(b)) } }
            .ifEmpty {
                text.textBlocks.flatMap { it.lines }
                    .mapNotNull { line -> line.boundingBox?.let { b -> Item(line.text, Rect(b)) } }
            }

        val labels = items.filter { it.text.uppercase().let { t -> t.length < 24 && t.any { c -> c.isLetter() } } }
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
}
