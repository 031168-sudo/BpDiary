package ru.bpdiary.ocr

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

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
 * Распознавание цифр с фото экрана тонометра.
 * ML Kit работает полностью на телефоне, без интернета и без ключей.
 *
 * Сначала ищем подписи (SYS/DIA/PUL, «верх/низ», «пульс»), затем пару «120/80»,
 * затем — три числа в порядке строк на экране: верхнее, нижнее, пульс.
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
        val lines = text.textBlocks.flatMap { it.lines }.sortedBy { it.boundingBox?.top ?: 0 }
        val raw = lines.joinToString("\n") { it.text }
        // Числа в порядке чтения: сверху вниз, слева направо. Время на экране отбрасываем.
        val seq = lines
            .filterNot { CLOCK.containsMatchIn(it.text) || DATE.containsMatchIn(it.text) }
            .flatMap { line ->
                line.elements.sortedBy { it.boundingBox?.left ?: 0 }.map { it.text }
            }
            .flatMap { t -> NUM.findAll(t).map { m -> m.value.toInt() }.toList() }

        val slash = SLASH.find(raw)
        var sys = afterLabel(raw, SYS_LABELS) ?: slash?.groupValues?.get(1)?.toIntOrNull()
        var dia = afterLabel(raw, DIA_LABELS) ?: slash?.groupValues?.get(2)?.toIntOrNull()
        var pul = afterLabel(raw, PUL_LABELS)

        if (sys == null || dia == null) {
            val guess = guessPair(seq)
            if (guess != null) {
                if (sys == null) sys = guess.first
                if (dia == null) dia = guess.second
                if (pul == null) pul = guess.third
            }
        }
        if (pul == null && sys != null && dia != null) {
            pul = seq.firstOrNull { it != sys && it != dia && it in 30..220 }
        }

        return Reading(
            systolic = sys?.takeIf { it in 60..300 },
            diastolic = dia?.takeIf { it in 30..200 },
            pulse = pul?.takeIf { it in 25..250 },
            raw = raw,
        )
    }

    /** Первое число сразу после подписи: «SYS 135», «ПУЛЬС 72», «верхнее 135». */
    private fun afterLabel(raw: String, labels: List<String>): Int? {
        val up = raw.uppercase()
        for (label in labels) {
            var from = 0
            while (true) {
                val i = up.indexOf(label, from)
                if (i < 0) break
                val to = minOf(up.length, i + label.length + 12)
                val tail = up.substring(i + label.length, to)
                NUM.find(tail)?.let { return it.value.toInt() }
                from = i + label.length
            }
        }
        return null
    }

    /** Без подписей: верхнее, ниже нижнее, ещё ниже пульс. */
    private fun guessPair(seq: List<Int>): Triple<Int, Int, Int?>? {
        for (i in seq.indices) {
            val s = seq[i]
            if (s !in 70..260) continue
            for (j in i + 1 until seq.size) {
                val d = seq[j]
                if (d !in 40..160 || d >= s || s - d < 10) continue
                val p = seq.drop(j + 1).firstOrNull { it in 30..220 }
                return Triple(s, d, p)
            }
        }
        return null
    }
}
