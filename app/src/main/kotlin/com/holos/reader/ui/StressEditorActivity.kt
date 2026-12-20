package com.holos.reader.ui

import android.app.Activity
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.holos.reader.R
import com.holos.reader.g2p.UkrainianIpa
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.PreviewAudioRequests
import com.holos.reader.tts.internalPreviewAudio
import com.holos.reader.tts.HolosSafeSynthesizer
import com.holos.reader.tts.HolosTtsEngine
import com.holos.reader.tts.ReaderPreferences
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Interactive Ukrainian stress dictionary (`stress_user.txt`) editor + live G2P/TTS test lab.
 * Lets readers fix character names, LitRPG terms, or homographs (`ка+ва`, `Сяо=Ся+о`) instantly.
 */
class StressEditorActivity : Activity() {
    private fun tr(uk: String, en: String): String = AppStrings.t(this, uk, en)

    private val worker = Executors.newSingleThreadExecutor()
    private var testPreview: PreviewAudioRequests.Request? = null

    private lateinit var statusTv: TextView
    private lateinit var dictEditor: EditText
    private lateinit var testInput: EditText
    private lateinit var previewOut: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = ReaderPreferences(this)
        val p = UiTheme.palette(prefs.theme)
        UiTheme.applySystemBars(this, prefs.theme)

        val dp = resources.displayMetrics.density
        fun d(v: Int): Int = (v * dp).toInt()

        val backBtn = UiTheme.iconView(this, R.drawable.ic_chevron_left, padDp = 8) { finish() }.apply {
            setColorFilter(p.primaryText)
        }
        val title = TextView(this).apply {
            text = tr("Власні наголоси", "Custom Stress Rules")
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(p.primaryText)
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(backBtn, LinearLayout.LayoutParams(d(40), d(40)))
            addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = d(6) })
        }

        statusTv = TextView(this).apply {
            text = tr("Перевірка вбудованого словника наголосів…", "Checking built-in stress dictionary…")
            textSize = 12f
            setTextColor(p.secondaryText)
            setPadding(d(12), d(8), d(12), d(8))
            background = UiTheme.rounded(p.cardBg, d(10).toFloat(), p.divider, 1)
        }

        val hint = TextView(this).apply {
            text = tr(
                "Поставте + після наголошеної голосної (напр., ка+ва) або задайте заміну (Сюань=Сюа+нь). " +
                    "Ці правила мають найвищий пріоритет над основним словником.",
                "Place + after the stressed vowel (e.g., ка+ва) or define a replacement (Сюань=Сюа+нь). " +
                    "These rules override the built-in dictionary.",
            )
            textSize = 13f
            setTextColor(p.secondaryText)
        }

        dictEditor = EditText(this).apply {
            tag = "stress_rules"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            typeface = Typeface.MONOSPACE
            textSize = 14f
            minLines = 7
            gravity = Gravity.TOP or Gravity.START
            setTextColor(p.primaryText)
            setHintTextColor(p.mutedText)
            setPadding(d(12), d(12), d(12), d(12))
            background = UiTheme.rounded(p.cardBg, d(12).toFloat(), p.divider, 1)
            setText(HolosEngineHolder.getUserOverrides(this@StressEditorActivity).getRawText())
        }

        val saveBtn = TextView(this).apply {
            tag = "stress_save"
            text = tr("Зберегти словник", "Save Dictionary")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(onAccentColor(p.accentBlue))
            background = UiTheme.rounded(p.accentBlue, d(12).toFloat())
            setPadding(d(14), d(12), d(14), d(12))
            setOnClickListener {
                HolosEngineHolder.saveUserOverrides(this@StressEditorActivity, dictEditor.text.toString())
                refreshStatus()
                Toast.makeText(
                    this@StressEditorActivity,
                    tr("Збережено (${HolosEngineHolder.getUserOverrides(this@StressEditorActivity).size()} правил)", "Saved (${HolosEngineHolder.getUserOverrides(this@StressEditorActivity).size()} rules)"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val testLabel = TextView(this).apply {
            text = tr("Перевірка вимови (наголоси + IPA + звук):", "Pronunciation test (stress + IPA + audio):")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(p.primaryText)
        }
        testInput = EditText(this).apply {
            tag = "stress_sample"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            textSize = 14f
            setTextColor(p.primaryText)
            setHintTextColor(p.mutedText)
            setPadding(d(12), d(12), d(12), d(12))
            background = UiTheme.rounded(p.cardBg, d(12).toFloat(), p.divider, 1)
            setText("Навичка II «Бенкет»: Перезаряджання 40 с. Замок стояв на пагорбі.")
        }
        val testBtn = TextView(this).apply {
            tag = "stress_test"
            text = tr("Перевірити та озвучити", "Test & Speak")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(p.primaryText)
            background = UiTheme.rounded(p.cardBg, d(12).toFloat(), p.accentBlue, 2)
            setPadding(d(14), d(12), d(14), d(12))
            setOnClickListener { runTest() }
        }
        previewOut = TextView(this).apply {
            tag = "stress_preview"
            textSize = 13f
            setTextColor(p.secondaryText)
            setLineSpacing(0f, 1.3f)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.canvasBg)
            setPadding(d(16), d(12), d(16), d(24))
            addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(statusTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(10) })
            addView(hint, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(10) })
            addView(dictEditor, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(12) })
            addView(saveBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(10) })
            addView(testLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(22) })
            addView(testInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(8) })
            addView(testBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(10) })
            addView(previewOut, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(12) })
        }

        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(p.canvasBg)
            addView(root)
        })
        refreshStatus()
    }

    private fun refreshStatus() {
        worker.execute {
            val summary = try {
                HolosEngineHolder.getStressStatusSummary(this)
            } catch (t: Throwable) {
                tr("Помилка перевірки словника: ${t.message}", "Dictionary check error: ${t.message}")
            }
            runOnUiThread { statusTv.text = summary }
        }
    }

    override fun onStop() {
        stopTestPreview()
        super.onStop()
    }

    override fun onDestroy() {
        stopTestPreview()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun stopTestPreview() {
        testPreview?.let(internalPreviewAudio::cancel)
        testPreview = null
    }

    private fun runTest() {
        val raw = testInput.text.toString().trim()
        if (raw.isEmpty()) {
            stopTestPreview()
            previewOut.text = ""
            return
        }
        val draft = dictEditor.text.toString()
        val previewTransport = AtomicReference<ReaderRequestCancellation?>()
        val request = internalPreviewAudio.begin {
            previewTransport.getAndSet(null)?.disconnect()
        }
        testPreview = request
        val cancelled = request.cancelled

        fun playStream(outputRate: Int, produce: ((FloatArray) -> Unit) -> Unit) {
            val minBuf = AudioTrack.getMinBufferSize(
                outputRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
            ).coerceAtLeast(outputRate * 4 / 4)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(outputRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuf, outputRate * 4))
                .build()

            var totalFramesWritten = 0L
            try {
                if (!request.startAudio(track::play) { runCatching { track.pause(); track.flush() } }) return
                fun writeChunkSafe(samples: FloatArray) {
                    var off = 0
                    while (off < samples.size && !cancelled.get()) {
                        val slice = minOf(4096, samples.size - off)
                        val written = track.write(samples, off, slice, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) {
                            internalPreviewAudio.cancel(request)
                            return
                        }
                        if (written == 0) {
                            Thread.sleep(10)
                        } else {
                            off += written
                            totalFramesWritten += written.toLong()
                        }
                    }
                }

                produce(::writeChunkSafe)

                if (!cancelled.get() && totalFramesWritten > 0L) {
                    writeChunkSafe(FloatArray((outputRate * 80) / 1000))
                    val startDrainMs = android.os.SystemClock.elapsedRealtime()
                    val maxWaitMs = ((totalFramesWritten * 1000L) / outputRate).coerceAtLeast(1000L) + 2500L
                    while (!cancelled.get()) {
                        val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        if (played >= totalFramesWritten) break
                        if (android.os.SystemClock.elapsedRealtime() - startDrainMs > maxWaitMs) break
                        Thread.sleep(25)
                    }
                }
                try {
                    if (cancelled.get()) {
                        track.pause()
                        track.flush()
                    } else {
                        track.stop()
                    }
                } catch (_: Exception) {}
            } finally {
                request.releaseAudio { runCatching { track.release() } }
            }
        }

        worker.execute {
            try {
                if (cancelled.get()) return@execute
                val stressifier = HolosEngineHolder.getPreviewStressifier(this, draft)
                if (cancelled.get()) return@execute
                val norm = UkrainianTextNormalizer.normalize(raw)
                val stressed = stressifier.stressify(norm)
                val ipa = UkrainianIpa.transcribe(stressed)
                runOnUiThread {
                    if (testPreview !== request || cancelled.get()) return@runOnUiThread
                    previewOut.text = tr("Нормалізація: $norm\n\nНаголоси: $stressed\n\nIPA: $ipa", "Normalized: $norm\n\nStress: $stressed\n\nIPA: $ipa")
                }

                if (cancelled.get()) return@execute
                val prefs = ReaderPreferences(this)
                val server = ReaderServerSettings(this)
                val remote = server.forNarration()
                if (remote != null) {
                    val api = ReaderApiV1(remote.origin, remote.token, applicationContext, remote.confirmedPlainLan)
                    val cancel = ReaderRequestCancellation { cancelled.get() }
                    previewTransport.set(cancel)
                    val caps = api.discover(cancel)
                    if (cancelled.get()) return@execute
                    val plan = server.remoteVoicePlan(remote)
                    val flash = server.flashSrFor(remote)
                    val selectedRate = if (flash != null) 48000 else plan?.liveRate ?: caps.live.sampleRate
                    playStream(selectedRate) { emit ->
                        api.streamBlock(
                            caps,
                            raw,
                            prefs.speechSpeed,
                            cancel,
                            stressifier::stressify,
                            { !cancelled.get() },
                            { server.isAllowed(remote) && !cancelled.get() },
                            adaptivePlan = plan.takeIf { flash == null },
                            flashSr = flash,
                            liveTransportPolicy = server.liveTransportPolicy(),
                            onRoleSwitchPauseFrames = { frames ->
                                if (!cancelled.get() && frames > 0) emit(FloatArray(frames))
                            },
                            onPcm = emit,
                        )
                    }
                    return@execute
                }

                val lease = try { HolosEngineHolder.acquireEngineLease(this) } catch (_: Exception) { null }
                if (lease == null) {
                    runOnUiThread {
                        if (testPreview === request && !cancelled.get()) {
                            Toast.makeText(
                                this,
                                tr("Спочатку завантажте модель HolosTTS або підключіть сервер озвучки", "Download a HolosTTS model or connect a narration server first"),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                    return@execute
                }
                lease.use { activeLease ->
                if (cancelled.get()) return@execute
                val adaptivePlan = com.holos.reader.tts.AdaptiveVoicePlan.capture(this, prefs)
                com.holos.reader.tts.AdaptiveEngineSet.acquire(this, activeLease.engine, adaptivePlan).use { engineSet ->
                val route = engineSet.route(com.holos.reader.tts.VoiceRole.NARRATOR)
                val engine = route.engine
                val pronounceEnglish = prefs.supertonicEnglishPronunciation
                // Holos applies the supplied stressifier during synthesis. Supertonic takes
                // text directly; retain Latin spans for its optional English routing.
                val previewText = when {
                    engine is HolosTtsEngine.Holos -> raw
                    pronounceEnglish && raw != norm -> stressifier.stressify(raw)
                    else -> stressed
                }
                val voice = route.voice ?: "Speaker_84".takeIf { it in engine.voices } ?: engine.voices.firstOrNull()
                val flashSrLease = if (engine is HolosTtsEngine.Holos) HolosEngineHolder.acquireFlashSrLease(this) else null
                try {
                val flashSr = flashSrLease?.engine
                val outputRate = if (flashSr != null) com.holos.tts.FlashSrOnnx.OUTPUT_RATE else engine.sampleRate
                playStream(outputRate) { writeChunkSafe ->
                    HolosSafeSynthesizer.synthesizeParagraphStreaming(
                        engine = engine,
                        stressifier = stressifier,
                        rawParagraph = previewText,
                        voice = voice,
                        speed = prefs.speechSpeed,
                        cancelled = cancelled,
                        customVoicesDir = HolosEngineHolder.getCustomVoicesDir(this),
                        supertonicEnglishPronunciation = pronounceEnglish,
                        supertonicSteps = prefs.supertonicSteps,
                        flashSr = flashSr,
                    ) { chunk ->
                        writeChunkSafe(chunk)
                    }
                }
                } finally {
                    flashSrLease?.close()
                }
                }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (testPreview === request && !cancelled.get()) {
                        val msg = if (t is com.holos.reader.remote.ReaderApiException) {
formatVoicePreviewError(t, ::tr)
                        } else {
                            tr("Помилка тесту: ${t.message ?: "невідома помилка"}", "Test error: ${t.message ?: "unknown error"}")
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                internalPreviewAudio.finish(request)
                runOnUiThread { if (testPreview === request) testPreview = null }
            }
        }
    }
}
