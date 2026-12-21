package com.holos.reader.tts

import com.holos.reader.epub.EpubMediaOverlayParser
import com.holos.reader.epub.MediaOverlayDocument
import com.holos.reader.epub.ParsedChapter

/**
 * Pure policy for resolving where Authored Audio (EPUB Media Overlay) playback should start.
 */
object MediaOverlayStartTargetResolver {

    enum class UnavailableReason {
        UNMAPPED_BLOCK,
        NO_PLAYABLE_CLIPS,
    }

    sealed class Resolution {
        data class Play(
            val clipIndex: Int,
            val audioPositionMs: Long?,
            val allowSkippableStart: Boolean = false,
            val usedResumeCheckpoint: Boolean = false,
        ) : Resolution()

        data class Unavailable(
            val reason: UnavailableReason,
            val nextEligibleClipIndex: Int? = null,
        ) : Resolution()
    }

    /**
     * Resolves the start clip and optional audio offset for an idle Play tap or explicit block start.
     *
     * - When [isPlainIdleResume] is true and [savedResume] matches [chapterIndex], points to a valid
     *   playable clip in [doc], and corresponds to the unchanged reading block [blockIndex], the saved
     *   clip and audio offset are preserved instead of collapsing back to the first clip of the paragraph.
     * - When [isPlainIdleResume] is false (explicit "Play from here" or block seek):
     *   - If the selected block has a recorded clip (including a skippable note), plays that clip
     *     (with `allowSkippableStart = true` for an explicitly selected note).
     *   - If the selected block has no recorded clip (bridge or trailing unmapped paragraph), returns
     *     [Resolution.Unavailable] with [UnavailableReason.UNMAPPED_BLOCK] and the optional next eligible
     *     clip strictly after [blockIndex], NEVER rewinding to clip 0.
     * - When [isPlainIdleResume] is true and no saved checkpoint applies, finds the matching clip for
     *   [blockIndex] or the first eligible clip in [doc]; if all clips are excluded (note-only overlay
     *   with [skipNotes] enabled), returns [Resolution.Unavailable] with [UnavailableReason.NO_PLAYABLE_CLIPS].
     */
    fun resolveStartTarget(
        doc: MediaOverlayDocument,
        chapter: ParsedChapter,
        chapterIndex: Int,
        blockIndex: Int,
        skipNotes: Boolean,
        isPlainIdleResume: Boolean,
        savedResume: MediaOverlayResumeState?,
        isChapterEntry: Boolean = false,
    ): Resolution {
        if (doc.clips.isEmpty()) {
            return Resolution.Unavailable(UnavailableReason.NO_PLAYABLE_CLIPS)
        }

        if (isChapterEntry) {
            val firstPlayable = EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, 0, skipNotes)
                ?: return Resolution.Unavailable(UnavailableReason.NO_PLAYABLE_CLIPS)
            return Resolution.Play(
                clipIndex = firstPlayable,
                audioPositionMs = null,
                allowSkippableStart = false,
                usedResumeCheckpoint = false,
            )
        }

        if (isPlainIdleResume && savedResume != null && savedResume.chapterIndex == chapterIndex) {
            val savedClip = doc.clips.getOrNull(savedResume.clipIndex)
            if (savedClip != null && (!skipNotes || !savedClip.isSkippable)) {
                val resolvedTarget = EpubMediaOverlayParser.resolveClipInChapter(
                    savedClip,
                    chapter,
                    doc.spineIndex,
                    doc.spineHref,
                )
                val clampedPos = savedResume.audioPositionMs.takeIf { it >= 0L }
                if (resolvedTarget != null) {
                    if (resolvedTarget.blockIndex == blockIndex) {
                        return Resolution.Play(
                            clipIndex = savedClip.index,
                            audioPositionMs = clampedPos,
                            allowSkippableStart = savedClip.isSkippable,
                            usedResumeCheckpoint = true,
                        )
                    }
                } else {
                    val matchingCurrentBlock = EpubMediaOverlayParser.findClipForBlock(
                        doc = doc,
                        chapter = chapter,
                        blockIndex = blockIndex,
                        includeSkippable = !skipNotes,
                    )
                    if (matchingCurrentBlock != null) {
                        return Resolution.Play(
                            clipIndex = matchingCurrentBlock.index,
                            audioPositionMs = null,
                            allowSkippableStart = false,
                            usedResumeCheckpoint = false,
                        )
                    }
                    return Resolution.Play(
                        clipIndex = savedClip.index,
                        audioPositionMs = clampedPos,
                        allowSkippableStart = savedClip.isSkippable,
                        usedResumeCheckpoint = true,
                    )
                }
            }
        }

        if (!isPlainIdleResume) {
            // Explicit paragraph selection ("Play from here" / block seek).
            val exactClip = EpubMediaOverlayParser.findClipForBlock(
                doc = doc,
                chapter = chapter,
                blockIndex = blockIndex,
                includeSkippable = true,
            )
            if (exactClip != null) {
                return Resolution.Play(
                    clipIndex = exactClip.index,
                    audioPositionMs = null,
                    allowSkippableStart = exactClip.isSkippable,
                    usedResumeCheckpoint = false,
                )
            }
            val nextEligibleAfter = doc.clips.firstOrNull { clip ->
                if (skipNotes && clip.isSkippable) return@firstOrNull false
                val target = EpubMediaOverlayParser.resolveClipInChapter(clip, chapter, doc.spineIndex, doc.spineHref)
                target != null && target.blockIndex > blockIndex
            }?.index
            return Resolution.Unavailable(
                reason = UnavailableReason.UNMAPPED_BLOCK,
                nextEligibleClipIndex = nextEligibleAfter,
            )
        }

        // Plain idle Play without a matching checkpoint: honor the current block if mapped,
        // otherwise advance to the next eligible clip or the first playable clip in the chapter.
        val matchingClip = EpubMediaOverlayParser.findClipForBlock(
            doc = doc,
            chapter = chapter,
            blockIndex = blockIndex,
            includeSkippable = !skipNotes,
        )
        if (matchingClip != null) {
            return Resolution.Play(
                clipIndex = matchingClip.index,
                audioPositionMs = null,
                allowSkippableStart = false,
                usedResumeCheckpoint = false,
            )
        }

        val forwardClip = doc.clips.firstOrNull { clip ->
            if (skipNotes && clip.isSkippable) return@firstOrNull false
            val target = EpubMediaOverlayParser.resolveClipInChapter(clip, chapter, doc.spineIndex, doc.spineHref)
            target != null && target.blockIndex >= blockIndex
        }?.index
        val fallbackIdx = forwardClip
            ?: EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, 0, skipNotes)
            ?: return Resolution.Unavailable(UnavailableReason.NO_PLAYABLE_CLIPS)

        return Resolution.Play(
            clipIndex = fallbackIdx,
            audioPositionMs = null,
            allowSkippableStart = false,
            usedResumeCheckpoint = false,
        )
    }

    /**
     * R737: Resolves the next/previous recorded paragraph clip during Authored Audio playback
     * (playing or paused), skipping unrecorded gaps and excluded skippable notes while staying
     * within the current chapter boundaries (returning null at outer edges).
     */
    fun resolveRelativeParagraphTarget(
        doc: MediaOverlayDocument,
        chapter: ParsedChapter,
        currentBlockIndex: Int,
        delta: Int,
        skipNotes: Boolean,
    ): Int? {
        if (delta == 0 || doc.clips.isEmpty()) return null
        if (delta > 0) {
            return doc.clips.firstOrNull { clip ->
                if (skipNotes && clip.isSkippable) return@firstOrNull false
                val target = EpubMediaOverlayParser.resolveClipInChapter(clip, chapter, doc.spineIndex, doc.spineHref)
                target != null && target.blockIndex > currentBlockIndex
            }?.index
        } else {
            var prevBlock: Int? = null
            var prevBlockFirstClip: Int? = null
            for (clip in doc.clips) {
                if (skipNotes && clip.isSkippable) continue
                val target = EpubMediaOverlayParser.resolveClipInChapter(clip, chapter, doc.spineIndex, doc.spineHref)
                    ?: continue
                if (target.blockIndex < currentBlockIndex) {
                    if (prevBlock == null || target.blockIndex > prevBlock) {
                        prevBlock = target.blockIndex
                        prevBlockFirstClip = clip.index
                    }
                }
            }
            return prevBlockFirstClip
        }
    }
}
