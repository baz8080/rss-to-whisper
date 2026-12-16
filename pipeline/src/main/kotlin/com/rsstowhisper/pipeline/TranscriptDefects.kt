package com.rsstowhisper.pipeline

import com.rsstowhisper.external.Cue
import com.rsstowhisper.external.TimeWindow
import com.rsstowhisper.external.Word

/** An episode's defects: loops, cycles, stretch-copies, echoes, long copies, prompt leaks and stock phrases. */
internal object TranscriptDefects {
    /** A cue that is nothing but one of the prompt's sentences, held this long, is whisper voicing the prompt over non-speech. */
    private const val MIN_PROMPT_LEAK_SECONDS = 10.0

    fun defectCues(
        cues: List<Cue>,
        prompt: Prompt = Prompt.NONE,
        voices: Voices? = null,
    ): Set<Int> = defectCues(cues, defectsByKind(cues, prompt, voices))

    /** The cues [byKind] names, as [defectsByKind] found them in [cues]. */
    fun defectCues(
        cues: List<Cue>,
        byKind: Map<String, Set<Int>>,
    ): Set<Int> {
        val defects = byKind.values.flatten().toMutableSet()
        // A cue of many words in no time beside a defect is part of it.
        val crammed = cues.indices.filter { crammed(cues[it]) }.toSet()
        var grew = true
        while (grew) grew = defects.addAll(defects.flatMap { listOf(it - 1, it + 1) }.filter { it in crammed })
        return defects
    }

    /** Each kind of defect's cues. With [voices], a repeat traded between voices is not a loop or an echo. */
    fun defectsByKind(
        cues: List<Cue>,
        prompt: Prompt = Prompt.NONE,
        voices: Voices? = null,
    ): Map<String, Set<Int>> =
        mapOf(
            "loop" to loops(cues, voices),
            "stretch" to TranscriptQuality.stretchCopyCues(cues).toSet(),
            "echo" to echoes(cues, voices).toSet(),
            "copy" to longCopies(cues).toSet(),
            "leak" to leaks(cues, prompt),
            "stock" to stock(cues),
        )

    /** Runs of identical cues, with the cue either side that holds the loop's first or last lap. */
    private fun loops(
        cues: List<Cue>,
        voices: Voices?,
    ): Set<Int> {
        val loops = mutableSetOf<Int>()
        var i = 0
        while (i < cues.size) {
            val key = cues[i].text.trim().lowercase()
            var j = i
            while (key.isNotEmpty() && j + 1 < cues.size && cues[j + 1].text.trim().lowercase() == key) j++
            if (j - i + 1 >= TranscriptQuality.MAX_REPEATED_CUE_RUN && voices?.traded(cues, (i..j).map { it..it }) != true) {
                loops.addAll(i..j)
                // The loop's first lap usually arrives inside the cue before it.
                if (i > 0 && cues[i - 1].text.lowercase().contains(key)) loops += i - 1
                if (j + 1 < cues.size && cues[j + 1].text.lowercase().contains(key)) loops += j + 1
            }
            i = j + 1
        }
        loops += cycles(cues, voices)
        loops += cues.indices.filter { loopsWithin(cues[it]) }
        return loops
    }

    /** A few cues repeated in turn: "We're going to talk about | the | whiskey | sour." eight times over. */
    private fun cycles(
        cues: List<Cue>,
        voices: Voices?,
    ): Set<Int> {
        val keys = cues.map { Prompt.wordsOf(it.text) }
        val cycles = mutableSetOf<Int>()
        for (period in 2..MAX_CYCLE_CUES) {
            var i = period
            while (i < cues.size) {
                var j = i
                while (j < cues.size && keys[j].isNotEmpty() && keys[j] == keys[j - period]) j++
                val lap = keys.subList(i - period, i)
                if (j - i >= (TranscriptQuality.MAX_REPEATED_CUE_RUN - 1) * period &&
                    lap.toSet().size == period &&
                    lap.sumOf { it.size } >= MIN_CYCLE_WORDS
                ) {
                    val laps = (i - period until j step period).filter { it + period <= j }.map { it until it + period }
                    if (voices?.traded(cues, laps) != true) cycles.addAll(i - period until j)
                    i = j
                } else {
                    i++
                }
            }
        }
        return cycles
    }

    /** One cue repeating a phrase faster than anyone speaks: "a paid-for woman. You're visited by a paid-for woman." in 0.9 s. */
    private fun loopsWithin(cue: Cue): Boolean {
        val words = Prompt.wordsOf(cue.text)
        if (words.size / maxOf(cue.end - cue.start, MIN_LOOP_SECONDS) < MIN_LOOPING_WORDS_PER_SECOND) return false
        for (phrase in MIN_LOOP_PHRASE_WORDS..MAX_LOOP_PHRASE_WORDS) {
            var run = 0
            for (i in phrase until words.size) {
                run = if (words[i] == words[i - phrase]) run + 1 else 0
                if (run + phrase >= phrase * MIN_LOOP_LAPS && !repeats(words.subList(i + 1 - phrase, i + 1))) return true
            }
        }
        return false
    }

    /** "ha ha ha ha" is a one-word laugh, not a four-word phrase. */
    private fun repeats(phrase: List<String>): Boolean =
        (1 until phrase.size).any { d -> (d until phrase.size).all { phrase[it] == phrase[it - d] } }

    private const val MAX_CYCLE_CUES = 4

    /** "Yeah. | No." four times is a conversation; a cycle this long is not. */
    private const val MIN_CYCLE_WORDS = 4

    /** Shorter phrases, or slower, are mostly real: "no, no, no", "back and forth, back and forth". */
    private const val MIN_LOOP_PHRASE_WORDS = 4
    private const val MAX_LOOP_PHRASE_WORDS = 12
    private const val MIN_LOOP_LAPS = 2.5
    private const val MIN_LOOPING_WORDS_PER_SECOND = 10.0
    private const val MIN_LOOP_SECONDS = 0.05

    private fun leaks(
        cues: List<Cue>,
        prompt: Prompt,
    ): Set<Int> {
        val voiced = cues.map { prompt.voices(it.text) }
        val leaks = cues.indices.filter { voiced[it] && cues[it].end - cues[it].start >= MIN_PROMPT_LEAK_SECONDS }.toMutableSet()
        // A short copy beside a leak is the same leak.
        var grew = true
        while (grew) {
            grew = leaks.addAll(leaks.flatMap { listOf(it - 1, it + 1) }.filter { it in cues.indices && voiced[it] })
        }
        return leaks
    }

    /** A subtitle credit or sign-off held as long as a leak: whisper's, over music or silence. */
    private fun stock(cues: List<Cue>): Set<Int> =
        cues.indices.filter { i -> cues[i].end - cues[i].start >= MIN_PROMPT_LEAK_SECONDS && STOCK.any { it.voices(cues[i].text) } }.toSet()

    /** More words than anyone says in the time: [MIN_CRAMMED_WORDS] or more at over [MAX_WORDS_PER_SECOND]. */
    private fun crammed(cue: Cue): Boolean {
        val words = Prompt.wordsOf(cue.text).size
        return words >= MIN_CRAMMED_WORDS && cue.end - cue.start < words / MAX_WORDS_PER_SECOND
    }

    const val MAX_WORDS_PER_SECOND = 20.0

    /** Only ever judged beside a defect or at a window's edge: "but also how peer" in 0.14 s. */
    private const val MIN_CRAMMED_WORDS = 3

    /** What whisper writes over music and silence from its training subtitles, seen held 10 s or more in this corpus. */
    private val STOCK by lazy {
        listOf(
            "I'll see you next time.",
            "Thanks for watching.",
            "Thank you for watching.",
            "Transcription by CastingWords",
            "Transcription by ESO. Translation by",
            "Transcribed by ESO, translated by",
            "Transcript Emily Beynon",
            "BF-WATCH TV 2021",
        ).map { Prompt(it) }
    }

    /**
     * A cue of this many words in no time. Alone it is too common to call: over
     * 4,000 episodes have one, most reading as real lines whose timing collapsed.
     * Beside an echo it is part of the loop.
     */
    const val MIN_WORDS_FOR_RATE = 5
    private const val ZERO_LENGTH_SECONDS = 0.1

    /** A sentence this long repeated verbatim within a few cues is the decoder looping, alternating or not. */
    private const val MIN_WORDS_FOR_ECHO = 8
    private const val ECHO_LOOKBACK_CUES = 3

    /** A sentence repeated within a few cues, and any stack of zero-length cues against it. */
    internal fun echoes(
        cues: List<Cue>,
        voices: Voices? = null,
    ): Set<Int> {
        val keys =
            cues.map { cue ->
                cue.text
                    .lowercase()
                    .filter { it.isLetterOrDigit() || it.isWhitespace() }
                    .split(WHITESPACE)
                    .filter { it.isNotEmpty() }
            }
        val echoes =
            cues.indices
                .filter { cueIndex ->
                    keys[cueIndex].size >= MIN_WORDS_FOR_ECHO &&
                        (maxOf(0, cueIndex - ECHO_LOOKBACK_CUES) until cueIndex).any {
                            keys[it] == keys[cueIndex] && voices?.traded(cues, listOf(it..it, cueIndex..cueIndex)) != true
                        }
                }.toMutableSet()
        val flat =
            cues.indices
                .filter { keys[it].size >= MIN_WORDS_FOR_RATE && cues[it].end - cues[it].start <= ZERO_LENGTH_SECONDS }
                .toSet()
        var grew = echoes.isNotEmpty()
        while (grew) grew = echoes.addAll(echoes.flatMap { listOf(it - 1, it + 1) }.filter { it in flat })
        return echoes
    }

    /**
     * A long cue that is mostly the text of the few before it: a stretch-copy that
     * kept a normal word rate. Measured on 16,465 pairs: at 15 s it adds 395 cues,
     * all reading as copies; without the length floor it adds 17,000, many real.
     */
    private const val MIN_LONG_COPY_SECONDS = 15.0
    private const val MIN_COPIED_SHARE = 0.8
    private const val COPY_LOOKBACK_CUES = 6
    private const val GRAM = 4

    internal fun longCopies(cues: List<Cue>): List<Int> {
        val keys =
            cues.map { cue ->
                cue.text
                    .lowercase()
                    .filter { it.isLetterOrDigit() || it.isWhitespace() }
                    .split(WHITESPACE)
                    .filter { it.isNotEmpty() }
            }

        fun grams(words: List<String>): Set<List<String>> = (0..words.size - GRAM).map { words.subList(it, it + GRAM) }.toSet()
        return cues.indices.filter { cueIndex ->
            if (keys[cueIndex].size < MIN_WORDS_FOR_ECHO ||
                cues[cueIndex].end - cues[cueIndex].start < MIN_LONG_COPY_SECONDS
            ) {
                return@filter false
            }
            val own = grams(keys[cueIndex])
            val before = grams((maxOf(0, cueIndex - COPY_LOOKBACK_CUES) until cueIndex).flatMap { keys[it] })
            own.isNotEmpty() && own.count { it in before }.toDouble() / own.size >= MIN_COPIED_SHARE
        }
    }

    private val WHITESPACE = Regex("\\s+")

    /** An episode's speaker turns, with the decode's words to say how sure whisper was of each cue. */
    class Voices(
        private val turns: SpeakerTurns,
        words: List<Word>,
    ) {
        private val probabilities = words.filter { it.text.isNotBlank() }.groupBy({ it.segment }, { it.probability })

        /** A line traded between voices, every repeat of it one whisper was sure of: a copy pasted over other speech is not. */
        fun traded(
            cues: List<Cue>,
            laps: List<IntRange>,
        ): Boolean = laps.drop(1).all { sure(it) } && turns.traded(laps.map { window(cues, it) })

        private fun sure(lap: IntRange): Boolean {
            if (lap.any { it !in probabilities }) return false
            val said = lap.flatMap { probabilities.getValue(it) }
            return said.average() >= MIN_REPEAT_PROBABILITY
        }
    }

    /** Whisper's copy of a line over someone else's speech starts unsure of itself; a real repeat does not. */
    private const val MIN_REPEAT_PROBABILITY = 0.9

    /** The initial prompt, for telling a cue whisper voiced from it: its punctuation and case vary, and it may stop partway. */
    class Prompt(
        text: String?,
    ) {
        private val words = wordsOf(text.orEmpty())

        /** A run of the prompt's words, in order, that is all but one word or most of the cue: whisper adds its own. */
        fun voices(cue: String): Boolean {
            val said = wordsOf(cue)
            if (said.size < MIN_PROMPT_WORDS) return false
            var longest = 0
            var previous = IntArray(words.size + 1)
            for (i in said.indices) {
                val current = IntArray(words.size + 1)
                for (j in words.indices) if (said[i] == words[j]) current[j + 1] = previous[j] + 1
                longest = maxOf(longest, current.max())
                previous = current
            }
            return longest >= MIN_PROMPT_WORDS && (longest >= said.size * MIN_PROMPT_SHARE || said.size - longest <= 1)
        }

        companion object {
            val NONE = Prompt(null)
            private const val MIN_PROMPT_WORDS = 3
            private const val MIN_PROMPT_SHARE = 0.8

            internal fun wordsOf(text: String): List<String> =
                text
                    .lowercase()
                    .replace('\u2019', '\'')
                    .filter { it.isLetterOrDigit() || it == '\'' || it.isWhitespace() }
                    .split(WHITESPACE)
                    .filter { it.isNotEmpty() }
        }
    }

    private fun window(
        cues: List<Cue>,
        range: IntRange,
    ): TimeWindow = TimeWindow(cues[range.first].start, cues[range.last].end)

    /** whisper's own filler: a stock phrase or a sentence of the prompt, which a decode may drop at any edge. */
    fun filler(
        cue: Cue,
        prompt: Prompt,
    ): Boolean = STOCK.any { it.voices(cue.text) } || prompt.voices(cue.text)
}
