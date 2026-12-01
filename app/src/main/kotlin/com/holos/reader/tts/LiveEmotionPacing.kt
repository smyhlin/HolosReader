package com.holos.reader.tts

import com.holos.reader.epub.ReaderBlock
import com.holos.tts.UkrainianEmotion
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Best-effort paragraph pacing. The producer only reads finished decisions. */
internal class LiveEmotionPacing(
    private val executor: Executor,
    private val cancelled: () -> Boolean,
    private val diagnosticSession: Long = 0L,
    private val isWarm: () -> Boolean = { true },
    private val canStartColdInit: () -> Boolean = { true },
    private val classify: (String) -> UkrainianEmotion?,
) : AutoCloseable {
    private val cache = LinkedHashMap<String, UkrainianEmotion>(16, 0.75f, true)
    private val inFlight = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val unavailable = AtomicBoolean(false)

    fun readyEmotion(text: String): UkrainianEmotion? =
        synchronized(cache) {
            if (closed.get() || cancelled()) null else cache[text]
        }

    fun isUnavailable(): Boolean = unavailable.get()

    fun prefetchNext(
        blocks: List<ReaderBlock>,
        currentIndex: Int,
        endInclusive: Int,
        stillRelevant: () -> Boolean,
    ) {
        val next = (currentIndex + 1..endInclusive.coerceAtMost(blocks.lastIndex))
            .firstOrNull { blocks[it].isSpeakable } ?: return
        prefetch(listOf(blocks[next].text), stillRelevant)
    }

    fun prefetch(texts: List<String>, stillRelevant: () -> Boolean = { true }) {
        if (shouldStop() || !stillRelevant()) return
        if (!inFlight.compareAndSet(false, true)) return
        val text = synchronized(cache) {
            texts.firstOrNull { it.isNotBlank() && it !in cache }
        }
        if (text == null) {
            inFlight.set(false)
            return
        }
        val submitted = if (TtsDiagnostics.ENABLED && diagnosticSession != 0L) TtsDiagnostics.now() else 0L
        try {
            executor.execute {
                if (TtsDiagnostics.ENABLED && submitted != 0L) TtsDiagnostics.enter(diagnosticSession, submitted)
                try {
                    if (shouldStop() || !stillRelevant()) return@execute
                    if (!isWarm() && !canStartColdInit()) return@execute
                    if (shouldStop() || !stillRelevant()) return@execute
                    val emotion = classify(text)
                    synchronized(cache) {
                        if (shouldStop() || !stillRelevant()) return@execute
                        if (emotion == null) {
                            // Avoid repeatedly loading a missing or failed model in this session.
                            unavailable.set(true)
                        } else {
                            cache[text] = emotion
                            if (cache.size > MAX_CACHED_PARAGRAPHS) {
                                val oldest = cache.entries.iterator()
                                oldest.next()
                                oldest.remove()
                            }
                        }
                    }
                } finally {
                    inFlight.set(false)
                    if (TtsDiagnostics.ENABLED && submitted != 0L) {
                        TtsDiagnostics.finish(TtsTraceStage.EMOTION_ASYNC, submitted)
                        TtsDiagnostics.leave()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // A previous playback generation may still be finishing one native inference.
            inFlight.set(false)
        }
    }

    override fun close() {
        closed.set(true)
        synchronized(cache) { cache.clear() }
    }

    private fun shouldStop(): Boolean = closed.get() || unavailable.get() || cancelled()

    private companion object {
        const val MAX_CACHED_PARAGRAPHS = 96
    }
}
