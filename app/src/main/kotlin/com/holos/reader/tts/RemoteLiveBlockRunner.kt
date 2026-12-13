package com.holos.reader.tts

import com.holos.reader.epub.ReaderBlock
import com.holos.reader.remote.ReaderRequestCancellation

/**
 * Deterministic, generation-guarded block streaming loop for remote live narration (#152).
 * Enforces strict generation/cancellation checks before every emitted audio chunk and block
 * boundary so stale generations are dropped and completed blocks are never duplicated or skipped.
 */
internal object RemoteLiveBlockRunner {
    fun run(
        generation: Long,
        isCurrent: (Long) -> Boolean,
        consentStillCurrent: () -> Boolean,
        cancel: ReaderRequestCancellation,
        blocks: List<ReaderBlock>,
        startIdx: Int,
        sampleRate: Int,
        abLoopBounds: () -> Pair<Int, Int>,
        streamBlock: (
            blockIndex: Int,
            block: ReaderBlock,
            feed: (FloatArray) -> Unit,
            setPauseMs: (Int) -> Unit,
        ) -> Boolean,
        onAudio: (blockIndex: Int, samples: FloatArray) -> Unit,
        onBlockComplete: (blockIndex: Int, speechFrames: Long, pause: FloatArray) -> Unit,
        onChapterEnd: () -> Unit,
    ) {
        val allowedSpokenIds = NarrationPlan.spokenBlockIds(blocks).toHashSet().apply {
            val startBlock = blocks.getOrNull(startIdx)
            if (startBlock != null && startBlock.type == com.holos.reader.epub.BlockType.FOOTNOTE && startBlock.isSpeakable) {
                add(startIdx)
            }
        }
        var i = startIdx
        while (i < blocks.size && isCurrent(generation)) {
            val block = blocks[i]
            if (i in allowedSpokenIds) {
                var speechFrames = 0L
                var pauseMs = 260
                fun feed(pcm: FloatArray) {
                    cancel.check()
                    if (!isCurrent(generation)) return
                    check(consentStillCurrent())
                    if (pcm.isEmpty()) return
                    speechFrames += pcm.size
                    onAudio(i, pcm)
                }
                val delivered = streamBlock(i, block, ::feed) { pauseMs = it }
                if (!delivered || !isCurrent(generation)) return
                if (speechFrames > 0L) {
                    val pause = FloatArray(sampleRate * pauseMs / 1000)
                    onBlockComplete(i, speechFrames, pause)
                }
            }
            val (loopStart, loopEnd) = abLoopBounds()
            i = if (loopStart in blocks.indices && loopEnd >= loopStart && i >= loopEnd &&
                (loopStart..loopEnd.coerceAtMost(blocks.lastIndex)).any { it in allowedSpokenIds }
            ) loopStart else i + 1
        }
        if (isCurrent(generation)) onChapterEnd()
    }
}
