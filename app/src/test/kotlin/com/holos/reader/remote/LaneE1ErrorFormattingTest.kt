package com.holos.reader.remote

import com.holos.reader.tts.formatRemotePlayErrorDetail
import com.holos.reader.tts.resolveMeteredPcmConsentResumeBlock
import com.holos.reader.ui.formatVoicePreviewError
import com.holos.reader.ui.shouldApplyMeteredPcmConsent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaneE1ErrorFormattingTest {
    private val en: (String, String) -> String = { _, enText -> enText }
    private val uk: (String, String) -> String = { ukText, _ -> ukText }

    @Test
    fun adaptiveVoiceUnavailable422ReportsVoiceCatalogGuidanceNotPacingOrConnectivity() {
        val err = ReaderApiException(
            problem = ReaderApiProblem.ADAPTIVE_UNAVAILABLE,
            httpStatus = 422,
            errorCode = "adaptive_voice_unavailable",
        )
        for (emotionActive in listOf(false, true)) {
            val enMsg = formatRemotePlayErrorDetail(err, emotionActive = emotionActive, tr = en)
            assertTrue(enMsg.contains("adaptive voice", ignoreCase = true))
            assertTrue(enMsg.contains("catalog", ignoreCase = true))
            assertFalse("Must not blame short prepared blocks", enMsg.contains("short prepared blocks", ignoreCase = true))
            assertFalse("Must not blame generic connectivity", enMsg.contains("Check your connection", ignoreCase = true))

            val ukMsg = formatRemotePlayErrorDetail(err, emotionActive = emotionActive, tr = uk)
            assertTrue(ukMsg.contains("адаптивний голос", ignoreCase = true))
            assertTrue(ukMsg.contains("каталог", ignoreCase = true))
            assertFalse(ukMsg.contains("короткі підготовлені блоки", ignoreCase = true))
        }
    }

    @Test
    fun audioAddonUnavailable422ReportsFlashSrGuidanceInPlayAndSaveAudio() {
        val err = ReaderApiException(
            problem = ReaderApiProblem.AUDIO_ADDON_UNAVAILABLE,
            httpStatus = 422,
            errorCode = "audio_addon_unavailable",
        )
        for (emotionActive in listOf(false, true)) {
            val playEn = formatRemotePlayErrorDetail(err, emotionActive = emotionActive, tr = en)
            assertTrue(playEn.contains("FlashSR"))
            assertTrue(playEn.contains("Settings", ignoreCase = true))
            assertFalse(playEn.contains("short prepared blocks", ignoreCase = true))

            val playUk = formatRemotePlayErrorDetail(err, emotionActive = emotionActive, tr = uk)
            assertTrue(playUk.contains("FlashSR"))
            assertTrue(playUk.contains("налаштуваннях", ignoreCase = true))

            val saveFailure = ReaderSaveException(ReaderSaveStage.SUBMIT, ReaderSaveProblem.API, api = err)
            val saveEn = formatRemoteSaveErrorMessage(english = true, failure = saveFailure, emotion = emotionActive)
            assertTrue(saveEn.contains("FlashSR"))
            assertTrue(saveEn.contains("Settings", ignoreCase = true))
            assertFalse(saveEn.contains("Emotion Pacing", ignoreCase = true))

            val saveUk = formatRemoteSaveErrorMessage(english = false, failure = saveFailure, emotion = emotionActive)
            assertTrue(saveUk.contains("FlashSR"))
            assertTrue(saveUk.contains("налаштуваннях", ignoreCase = true))
        }
    }

    @Test
    fun noSpeech422ExplainsServerVoiceProducedNoSpeechDuringLivePlay() {
        val err = ReaderApiException(
            problem = ReaderApiProblem.NO_SPEECH,
            httpStatus = 422,
            errorCode = "no_speech",
        )
        for (emotionActive in listOf(false, true)) {
            val playEn = formatRemotePlayErrorDetail(err, emotionActive = emotionActive, tr = en)
            assertTrue(playEn.contains("no speech", ignoreCase = true))
            assertTrue(playEn.contains("voice", ignoreCase = true))
            assertFalse(playEn.contains("short prepared blocks", ignoreCase = true))

            val playUk = formatRemotePlayErrorDetail(err, emotionActive = emotionActive, tr = uk)
            assertTrue(playUk.contains("не створив мовлення", ignoreCase = true))
            assertTrue(playUk.contains("голос", ignoreCase = true))
        }

        // Control: unknown 422 SERVER error with emotionActive still reports Emotion Pacing short-block guidance
        val unknown422 = ReaderApiException(ReaderApiProblem.SERVER, httpStatus = 422, errorCode = "block_too_long")
        val pacingEn = formatRemotePlayErrorDetail(unknown422, emotionActive = true, tr = en)
        assertTrue(pacingEn.contains("short prepared blocks", ignoreCase = true))
    }

    @Test
    fun stageUnavailableAndEmotionReceiptFailedReportSpecificSaveAudioGuidance() {
        val stageFailure = ReaderSaveException(
            ReaderSaveStage.POLL,
            ReaderSaveProblem.JOB_STOPPED,
            jobFailure = ReaderJobFailure.STAGE_UNAVAILABLE,
        )
        val stageEn = formatRemoteSaveErrorMessage(english = true, failure = stageFailure)
        assertTrue(stageEn.contains("temporary job storage", ignoreCase = true))
        assertTrue(stageEn.contains("permissions", ignoreCase = true))
        val stageUk = formatRemoteSaveErrorMessage(english = false, failure = stageFailure)
        assertTrue(stageUk.contains("Тимчасове сховище", ignoreCase = true))
        assertTrue(stageUk.contains("права", ignoreCase = true))

        val receiptFailure = ReaderSaveException(
            ReaderSaveStage.POLL,
            ReaderSaveProblem.JOB_STOPPED,
            jobFailure = ReaderJobFailure.EMOTION_RECEIPT_FAILED,
        )
        val receiptEn = formatRemoteSaveErrorMessage(english = true, failure = receiptFailure, emotion = true)
        assertTrue(receiptEn.contains("Dynamic Emotions", ignoreCase = true))
        assertTrue(receiptEn.contains("verify", ignoreCase = true))
        val receiptUk = formatRemoteSaveErrorMessage(english = false, failure = receiptFailure, emotion = true)
        assertTrue(receiptUk.contains("динамічних емоцій", ignoreCase = true))
        assertTrue(receiptUk.contains("підтвердити", ignoreCase = true))
    }

    @Test
    fun serverVoicePreviewErrorsShowLocalizedGuidanceNeverRawEnumNames() {
        val allProblems = ReaderApiProblem.entries
        for (problem in allProblems) {
            val err = ReaderApiException(problem, httpStatus = 400)
            val enMsg = formatVoicePreviewError(err, en)
            val ukMsg = formatVoicePreviewError(err, uk)
            assertFalse("EN preview message must not leak raw enum ${problem.name}: $enMsg", enMsg.contains(problem.name))
            assertFalse("UK preview message must not leak raw enum ${problem.name}: $ukMsg", ukMsg.contains(problem.name))
        }

        val authEn = formatVoicePreviewError(ReaderApiException(ReaderApiProblem.AUTHENTICATION, 401), en)
        assertTrue(authEn.contains("token", ignoreCase = true))
        val authUk = formatVoicePreviewError(ReaderApiException(ReaderApiProblem.AUTHENTICATION, 401), uk)
        assertTrue(authUk.contains("токен", ignoreCase = true))

        val recipeEn = formatVoicePreviewError(ReaderApiException(ReaderApiProblem.RECIPE_CHANGED, 412), en)
        assertTrue(recipeEn.contains("Refresh", ignoreCase = true))
        val recipeUk = formatVoicePreviewError(ReaderApiException(ReaderApiProblem.RECIPE_CHANGED, 412), uk)
        assertTrue(recipeUk.contains("Оновіть", ignoreCase = true))

        val genericEn = formatVoicePreviewError(IllegalStateException("boom"), en)
        assertTrue(genericEn.contains("preview", ignoreCase = true))
        assertFalse(genericEn.contains("boom"))
        val genericUk = formatVoicePreviewError(IllegalStateException("boom"), uk)
        assertTrue(genericUk.contains("прев’ю", ignoreCase = true))
        assertFalse(genericUk.contains("boom"))
    }

    @Test
    fun meteredPcmConsentUsesConfirmedAudibleAnchorAndRejectsStaleChapterOrGeneration() {
        // Before any frame plays audibly, resume anchor falls back to startBlock
        assertEquals(4, resolveMeteredPcmConsentResumeBlock(startBlock = 4, confirmedAudibleBlock = -1))
        // Once block 0 has played audibly (even if producer already advanced to block 2), resume at confirmed block 0
        assertEquals(0, resolveMeteredPcmConsentResumeBlock(startBlock = 0, confirmedAudibleBlock = 0))
        assertEquals(5, resolveMeteredPcmConsentResumeBlock(startBlock = 4, confirmedAudibleBlock = 5))

        // Stale dialog invalidation on chapter or playback session generation change
        assertTrue(shouldApplyMeteredPcmConsent(dialogChapter = 2, currentChapter = 2, dialogGeneration = 7L, currentGeneration = 7L))
        assertFalse(shouldApplyMeteredPcmConsent(dialogChapter = 2, currentChapter = 3, dialogGeneration = 7L, currentGeneration = 7L))
        assertFalse(shouldApplyMeteredPcmConsent(dialogChapter = 2, currentChapter = 2, dialogGeneration = 7L, currentGeneration = 8L))
    }
}
