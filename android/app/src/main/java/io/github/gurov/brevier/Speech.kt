package io.github.gurov.brevier

import android.content.Context
import android.speech.tts.TextToSpeech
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
    private var pending: Pair<String, String>? = null

    /** Идёт ли чтение сейчас (или ждёт готовности двигателя). */
    val speaking: Boolean get() = pending != null || engine?.isSpeaking == true

    /**
     * Прочитать `text` на языке `language` (код интерфейса). Новое чтение
     * останавливает прежнее. Длинный текст режется на куски по абзацам
     * и предложениям: у двигателя есть предел длины одной фразы.
     */
    fun speak(text: String, language: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        pending = clean to language
        val current = engine
        if (current == null) {
            engine = TextToSpeech(appContext) { status ->
                ready = status == TextToSpeech.SUCCESS
                failed = !ready
                val waiting = pending
                if (ready && waiting != null) say(waiting.first, waiting.second)
                else if (failed) {
                    pending = null
                    unavailable()
                }
            }
        } else if (ready) {
            say(clean, language)
        } else if (failed) {
            pending = null
            unavailable()
        }
        // Двигатель ещё поднимается: `pending` прочитает его обратный вызов.
    }

    private fun say(text: String, language: String) {
        val current = engine ?: return
        pending = null
        val locale = Locale.forLanguageTag(language)
        val set = current.setLanguage(locale)
        if (set == TextToSpeech.LANG_MISSING_DATA || set == TextToSpeech.LANG_NOT_SUPPORTED) {
            current.language = Locale.getDefault()
            unavailable()
        }
        current.stop()
        chunks(text).forEachIndexed { index, chunk ->
            val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            current.speak(chunk, mode, null, "brevier-$index")
        }
    }

    fun stop() {
        pending = null
        engine?.stop()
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
            if (text.isEmpty()) return ""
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
            return text.substring(from, to).trim()
        }
    }
}
