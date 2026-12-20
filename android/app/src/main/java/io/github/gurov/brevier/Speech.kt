package io.github.gurov.brevier

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Чтение вслух голосом телефона (Android TextToSpeech): двигатель
 * поднимается лениво, при первом чтении, а не при запуске — большинству
 * страниц голос не нужен. Язык — язык интерфейса; нет такого голоса —
 * читает голосом по умолчанию и говорит об этом вызывающему.
 */
class Speech(context: Context, private val unavailable: () -> Unit) {
    private var engine: TextToSpeech? = null
    private var ready = false
    private var failed = false

    /** Чтение, ждущее двигатель: куски, язык и кому сказать о ходе. */
    private class Pending(
        val parts: List<String>,
        val language: String,
        val onPart: (Int) -> Unit,
        val onDone: () -> Unit,
    )

    private var pending: Pending? = null
    private var reading: Pending? = null
    private var generation = 0
    private var left = 0
    private val main = Handler(Looper.getMainLooper())

    /** Идёт ли чтение сейчас (или ждёт готовности двигателя). */
    val speaking: Boolean get() = pending != null || engine?.isSpeaking == true

    /**
     * Прочитать `text` на языке `language` (код интерфейса). Новое чтение
     * останавливает прежнее. Длинный текст режется на куски по абзацам
     * и предложениям: у двигателя есть предел длины одной фразы.
     */
    fun speak(text: String, language: String, onDone: () -> Unit = {}) =
        speakParts(listOf(text), language, {}, onDone)

    /**
     * Прочитать куски по порядку; `onPart` зовётся на главном потоке,
     * когда кусок зазвучал (подсветить его), `onDone` — когда кончилось
     * всё чтение или его остановили. Новое чтение останавливает прежнее,
     * и его `onDone` уже не зовётся: подсветку нового не снять старому.
     */
    fun speakParts(parts: List<String>, language: String, onPart: (Int) -> Unit, onDone: () -> Unit) {
        val clean = parts.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) {
            onDone()
            return
        }
        generation++
        reading = null
        pending = Pending(clean, language, onPart, onDone)
        val current = engine
        if (current == null) {
            engine = TextToSpeech(appContext) { status ->
                ready = status == TextToSpeech.SUCCESS
                failed = !ready
                if (ready) listen()
                val waiting = pending
                if (ready && waiting != null) say(waiting)
                else if (failed) {
                    pending = null
                    unavailable()
                    waiting?.onDone?.invoke()
                }
            }
        } else if (ready) {
            say(pending!!)
        } else if (failed) {
            val waiting = pending
            pending = null
            unavailable()
            waiting?.onDone?.invoke()
        }
        // Двигатель ещё поднимается: `pending` прочитает его обратный вызов.
    }

    /** Ход чтения — вызывающему на главный поток: подсветка живёт там. */
    private fun listen() {
        engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val at = utteranceId?.split('-')?.getOrNull(1)?.toIntOrNull() ?: return
                val gen = generation
                main.post { if (gen == generation) reading?.onPart?.invoke(at) }
            }

            override fun onDone(utteranceId: String?) = finished(utteranceId)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished(utteranceId)

            override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)

            private fun finished(utteranceId: String?) {
                val gen = generation
                main.post {
                    val current = reading
                    if (gen == generation && current != null && --left <= 0) {
                        reading = null
                        current.onDone()
                    }
                }
            }
        })
    }

    private fun say(waiting: Pending) {
        val current = engine ?: return
        pending = null
        reading = waiting
        val locale = Locale.forLanguageTag(waiting.language)
        val set = current.setLanguage(locale)
        if (set == TextToSpeech.LANG_MISSING_DATA || set == TextToSpeech.LANG_NOT_SUPPORTED) {
            current.language = Locale.getDefault()
            unavailable()
        }
        current.stop()
        // Длинный кусок режется дальше, но номер у всех его частей один:
        // подсветка стоит на куске, а не на фразе двигателя.
        val pieces = waiting.parts.map { chunks(it) }
        left = pieces.sumOf { it.size }
        pieces.forEachIndexed { index, part ->
            part.forEachIndexed { piece, chunk ->
                val mode = if (index == 0 && piece == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                current.speak(chunk, mode, null, "brevier-$index-$piece")
            }
        }
    }

    fun stop() {
        generation++
        pending = null
        val current = reading
        reading = null
        engine?.stop()
        current?.onDone?.invoke()
    }

    fun shutdown() {
        stop()
        engine?.shutdown()
        engine = null
        ready = false
    }

    private val appContext = context.applicationContext

    companion object {
        /** Предел одной фразы двигателя с запасом. */
        private const val CHUNK = 3000

        /** Куски не длиннее [CHUNK]: режем по абзацам, внутри — по предложениям. */
        fun chunks(text: String): List<String> {
            val out = mutableListOf<String>()
            var current = StringBuilder()
            fun flush() {
                if (current.isNotBlank()) out += current.toString().trim()
                current = StringBuilder()
            }
            for (paragraph in text.split('\n')) {
                val part = paragraph.trim()
                if (part.isEmpty()) continue
                if (part.length > CHUNK) {
                    flush()
                    var rest = part
                    while (rest.length > CHUNK) {
                        val cut = sentenceCut(rest, CHUNK)
                        out += rest.substring(0, cut).trim()
                        rest = rest.substring(cut).trim()
                    }
                    if (rest.isNotEmpty()) current.append(rest)
                } else if (current.length + part.length + 1 > CHUNK) {
                    flush()
                    current.append(part)
                } else {
                    if (current.isNotEmpty()) current.append('\n')
                    current.append(part)
                }
            }
            flush()
            return out
        }

        /** Конец предложения не дальше `limit`; нет такого — пробел, нет и его — сам предел. */
        private fun sentenceCut(text: String, limit: Int): Int {
            var cut = -1
            for (index in 0 until minOf(limit, text.length)) {
                if (text[index] in ".!?…" && (index + 1 >= text.length || text[index + 1].isWhitespace())) {
                    cut = index + 1
                }
            }
            if (cut > limit / 2) return cut
            val space = text.lastIndexOf(' ', limit)
            return if (space > 0) space else limit
        }

        /**
         * Предложение вокруг смещения `offset` в тексте страницы: абзац
         * ограничивается переводами строки, внутри него — знаки конца
         * предложения. Не нашлось предложения — весь абзац.
         */
        fun sentenceAt(text: String, offset: Int): String {
            val range = sentenceRange(text, offset)
            return text.substring(range.first, range.last + 1).trim()
        }

        /** То же предложение границами в тексте: его и подсвечивают при чтении. */
        fun sentenceRange(text: String, offset: Int): IntRange {
            if (text.isEmpty()) return 0..-1
            val at = offset.coerceIn(0, text.length - 1)
            var from = text.lastIndexOf('\n', at) + 1
            var to = text.indexOf('\n', at).let { if (it < 0) text.length else it }
            var start = from
            var index = from
            while (index < to) {
                if (text[index] in ".!?…" && (index + 1 >= to || text[index + 1].isWhitespace())) {
                    if (at <= index) {
                        to = index + 1
                        break
                    }
                    start = index + 1
                }
                index++
            }
            from = start
            while (from < to && text[from].isWhitespace()) from++
            while (to > from && text[to - 1].isWhitespace()) to--
            return from until to
        }
    }
}
