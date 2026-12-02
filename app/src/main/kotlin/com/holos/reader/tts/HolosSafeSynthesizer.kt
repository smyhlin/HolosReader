package com.holos.reader.tts

import com.holos.reader.g2p.SentenceSplitter
import com.holos.reader.g2p.UkrainianIpa
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.epub.InlineLanguageSpan
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.tts.FlashSrOnnx
import com.holos.tts.SupertonicOnnx
import com.holos.tts.UkrainianEmotion
import com.holos.tts.UkrainianEmotionOnnx
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production-grade safe synthesis wrapper around [HolosTtsEngine] (HolosTTS INT8/FP32 & Supertonic 3):
 * - Full novel/LitRPG normalization + stretched scream/groan collapse
 * - For HolosTTS: 4-stage Ukrainian G2P + 1,000-frame bisection guard + custom cloned voices
 * - For Supertonic 3: native 44.1 kHz multilingual flow-matching + optional Experimental English word routing
 */
object HolosSafeSynthesizer {

    internal const val INTER_SENTENCE_PAUSE_MS = 180
    private const val LANG_SWITCH_PAUSE_MS = 55

    internal fun paceSpeed(speed: Float, emotion: UkrainianEmotion?): Float =
        if (emotion == null) speed else (speed * emotion.speedMultiplier).coerceIn(0.5f, 2.5f)

    fun synthesizeParagraphStreaming(
        engine: HolosTtsEngine,
        stressifier: UkrainianStressifier,
        rawParagraph: String,
        voice: String?,
        speed: Float,
        cancelled: AtomicBoolean,
        customVoicesDir: File? = null,
        supertonicEnglishPronunciation: Boolean = false,
        supertonicSteps: Int = 5,
        flashSr: FlashSrOnnx? = null,
        emotionClassifier: UkrainianEmotionOnnx? = null,
        readyEmotion: UkrainianEmotion? = null,
        streamLiveFlashSr: Boolean = false,
        blockLang: String? = null,
        inlineLangSpans: List<InlineLanguageSpan> = emptyList(),
        bookLang: String? = null,
        onChunk: (FloatArray) -> Unit,
    ) = synthesizeParagraphInternal(
        engine = engine,
        stressifier = stressifier,
        rawParagraph = rawParagraph,
        voice = voice,
        speed = speed,
        cancelled = cancelled,
        customVoicesDir = customVoicesDir,
        supertonicEnglishPronunciation = supertonicEnglishPronunciation,
        supertonicSteps = supertonicSteps,
        flashSr = flashSr,
        emotionClassifier = emotionClassifier,
        readyEmotion = readyEmotion,
        streamLiveFlashSr = streamLiveFlashSr,
        flashSrPipeline = null,
        onPipelinedOutputFrames = {},
        blockLang = blockLang,
        inlineLangSpans = inlineLangSpans,
        bookLang = bookLang,
        onChunk = onChunk,
    )

    internal fun synthesizeParagraphPipelined(
        engine: HolosTtsEngine,
        stressifier: UkrainianStressifier,
        rawParagraph: String,
        voice: String?,
        speed: Float,
        cancelled: AtomicBoolean,
        customVoicesDir: File? = null,
        supertonicEnglishPronunciation: Boolean = false,
        supertonicSteps: Int = 5,
        flashSr: FlashSrOnnx? = null,
        emotionClassifier: UkrainianEmotionOnnx? = null,
        readyEmotion: UkrainianEmotion? = null,
        flashSrPipeline: PipelinedFlashSrStream? = null,
        onPipelinedOutputFrames: (Long) -> Unit = {},
        blockLang: String? = null,
        inlineLangSpans: List<InlineLanguageSpan> = emptyList(),
        bookLang: String? = null,
        onChunk: (FloatArray) -> Unit,
    ) = synthesizeParagraphInternal(
        engine = engine,
        stressifier = stressifier,
        rawParagraph = rawParagraph,
        voice = voice,
        speed = speed,
        cancelled = cancelled,
        customVoicesDir = customVoicesDir,
        supertonicEnglishPronunciation = supertonicEnglishPronunciation,
        supertonicSteps = supertonicSteps,
        flashSr = flashSr,
        emotionClassifier = emotionClassifier,
        readyEmotion = readyEmotion,
        streamLiveFlashSr = flashSrPipeline == null,
        flashSrPipeline = flashSrPipeline,
        onPipelinedOutputFrames = onPipelinedOutputFrames,
        blockLang = blockLang,
        inlineLangSpans = inlineLangSpans,
        bookLang = bookLang,
        onChunk = onChunk,
    )

    private fun synthesizeParagraphInternal(
        engine: HolosTtsEngine,
        stressifier: UkrainianStressifier,
        rawParagraph: String,
        voice: String?,
        speed: Float,
        cancelled: AtomicBoolean,
        customVoicesDir: File?,
        supertonicEnglishPronunciation: Boolean,
        supertonicSteps: Int,
        flashSr: FlashSrOnnx?,
        emotionClassifier: UkrainianEmotionOnnx?,
        readyEmotion: UkrainianEmotion?,
        streamLiveFlashSr: Boolean,
        flashSrPipeline: PipelinedFlashSrStream?,
        onPipelinedOutputFrames: (Long) -> Unit,
        blockLang: String? = null,
        inlineLangSpans: List<InlineLanguageSpan> = emptyList(),
        bookLang: String? = null,
        onChunk: (FloatArray) -> Unit,
    ) {
        val emotion = readyEmotion ?: try {
            emotionClassifier?.let { traceTts(TtsTraceStage.EMOTION_CLASSIFY) { it.classify(rawParagraph) } }
        } catch (_: Throwable) {
            null
        }
        val effectiveSpeed = paceSpeed(speed, emotion)
        val pauseMs = emotion?.pauseMs ?: INTER_SENTENCE_PAUSE_MS
        val outputRate = if ((flashSr != null || flashSrPipeline != null) && engine is HolosTtsEngine.Holos) {
            FlashSrOnnx.OUTPUT_RATE
        } else {
            engine.sampleRate
        }
        when (engine) {
            is HolosTtsEngine.Holos -> synthesizeHolos(
                engine = engine.runtime,
                stressifier = stressifier,
                rawParagraph = rawParagraph,
                voice = voice,
                speed = effectiveSpeed,
                pauseMs = pauseMs,
                outputSampleRate = outputRate,
                cancelled = cancelled,
                customVoicesDir = customVoicesDir,
                flashSr = flashSr,
                streamLiveFlashSr = streamLiveFlashSr,
                flashSrPipeline = flashSrPipeline,
                onPipelinedOutputFrames = onPipelinedOutputFrames,
                onChunk = onChunk,
            )
            is HolosTtsEngine.Supertonic -> synthesizeSupertonic(
                engine = engine.onnx,
                rawParagraph = rawParagraph,
                voice = voice,
                speed = effectiveSpeed,
                pauseMs = pauseMs,
                steps = supertonicSteps,
                englishPronunciation = supertonicEnglishPronunciation,
                blockLang = blockLang,
                inlineLangSpans = inlineLangSpans,
                bookLang = bookLang,
                cancelled = cancelled,
                onChunk = onChunk,
            )
        }
    }

    private fun synthesizeSupertonic(
        engine: SupertonicOnnx,
        rawParagraph: String,
        voice: String?,
        speed: Float,
        pauseMs: Int,
        steps: Int,
        englishPronunciation: Boolean,
        blockLang: String? = null,
        inlineLangSpans: List<InlineLanguageSpan> = emptyList(),
        bookLang: String? = null,
        cancelled: AtomicBoolean,
        onChunk: (FloatArray) -> Unit,
    ) {
        val rawClean = rawParagraph.trim()
        if (rawClean.isEmpty()) return

        val pauseSamples = FloatArray((engine.sampleRate * pauseMs) / 1000)
        val switchPause = FloatArray((engine.sampleRate * LANG_SWITCH_PAUSE_MS) / 1000)

        val hasExplicitMarkup = inlineLangSpans.isNotEmpty() ||
            SupertonicLanguageSplitter.resolveEffectiveBaseLang(blockLang, bookLang) != "uk" ||
            (blockLang != null && SupertonicLanguageSplitter.normalizePrimaryLang(blockLang) != "uk")

        if (hasExplicitMarkup) {
            val spans = traceTts(TtsTraceStage.TEXT) {
                prepareSupertonicSpansForBlock(
                    rawText = rawParagraph,
                    blockLang = blockLang,
                    inlineLangSpans = inlineLangSpans,
                    bookLang = bookLang,
                    englishPronunciation = englishPronunciation,
                )
            }
            for ((spanIdx, span) in spans.withIndex()) {
                if (cancelled.get()) return
                val chunks = SentenceSplitter.split(span.text, maxChars = 240)
                for ((cIdx, chunk) in chunks.withIndex()) {
                    if (cancelled.get()) return
                    val wav = traceTts(TtsTraceStage.CORE_STREAM) {
                        engine.synthesize(
                            text = chunk,
                            lang = span.lang,
                            voice = voice,
                            speed = speed,
                            steps = steps,
                            isCancelled = { cancelled.get() },
                        )
                    }
                    if (cancelled.get() || wav.isEmpty()) continue
                    softClampAndFadeTail(wav, fadeSamples = minOf(132, wav.size))
                    onChunk(wav)
                    if (!cancelled.get() && cIdx < chunks.lastIndex) {
                        onChunk(pauseSamples)
                    }
                }
                if (!cancelled.get() && spanIdx < spans.lastIndex) {
                    onChunk(switchPause)
                }
            }
            return
        }

        val sentences = traceTts(TtsTraceStage.TEXT) {
            if (englishPronunciation) {
                SentenceSplitter.split(SupertonicLanguageSplitter.prepareParagraph(rawClean), maxChars = 240)
            } else {
                val normalized = UkrainianTextNormalizer.normalize(rawClean, ensureTerminalPunctuation = true)
                if (normalized.isBlank()) return
                SentenceSplitter.split(normalized, maxChars = 240)
            }
        }

        for ((idx, sentence) in sentences.withIndex()) {
            if (cancelled.get()) return
            val spans = traceTts(TtsTraceStage.TEXT) { prepareSupertonicSpans(sentence, englishPronunciation) }
            for ((spanIdx, span) in spans.withIndex()) {
                if (cancelled.get()) return
                val wav = traceTts(TtsTraceStage.CORE_STREAM) {
                    engine.synthesize(
                        text = span.text,
                        lang = span.lang,
                        voice = voice,
                        speed = speed,
                        steps = steps,
                        isCancelled = { cancelled.get() },
                    )
                }
                if (cancelled.get() || wav.isEmpty()) continue
                softClampAndFadeTail(wav, fadeSamples = minOf(132, wav.size))
                onChunk(wav)
                if (!cancelled.get() && spanIdx < spans.lastIndex) {
                    onChunk(switchPause)
                }
            }
            if (!cancelled.get() && idx < sentences.lastIndex) {
                onChunk(pauseSamples)
            }
        }
    }

    private fun synthesizeHolos(
        engine: HolosSpeechRuntime,
        stressifier: UkrainianStressifier,
        rawParagraph: String,
        voice: String?,
        speed: Float,
        pauseMs: Int,
        outputSampleRate: Int,
        cancelled: AtomicBoolean,
        customVoicesDir: File?,
        flashSr: FlashSrOnnx?,
        streamLiveFlashSr: Boolean,
        flashSrPipeline: PipelinedFlashSrStream?,
        onPipelinedOutputFrames: (Long) -> Unit,
        onChunk: (FloatArray) -> Unit,
    ) {
        val normalized = traceTts(TtsTraceStage.TEXT) {
            UkrainianTextNormalizer.normalize(rawParagraph, ensureTerminalPunctuation = true)
        }
        if (normalized.isBlank()) return

        val customVec = if (voice != null && customVoicesDir != null) {
            CustomVoiceLoader.loadCustomVoiceVector(customVoicesDir, voice)
        } else null

        val safeMaxChars = (180f * speed.coerceIn(0.6f, 1.5f)).toInt().coerceIn(90, 220)
        val sentences = traceTts(TtsTraceStage.TEXT) { SentenceSplitter.split(normalized, maxChars = safeMaxChars) }
        val pauseSamples = FloatArray((outputSampleRate * pauseMs) / 1000)

        for ((idx, sentence) in sentences.withIndex()) {
            if (cancelled.get()) return
            val trimmedSent = sentence.trimEnd(',', ';', ' ')
            val cleanSent = if (trimmedSent.isNotEmpty() && trimmedSent.last() !in ".?!:…") "$trimmedSent." else trimmedSent
            synthesizeSafeUtterance(
                engine, stressifier, cleanSent, voice, customVec, speed, cancelled, depth = 0,
                flashSr, streamLiveFlashSr, flashSrPipeline, onPipelinedOutputFrames, onChunk,
            )
            if (!cancelled.get() && idx < sentences.lastIndex) {
                if (flashSrPipeline != null) {
                    flashSrPipeline.passthrough(pauseSamples)
                    onPipelinedOutputFrames(pauseSamples.size.toLong())
                } else {
                    onChunk(pauseSamples)
                }
            }
        }
    }

    private fun synthesizeSafeUtterance(
        engine: HolosSpeechRuntime,
        stressifier: UkrainianStressifier,
        text: String,
        voiceName: String?,
        customVector: FloatArray?,
        speed: Float,
        cancelled: AtomicBoolean,
        depth: Int,
        flashSr: FlashSrOnnx?,
        streamLiveFlashSr: Boolean,
        flashSrPipeline: PipelinedFlashSrStream?,
        onPipelinedOutputFrames: (Long) -> Unit,
        onChunk: (FloatArray) -> Unit,
    ) {
        if (cancelled.get() || text.isBlank()) return
        val stressed = traceTts(TtsTraceStage.STRESS) { stressifier.stressify(text) }
        val phonemes = traceTts(TtsTraceStage.TEXT) {
            UkrainianIpa.transcribe(stressed, monosyllabicAllophones = false).trim()
        }
        if (phonemes.isEmpty()) return

        val encoded = try {
            traceTts(TtsTraceStage.CORE_ENCODE) {
                if (customVector != null) {
                    engine.encode(phonemes, null, customVector, speed)
                } else {
                    val safeName = voiceName?.takeIf { it in engine.voices } ?: engine.voices.firstOrNull()
                    engine.encode(phonemes, safeName, null, speed)
                }
            }
        } catch (e: IllegalArgumentException) {
            val msg = e.message.orEmpty()
            if (depth < 4 && (msg.contains("outside 1..") || msg.contains("frames"))) {
                val (left, right) = bisectText(text)
                if (left.isNotEmpty() && right.isNotEmpty()) {
                    synthesizeSafeUtterance(
                        engine, stressifier, left, voiceName, customVector, speed, cancelled, depth + 1,
                        flashSr, streamLiveFlashSr, flashSrPipeline, onPipelinedOutputFrames, onChunk,
                    )
                    synthesizeSafeUtterance(
                        engine, stressifier, right, voiceName, customVector, speed, cancelled, depth + 1,
                        flashSr, streamLiveFlashSr, flashSrPipeline, onPipelinedOutputFrames, onChunk,
                    )
                    return
                }
            }
            throw e
        }

        if (cancelled.get()) return
        val rateRatio = if (flashSrPipeline != null) (FlashSrOnnx.OUTPUT_RATE / engine.sampleRate).toLong() else 1L
        val streamed = if (flashSrPipeline == null && flashSr != null && streamLiveFlashSr) {
            FlashSrPcmStream(
                inputRate = engine.sampleRate,
                isCancelled = cancelled::get,
                enhanceWithDry = { samples, dry ->
                    traceTts(TtsTraceStage.FLASHSR) {
                        flashSr.enhanceTo48k(samples, engine.sampleRate, cancelled::get, dryReference = dry)
                    }
                },
            ) { pcm, final ->
                if (final) softClampAndFadeTail(pcm, fadeSamples = minOf(144, pcm.size))
                onChunk(pcm)
            }
        } else null
        val utteranceChunks = if (flashSrPipeline == null && streamed == null && flashSr != null) ArrayList<FloatArray>() else null
        fun emit(samples: FloatArray) {
            when {
                flashSrPipeline != null -> {
                    flashSrPipeline.push(samples, engine.sampleRate)
                    onPipelinedOutputFrames(samples.size.toLong() * rateRatio)
                }
                streamed != null -> streamed.push(samples)
                utteranceChunks != null -> utteranceChunks.add(samples)
                else -> onChunk(samples)
            }
        }
        var pending: FloatArray? = null
        val streamStarted = if (TtsDiagnostics.ENABLED) TtsDiagnostics.now() else 0L
        var callbackNs = 0L
        try {
            encoded.stream(cancelled::get) { audio ->
                if (cancelled.get()) return@stream
                val callbackStarted = if (TtsDiagnostics.ENABLED) TtsDiagnostics.now() else 0L
                try {
                    for (k in audio.indices) {
                        val v = audio[k]
                        if (v > 0.98f) audio[k] = 0.98f else if (v < -0.98f) audio[k] = -0.98f
                    }
                    pending?.let { prev -> emit(prev) }
                    pending = audio
                } finally {
                    // The synchronous callback can block on our producer queue. Keep that out of decoder time.
                    if (TtsDiagnostics.ENABLED) callbackNs += TtsDiagnostics.now() - callbackStarted
                }
            }
        } finally {
            if (TtsDiagnostics.ENABLED) TtsDiagnostics.finish(TtsTraceStage.CORE_STREAM, streamStarted, callbackNs)
        }
        pending?.let { last ->
            if (!cancelled.get()) {
                softClampAndFadeTail(last, fadeSamples = minOf(72, last.size))
                emit(last)
            }
        }
        flashSrPipeline?.endUtterance()
        streamed?.finish()
        if (flashSrPipeline == null && flashSr != null && !cancelled.get() && !utteranceChunks.isNullOrEmpty()) {
            val utterance = FloatArray(utteranceChunks.sumOf { it.size })
            var position = 0
            for (chunk in utteranceChunks) {
                chunk.copyInto(utterance, position)
                position += chunk.size
            }
            val enhanced = try {
                traceTts(TtsTraceStage.FLASHSR) {
                    flashSr.enhanceTo48k(utterance, engine.sampleRate, cancelled::get)
                }
            } catch (e: Exception) {
                android.util.Log.w("HolosSafeSynthesizer", "FlashSR failed; using original speech", e)
                FlashSrOnnx.resampleLinear(utterance, engine.sampleRate, FlashSrOnnx.OUTPUT_RATE)
            }
            if (!cancelled.get() && enhanced.isNotEmpty()) {
                softClampAndFadeTail(enhanced, fadeSamples = minOf(144, enhanced.size))
                onChunk(enhanced)
            }
        }
    }

    internal fun softClampAndFadeTail(audio: FloatArray, fadeSamples: Int) {
        for (k in audio.indices) {
            val v = audio[k]
            if (v > 0.98f) audio[k] = 0.98f else if (v < -0.98f) audio[k] = -0.98f
        }
        if (fadeSamples > 1 && audio.size >= fadeSamples) {
            val start = audio.size - fadeSamples
            for (i in 0 until fadeSamples) {
                audio[start + i] *= (fadeSamples - 1 - i).toFloat() / fadeSamples.toFloat()
            }
        }
    }

    /**
     * Prepares ordered `(text, lang)` spans for Supertonic 3 without destructively transliterating
     * English spans when [englishPronunciation] is enabled (H18).
     */
    internal fun prepareSupertonicSpansForBlock(
        rawText: String,
        blockLang: String? = null,
        inlineLangSpans: List<InlineLanguageSpan> = emptyList(),
        bookLang: String? = null,
        englishPronunciation: Boolean = false,
    ): List<SupertonicLanguageSplitter.LanguageSpan> {
        val rawSpans = SupertonicLanguageSplitter.splitWithMarkup(
            text = rawText,
            blockLang = blockLang,
            inlineLangSpans = inlineLangSpans,
            bookLang = bookLang,
            englishPronunciationEnabled = englishPronunciation,
        )
        val out = ArrayList<SupertonicLanguageSplitter.LanguageSpan>(rawSpans.size)
        for (span in rawSpans) {
            val prepared = if (span.lang == "uk") {
                UkrainianTextNormalizer.normalize(
                    SupertonicLanguageSplitter.prepareParagraph(span.text),
                    ensureTerminalPunctuation = rawSpans.size == 1,
                )
            } else {
                span.text.trim()
            }
            if (prepared.isNotBlank()) {
                out.add(SupertonicLanguageSplitter.LanguageSpan(prepared, span.lang))
            }
        }
        return out
    }

    internal fun prepareSupertonicSpans(
        sentence: String,
        englishPronunciation: Boolean,
    ): List<SupertonicLanguageSplitter.LanguageSpan> {
        if (!englishPronunciation) {
            val uk = UkrainianTextNormalizer.normalize(sentence, ensureTerminalPunctuation = true)
            return if (uk.isBlank()) emptyList() else listOf(SupertonicLanguageSplitter.LanguageSpan(uk, "uk"))
        }
        val rawSpans = SupertonicLanguageSplitter.split(sentence, true)
        val out = ArrayList<SupertonicLanguageSplitter.LanguageSpan>(rawSpans.size)
        for (span in rawSpans) {
            val prepared = if (span.lang == "uk") {
                UkrainianTextNormalizer.normalize(span.text, ensureTerminalPunctuation = false)
            } else {
                span.text.trim()
            }
            if (prepared.isNotBlank()) {
                out.add(SupertonicLanguageSplitter.LanguageSpan(prepared, span.lang))
            }
        }
        return out
    }

    internal fun bisectText(text: String): Pair<String, String> {
        val words = text.trim().split(Regex("\\s+"))
        if (words.size < 2) return text to ""
        val mid = words.size / 2
        return words.subList(0, mid).joinToString(" ") to words.subList(mid, words.size).joinToString(" ")
    }
}
