package com.holos.reader.tts

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Log
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.LocatorResolution
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.PublicationLocatorResolver
import com.holos.reader.epub.TextDirectionHint
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.g2p.UserStressOverrides
import com.holos.reader.remote.readerNarrationSegments
import com.holos.reader.ui.AppStrings
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * On-device AVD regression coverage for mixed-language routing (#223, #200, #228):
 * - Publication, resource, block, and nested inline lang/dir extraction & routing
 * - Separation of author-supplied language vs heuristic detection and voice/language fallback
 * - Real on-device uk_stress.bin.gz + accentor-lite.onnx stressifier + manual overrides (Play/Preview/Save)
 * - Offline chapter WAV+IDX+READY validation, cold nonzero block seek via TtsPlaybackController,
 *   and cold PublicationLocator resolution on repeated words.
 */
object MixedLanguageRoutingInstrumentedTests {

    private const val TAG = "B14MixedRoutingTest"
    private const val NAMESPACE = "b14_mixed_routing_"

    private fun isolated(context: Context): Context = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            context.getSharedPreferences("$NAMESPACE$name", mode)
        override fun getFilesDir(): File = File(context.cacheDir, "b14-mixed-routing").apply { mkdirs() }
    }

    fun verifiesMixedLanguageRoutingStressAndColdOfflineSeek(context: Context) {
        val lab = isolated(context)
        val epub = File(lab.filesDir, "b14_mixed_uk_en.epub")
        try {
            writeMixedEpub(epub)
            val meta = EpubStreamingParser.parsePackage(epub)
            check(meta.language == "uk") { "Expected publication language uk, got ${meta.language}" }

            ZipFile(epub).use { zip ->
                val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
                val ch2 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[1])
                check(ch1.documentLang == "uk" && ch1.documentDir == TextDirectionHint.LTR)
                check(ch2.documentLang == null)

                // 1. Nested inline spans + adaptive dialogue + repeated words preserve visible order & offsets.
                val dialogueBlock = ch1.blocks.first { it.text.contains("Shadow Step") }
                val segs = AdaptiveVoiceRouter.segmentParagraphWithSpans(dialogueBlock.text, dialogueBlock.langSpans)
                check(segs.size == 3) { "Expected 3 adaptive segments, got ${segs.size}" }
                check(segs[0].langSpans.size == 1 && segs[0].text.substring(segs[0].langSpans[0].start, segs[0].langSpans[0].end) == "Shadow Step")
                check(segs[2].langSpans.size == 3) { "Expected 3 inline spans in seg2 (Shadow Step, Safe..Mode, режим), got ${segs[2].langSpans}" }

                val seg2Detailed = SupertonicLanguageSplitter.splitWithMarkupDetailed(
                    text = segs[2].text,
                    blockLang = dialogueBlock.lang,
                    inlineLangSpans = segs[2].langSpans,
                    bookLang = meta.language,
                    englishPronunciationEnabled = false,
                )
                check(seg2Detailed.any { it.lang == "en" && it.text == "Shadow Step" && it.origin == SupertonicLanguageSplitter.LanguageOrigin.INLINE_MARKUP })
                check(seg2Detailed.any { it.lang == "uk" && it.text == "режим" && it.origin == SupertonicLanguageSplitter.LanguageOrigin.INLINE_MARKUP })
                check(seg2Detailed.any { it.lang == "en" && it.text == "Mode" && it.origin == SupertonicLanguageSplitter.LanguageOrigin.INLINE_MARKUP })
                var prevEnd = 0
                for (sp in seg2Detailed) {
                    check(sp.sourceStart >= prevEnd) { "Non-monotonic span $sp" }
                    check(segs[2].text.substring(sp.sourceStart, sp.sourceEnd) == sp.text)
                    prevEnd = sp.sourceEnd
                }

                // 2. Unsupported author-supplied language ("he") keeps BLOCK_MARKUP origin & falls back cleanly.
                val rtlBlock = ch1.blocks.first { it.dir == TextDirectionHint.RTL }
                val heDetailed = SupertonicLanguageSplitter.splitWithMarkupDetailed(
                    text = rtlBlock.text,
                    blockLang = rtlBlock.lang,
                    inlineLangSpans = rtlBlock.langSpans,
                    bookLang = "en",
                    englishPronunciationEnabled = true,
                )
                check(heDetailed.size == 1 && heDetailed[0].lang == "en" && heDetailed[0].usedFallback &&
                    heDetailed[0].origin == SupertonicLanguageSplitter.LanguageOrigin.BLOCK_MARKUP)

                // 3. Unlabelled chapter inherits publication bookLang ("en") when passed explicitly.
                val ch2Para = ch2.blocks.first { it.text.contains("Unlabelled paragraph") }
                val ch2Detailed = SupertonicLanguageSplitter.splitWithMarkupDetailed(
                    text = ch2Para.text,
                    blockLang = ch2Para.lang,
                    inlineLangSpans = ch2Para.langSpans,
                    bookLang = "en",
                    englishPronunciationEnabled = false,
                )
                check(ch2Detailed.size == 1 && ch2Detailed[0].lang == "en" &&
                    ch2Detailed[0].origin == SupertonicLanguageSplitter.LanguageOrigin.BOOK_METADATA)

                // 4. Unavailable/unsupported voice fallback.
                val fbNarrator = AdaptiveVoiceRouter.resolveVoice(
                    role = VoiceRole.NARRATOR,
                    selectedVoice = "UnavailableVoice_X",
                    adaptiveVoicesEnabled = true,
                    systemVoice = "UnavailableSys_Y",
                    dialogueVoice = "UnavailableDlg_Z",
                    availableVoices = listOf("F1", "M1"),
                )
                check(fbNarrator == "F1") { "Expected fallback F1, got $fbNarrator" }

                // 5. Real on-device uk_stress.bin.gz + accentor-lite.onnx + manual stress overrides (Play/Preview/Save).
                val baseStressifier = HolosEngineHolder.getStressifier(context)
                val overrides = UserStressOverrides().apply {
                    loadFromText("к+ава\nстарий замок=стари+й за+мок")
                }
                val stressBlock = ch1.blocks.first { it.text.contains("старий замок") }
                repeat(3) { baseStressifier.stressify(stressBlock.text) }
                val t0 = System.nanoTime()
                val baseOut = baseStressifier.stressify(stressBlock.text)
                val warmMs = (System.nanoTime() - t0) / 1_000_000.0
                check(baseOut.contains("му́дрий")) { "Authored acute must survive real stressifier: $baseOut" }
                Log.i(TAG, "real_device_stressifier_warm_ms=$warmMs output=$baseOut")

                val overrideStressifier = UkrainianStressifier(null, overrides)
                val prepared = readerNarrationSegments(stressBlock.text, maxPoints = 500, overrideStressifier::stressify)
                check(prepared.size == 1 && prepared[0].contains("стари́й за́мок") && prepared[0].contains("ка́ва") && prepared[0].contains("му́дрий")) {
                    "Manual overrides failed in prepared segments: $prepared"
                }

                // 6. Save (WAV+IDX+READY) + cold offline playback seek to nonzero block + cold locator on repeated word.
                val sampleRate = 24_000
                val wavFile = File(lab.filesDir, "b14_ch0_offline.wav")
                val speakable = ch1.blocks.filter { it.isSpeakable }
                val targetBlock = speakable[2]
                writeSyntheticChapterAudio(wavFile, speakable.map { it.index }, sampleRate)
                val validated = checkNotNull(OfflineAudioCache.validate(wavFile, speakable.map { it.index })) {
                    "OfflineAudioCache.validate failed"
                }
                val targetEntry = validated.entries.first { it.blockIndex == targetBlock.index }
                check(targetEntry.startSample > 0L) { "Expected nonzero startSample for block ${targetBlock.index}" }

                val sawOffline = AtomicBoolean(false)
                val sawTargetBlock = AtomicBoolean(false)
                val sawEarlierBlock = AtomicBoolean(false)
                val failure = AtomicReference<String?>(null)
                val done = CountDownLatch(1)
                val expectedOffline = AppStrings.t(lab, "Офлайн-аудіо…", "Offline audio…")

                TtsPlaybackController(lab).use { controller ->
                    controller.listener = object : TtsPlaybackController.Listener {
                        override fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String) {
                            if (isPlaying && statusText == expectedOffline) sawOffline.set(true)
                        }
                        override fun onActiveBlockChanged(blockIndex: Int) {
                            if (blockIndex == targetBlock.index) sawTargetBlock.set(true)
                            else if (blockIndex < targetBlock.index) sawEarlierBlock.set(true)
                        }
                        override fun onChapterFinished(stopForSleepTimer: Boolean) { done.countDown() }
                        override fun onError(message: String) {
                            failure.set(message)
                            done.countDown()
                        }
                    }
                    val gen = controller.startFrom(
                        blocks = ch1.blocks,
                        startBlockIndex = targetBlock.index,
                        offlineWavFile = wavFile,
                        requireFocusGrant = false,
                        bookLanguage = meta.language,
                    )
                    check(gen > 0L) { "Offline playback failed to start" }
                    check(done.await(15, TimeUnit.SECONDS)) { "Offline playback did not complete in 15s" }
                }
                check(failure.get() == null) { "Offline playback error: ${failure.get()}" }
                check(sawOffline.get()) { "Did not enter offline playback mode" }
                check(sawTargetBlock.get()) { "Did not seek to target nonzero block ${targetBlock.index}" }
                check(!sawEarlierBlock.get()) { "Unexpectedly played block before target ${targetBlock.index}" }

                // Cold locator round-trip on 2nd occurrence of repeated word "Shadow Step".
                val firstPos = dialogueBlock.text.indexOf("Shadow Step")
                val secondPos = dialogueBlock.text.indexOf("Shadow Step", firstPos + 1)
                check(secondPos > firstPos)
                val loc = PublicationLocatorResolver.capture(
                    publicationId = "pub-b14-avd",
                    contentSha256 = "sha-b14-avd",
                    spine = meta.spine,
                    spineIndex = 0,
                    blocks = ch1.blocks,
                    blockIndex = dialogueBlock.index,
                    startOffset = secondPos,
                    endOffset = secondPos + "Shadow Step".length,
                )
                val restored = checkNotNull(PublicationLocator.fromJson(loc.toJson()))
                val resolved = PublicationLocatorResolver.resolve(restored, "pub-b14-avd", "sha-b14-avd", meta.spine) { ch1.blocks }
                check(resolved is LocatorResolution.Exact && resolved.startOffset == secondPos) {
                    "Cold locator failed on repeated word: $resolved"
                }
            }
        } finally {
            File(context.cacheDir, "b14-mixed-routing").deleteRecursively()
            context.deleteSharedPreferences("${NAMESPACE}holos_reader_prefs")
            context.deleteSharedPreferences("${NAMESPACE}reader_server")
        }
    }

    private fun writeSyntheticChapterAudio(wavFile: File, blockIds: List<Int>, sampleRate: Int) {
        val samplesPerBlock = sampleRate / 10
        val totalSamples = samplesPerBlock * blockIds.size
        val dataBytes = totalSamples * 2
        val tmpWav = File(wavFile.path + ".part")
        RandomAccessFile(tmpWav, "rw").use { raf ->
            raf.setLength(0)
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
            hdr.putInt(36 + dataBytes)
            hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
            hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
            hdr.putInt(16)
            hdr.putShort(1)
            hdr.putShort(1)
            hdr.putInt(sampleRate)
            hdr.putInt(sampleRate * 2)
            hdr.putShort(2)
            hdr.putShort(16)
            hdr.put("data".toByteArray(Charsets.US_ASCII))
            hdr.putInt(dataBytes)
            raf.write(hdr.array())
            val blockBuf = ByteArray(samplesPerBlock * 2)
            for (k in blockIds.indices) {
                raf.write(blockBuf)
            }
            raf.fd.sync()
        }
        val entries = blockIds.mapIndexed { idx, blockId ->
            OfflineAudioCache.BlockEntry(blockId, idx.toLong() * samplesPerBlock, samplesPerBlock.toLong())
        }
        OfflineAudioCache.publishAtomically(tmpWav, entries, sampleRate, dataBytes.toLong(), wavFile)
    }

    private fun writeMixedEpub(targetFile: File) {
        val containerXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent()
        val opfXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">urn:uuid:b14-avd-mixed</dc:identifier>
                <dc:title>B14 Mixed UK/EN AVD Fixture</dc:title>
                <dc:creator>HolosReader QA</dc:creator>
                <dc:language>uk</dc:language>
              </metadata>
              <manifest>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="ch1"/>
                <itemref idref="ch2"/>
              </spine>
            </package>
        """.trimIndent()
        val ch1Xhtml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="uk" dir="ltr">
            <body>
              <h1>Розділ 1: Змішана маршрутизація</h1>
              <p>— Активуй <span xml:lang="en">Shadow Step</span> зараз! — крикнув він. — Повторюю: <span xml:lang="en">Shadow Step</span> працює, але <span xml:lang="en">Safe <span xml:lang="uk">режим</span> Mode</span> важливіший…</p>
              <p>Немаркований уривок: Система показала Level Up! Далі — «новий рівень», 15 жовтня, PDF та USB.</p>
              <p>Біля дороги стояв старий замок, на столі була кава, а му́дрий майстер перевірив замок.</p>
              <p dir="rtl" lang="he">שלום Shadow Step 42</p>
            </body>
            </html>
        """.trimIndent()
        val ch2Xhtml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
            <body>
              <h1>Chapter 2: Unlabelled Resource</h1>
              <p>Unlabelled paragraph inheriting publication language without inline tags.</p>
            </body>
            </html>
        """.trimIndent()
        ZipOutputStream(FileOutputStream(targetFile)).use { zos ->
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mimeBytes)
            zos.closeEntry()
            fun add(path: String, text: String) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(text.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            add("META-INF/container.xml", containerXml)
            add("OEBPS/content.opf", opfXml)
            add("OEBPS/ch1.xhtml", ch1Xhtml)
            add("OEBPS/ch2.xhtml", ch2Xhtml)
        }
    }
}
