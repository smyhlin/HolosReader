package com.holos.reader.tts

import com.holos.reader.epub.EpubMediaOverlayParser
import com.holos.reader.epub.MediaOverlayDocument
import com.holos.reader.epub.ParsedChapter

/**
 * Pure policy for resolving where Authored Audio (EPUB Media Overlay) playback should start.
 */
object MediaOverlayStartTargetResolver {

    data class StartTarget(
        val clipIndex: Int,
        val audioPositionMs: Long?,
        val allowSkippableStart: Boolean = false,
        val usedResumeCheckpoint: Boolean = false,
    )

    /**
     * Resolves the start clip and optional audio offset for an idle Play tap or explicit block start.
     *
     * When [isPlainIdleResume] is true and [savedResume] matches [chapterIndex], points to a valid
     * clip in [doc], and corresponds to the unchanged reading block [blockIndex], the saved clip
     * and audio offset are preserved instead of collapsing back to the first clip of the paragraph.
     *
     * Intentional navigation (explicit "Play from here", seek, scrolled viewport to a different
     * block, different chapter, or stale/out-of-range checkpoint) bypasses the checkpoint.
     */
    fun resolveStartTarget(
        doc: MediaOverlayDocument,
        chapter: ParsedChapter,
        chapterIndex: Int,
        blockIndex: Int,
        skipNotes: Boolean,
        isPlainIdleResume: Boolean,
        savedResume: MediaOverlayResumeState?,
    ): StartTarget {
        if (isPlainIdleResume && savedResume != null && savedResume.chapterIndex == chapterIndex) {
            val savedClip = doc.clips.getOrNull(savedResume.clipIndex)
            if (savedClip != null && (!skipNotes || !savedClip.isSkippable)) {
                val resolvedTarget = EpubMediaOverlayParser.resolveClipInChapter(savedClip, chapter, doc.spineIndex, doc.spineHref)
                val unchangedReadingPosition = resolvedTarget == null || resolvedTarget.blockIndex == blockIndex
                if (unchangedReadingPosition) {
                    val clampedPos = savedResume.audioPositionMs.takeIf { it >= 0L }
                    return StartTarget(
                        clipIndex = savedClip.index,
                        audioPositionMs = clampedPos,
                        allowSkippableStart = savedClip.isSkippable,
                        usedResumeCheckpoint = true,
                    )
                }
            }
        }

        val matchingClip = EpubMediaOverlayParser.findClipForBlock(
            doc = doc,
            chapter = chapter,
            blockIndex = blockIndex,
            includeSkippable = !skipNotes,
        )
        return StartTarget(
            clipIndex = matchingClip?.index ?: 0,
            audioPositionMs = null,
            allowSkippableStart = false,
            usedResumeCheckpoint = false,
        )
    }
}
