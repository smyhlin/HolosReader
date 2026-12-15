package com.holos.reader.test

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.holos.reader.epub.BookDatabaseInstrumentedTests
import com.holos.reader.epub.LibraryCollectionsSeriesInstrumentedTests
import com.holos.reader.epub.PortableBackupRecoveryInstrumentedTests
import com.holos.reader.epub.PreferenceUpgradeInstrumentedTests
import com.holos.reader.epub.BookSearchInstrumentedTests
import com.holos.reader.epub.BookmarkNoteRestoreRemappingInstrumentedTests
import com.holos.reader.epub.MediaOverlayAndDaisyInstrumentedTests
import com.holos.reader.epub.XhtmlTypographyRtlInstrumentedTests
import com.holos.reader.opds.OpdsInstrumentedTests
import com.holos.reader.remote.ReaderServerInstrumentedTests
import com.holos.reader.remote.ReaderExternalAdaptiveInstrumentedTest
import com.holos.reader.remote.ReaderNarrationControlsInstrumentedTest
import com.holos.reader.remote.ReaderExternalOfflineSeek
import com.holos.reader.remote.ReaderExternalEmotionLab
import com.holos.reader.remote.ReaderOpusLiveInstrumentedTests
import com.holos.reader.remote.ReaderSyncInstrumentedTests
import com.holos.reader.remote.RealServerTimingE2eInstrumentedTest
import com.holos.reader.remote.RemoteLatencyTraceInstrumentedTest
import com.holos.reader.remote.TimingSidecarSaveAndReopenInstrumentedTest
import com.holos.reader.tts.AccelMatrixInstrumentedTests
import com.holos.reader.tts.LiteRtRuntime
import com.holos.reader.tts.MixedLanguageRoutingInstrumentedTests
import com.holos.reader.audiobook.LocalAudiobookInstrumentedTests
import com.holos.reader.tts.NarrationExportInstrumentedTests
import com.holos.reader.ui.FixedLayoutAndPdfEvaluationInstrumentedTests
import com.holos.reader.ui.ReaderCustomPaletteBackgroundInstrumentedTests
import com.holos.reader.ui.ReaderFontsThemeGalleryInstrumentedTests
import com.holos.reader.ui.ReaderModalInstrumentedTests
import com.holos.reader.ui.PrivateVoiceUploadInstrumentedTests
import com.holos.reader.ui.Fb2ReaderInstrumentedTests
import com.holos.reader.ui.PaginatedAndEInkInstrumentedTests
import com.holos.reader.ui.ReaderChapterSwipeInstrumentedTests
import com.holos.reader.ui.ReaderNavigationInstrumentedTests
import com.holos.reader.ui.ReadingRulerAndDialogueInstrumentedTests
import com.holos.reader.ui.ReaderServerDialogInstrumentedTests
import com.holos.reader.ui.VoiceParityServerModeInstrumentedTest
import com.holos.reader.ui.HtmlImportInstrumentedTests
import com.holos.reader.ui.MarkdownImportInstrumentedTests
import com.holos.reader.ui.RtfImportInstrumentedTests
import com.holos.reader.ui.TxtImportInstrumentedTests
import com.holos.reader.ui.DictionaryGlossaryInstrumentedTests
import com.holos.reader.ui.PlayerControlsInstrumentedTests
import com.holos.reader.ui.PlayerLayoutInstrumentedTests
import com.holos.reader.ui.PlayerRateInstrumentedTests
import com.holos.reader.ui.SettingsAccessibilityInstrumentedTests
import com.holos.reader.update.UpdateHandoffInstrumentedTests
import com.reader.chapterpull.ChapterPullInstrumentedTests
import com.holos.reader.web.SerialUpdatesInstrumentedTests
import java.io.PrintWriter
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import java.io.StringWriter

/** Framework-only runner: reports Android's standard per-test instrumentation status protocol. */
class RegressionInstrumentation : Instrumentation() {
    private var verifyLiteRt = false
    private var verifyQnn = false
    private var verifyAccelMatrix = false
    private var liteRtBundleDir: String? = null
    private var liteRtDownload = false
    private var qnnDownloadModel = false
    private var externalNsd: Pair<String, String>? = null
    private var externalAdaptive: Pair<String, String?>? = null
    private var emotionLab: String? = null
    private var stageOffline: Boolean = false
    private var verifyOffline: Boolean = false
    private var expectFlash: Boolean = false
    private var expectCombined: Boolean = false
    private var fixtureCa: String? = null
    private var externalOpusOrigin: String? = null
    private var externalNarrationControlsOrigin: String? = null
    private var externalNarrationControlsToken: String? = null
    private var g09VoiceParityOrigin: String? = null
    private var g09VoiceParityToken: String? = null
    private var externalOpusToken: String? = null
    private var testFilter: String? = null
    private var unsupportedClassArg: String? = null
    private var externalOpdsOrigin: String? = null
    private var externalOpdsUser: String? = null
    private var externalOpdsPass: String? = null
    private var externalOpdsExpiredPass: String? = null
    private var externalOpdsDropUrl: String? = null
    private var w11BenchmarkEpub: String? = null
    private var w11BenchmarkRuns: Int = 3
    private var w11DamagedEpub: String? = null
    private var w11SearchOnly: Boolean = false
    private var stageTxtE2e: Boolean = false
    private var verifyTxtE2e: Boolean = false
    private var stageHtmlE2e: Boolean = false
    private var verifyHtmlE2e: Boolean = false
    private var stageRtfE2e: Boolean = false
    private var verifyRtfE2e: Boolean = false
    private var c12SyncPhase: String? = null
    private var c12SyncOrigin: String? = null
    private var c12SyncToken: String? = null
    private var externalDictionaryOrigin: String? = null
    private var externalDictionaryToken: String? = null
    private var stageBookmarkReopen: Boolean = false
    private var verifyBookmarkReopen: Boolean = false
    private var stageC02Upgrade: Boolean = false
    private var verifyC02Upgrade: Boolean = false
    private var realTimingPhase: String? = null
    private var realTimingOrigin: String? = null
    private var realTimingToken: String? = null
    private var realTimingExpectFlashSr: Boolean = false
    private var realTimingUseOpus: Boolean = false
    private var realTimingPreviousServerReachable: Boolean = false
    private var realTimingTag: String = "24k"

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        verifyLiteRt = arguments?.getString("verify_litert") == "true"
        verifyQnn = arguments?.getString("verify_qnn") == "true"
        verifyAccelMatrix = arguments?.getString("verify_accel_matrix") == "true"
        liteRtBundleDir = arguments?.getString("litert_bundle_dir")
        liteRtDownload = arguments?.getString("litert_download") == "true"
        qnnDownloadModel = arguments?.getString("qnn_download_model") == "true"
        val name = arguments?.getString("externalNsdName")
        val origin = arguments?.getString("externalNsdOrigin")
        if (!name.isNullOrEmpty() && !origin.isNullOrEmpty()) externalNsd = name to origin
        arguments?.getString("externalAdaptiveOrigin")?.takeIf { it.isNotBlank() }?.let {
            externalAdaptive = it to arguments?.getString("externalAdaptiveLegacyOrigin")
        }
        emotionLab = arguments?.getString("externalEmotionLabOrigin")
        stageOffline = arguments?.getString("stageOfflineSeek") == "yes"
        verifyOffline = arguments?.getString("verifyOfflineSeek") == "yes"
        expectFlash = arguments?.getString("expectFlashSr") == "yes"
        expectCombined = arguments?.getString("expectAdaptiveFlashSr") == "yes"
        fixtureCa = arguments?.getString("externalAdaptiveCaDer")
        externalOpusOrigin = arguments?.getString("externalOpusOrigin")?.takeIf { it.isNotBlank() }
        externalNarrationControlsOrigin = arguments?.getString("externalNarrationControlsOrigin")?.takeIf { it.isNotBlank() }
        externalNarrationControlsToken = arguments?.getString("externalNarrationControlsToken")?.takeIf { it.isNotBlank() }
        g09VoiceParityOrigin = arguments?.getString("g09VoiceParityOrigin")?.takeIf { it.isNotBlank() }
        g09VoiceParityToken = arguments?.getString("g09VoiceParityToken")?.takeIf { it.isNotBlank() }
        externalOpusToken = arguments?.getString("externalOpusToken")?.takeIf { it.isNotBlank() }
        externalDictionaryOrigin = arguments?.getString("externalDictionaryOrigin")?.takeIf { it.isNotBlank() }
        externalDictionaryToken = arguments?.getString("externalDictionaryToken")?.takeIf { it.isNotBlank() }
        testFilter = arguments?.getString("testFilter")?.takeIf { it.isNotBlank() }
        unsupportedClassArg = arguments?.getString("class")?.takeIf { it.isNotBlank() }
        externalOpdsOrigin = arguments?.getString("externalOpdsOrigin")?.takeIf { it.isNotBlank() }
        externalOpdsUser = arguments?.getString("externalOpdsUser")?.takeIf { it.isNotBlank() }
        externalOpdsPass = arguments?.getString("externalOpdsPass")?.takeIf { it.isNotBlank() }
        externalOpdsExpiredPass = arguments?.getString("externalOpdsExpiredPass")?.takeIf { it.isNotBlank() }
        externalOpdsDropUrl = arguments?.getString("externalOpdsDropUrl")?.takeIf { it.isNotBlank() }
        w11BenchmarkEpub = arguments?.getString("w11BenchmarkEpub")?.takeIf { it.isNotBlank() }
        w11BenchmarkRuns = arguments?.getString("w11BenchmarkRuns")?.toIntOrNull()?.coerceIn(1, 10) ?: 3
        w11DamagedEpub = arguments?.getString("w11DamagedEpub")?.takeIf { it.isNotBlank() }
        w11SearchOnly = arguments?.getString("w11SearchOnly") == "yes"
        stageTxtE2e = arguments?.getString("stageTxtE2e") == "yes"
        verifyTxtE2e = arguments?.getString("verifyTxtE2e") == "yes"
        stageHtmlE2e = arguments?.getString("stageHtmlE2e") == "yes"
        verifyHtmlE2e = arguments?.getString("verifyHtmlE2e") == "yes"
        stageRtfE2e = arguments?.getString("stageRtfE2e") == "yes"
        verifyRtfE2e = arguments?.getString("verifyRtfE2e") == "yes"
        c12SyncPhase = arguments?.getString("c12SyncPhase")?.takeIf { it.isNotBlank() }
        c12SyncOrigin = arguments?.getString("c12SyncOrigin")?.takeIf { it.isNotBlank() }
        c12SyncToken = arguments?.getString("c12SyncToken")?.takeIf { it.isNotBlank() }
        stageBookmarkReopen = arguments?.getString("stageBookmarkReopen") == "yes"
        verifyBookmarkReopen = arguments?.getString("verifyBookmarkReopen") == "yes"
        stageC02Upgrade = arguments?.getString("stageC02Upgrade") == "yes"
        verifyC02Upgrade = arguments?.getString("verifyC02Upgrade") == "yes"
        realTimingPhase = arguments?.getString("realTimingPhase")?.takeIf { it.isNotBlank() }
        realTimingOrigin = arguments?.getString("realTimingOrigin")?.takeIf { it.isNotBlank() }
        realTimingToken = arguments?.getString("realTimingToken")?.takeIf { it.isNotBlank() }
        realTimingExpectFlashSr = arguments?.getString("realTimingExpectFlashSr") == "yes"
        realTimingUseOpus = arguments?.getString("realTimingUseOpus") == "yes"
        realTimingPreviousServerReachable = arguments?.getString("realTimingPreviousServerReachable") == "true"
        realTimingTag = arguments?.getString("realTimingTag")?.takeIf { it.isNotBlank() } ?: "24k"
        start()
    }

    override fun onStart() {
        data class Case(val suiteName: String, val name: String, val run: () -> Unit)
        if (!targetContext.packageName.endsWith(".diagnostic")) {
            finish(Activity.RESULT_CANCELED, Bundle().apply {
                putString("shortMsg", "Regression tests require the Diagnostic application")
            })
            return
        }
        unsupportedClassArg?.let { classArg ->
            val msg = "RegressionInstrumentation does not support '-e class $classArg'; use '-e testFilter <classOrMethod>' instead"
            finish(Activity.RESULT_CANCELED, Bundle().apply {
                putString("shortMsg", msg)
                putString("stream", "\nERROR: $msg\n")
            })
            return
        }
        // Run catalog cases first so parser static initialization is exercised on a cold process.
        val localCases = OpdsInstrumentedTests.cases(this).map {
            Case(OpdsInstrumentedTests::class.java.name, it.name, it.run)
        } + ChapterPullInstrumentedTests.cases(this).map {
            Case(ChapterPullInstrumentedTests::class.java.name, it.name, it.run)
        } + BookDatabaseInstrumentedTests.cases(targetContext).map {
            Case(BookDatabaseInstrumentedTests::class.java.name, it.name, it.run)
        } + LibraryCollectionsSeriesInstrumentedTests.cases(targetContext).map {
            Case(LibraryCollectionsSeriesInstrumentedTests::class.java.name, it.name, it.run)
        } + PortableBackupRecoveryInstrumentedTests.cases(targetContext).map {
            Case(PortableBackupRecoveryInstrumentedTests::class.java.name, it.name, it.run)
        } + Case(
            ReaderServerInstrumentedTests::class.java.name,
            "narrationConsentIsBoundToTheSavedOriginAndToken",
        ) { ReaderServerInstrumentedTests.narrationConsentIsBoundToTheSavedOriginAndToken(targetContext) } + Case(
            ReaderServerInstrumentedTests::class.java.name,
            "reopenedSettingsKeepOnlyTheTestedEndpointAndItsScopedToken",
        ) { ReaderServerInstrumentedTests.reopenedSettingsKeepOnlyTheTestedEndpointAndItsScopedToken(targetContext) } + Case(
            ReaderServerInstrumentedTests::class.java.name,
            "plaintextLanConsentDoesNotCarryAcrossOrigins",
        ) { ReaderServerInstrumentedTests.plaintextLanConsentDoesNotCarryAcrossOrigins(targetContext) } + Case(
            ReaderServerInstrumentedTests::class.java.name,
            "discoversAndroidNsdAdvertisementWithoutConnecting",
        ) { ReaderServerInstrumentedTests.discoversAndroidNsdAdvertisementWithoutConnecting(this)         } + Case(
            ReaderSyncInstrumentedTests::class.java.name,
            "foregroundReopenAndReconnectPullWithNoLocalEdits",
        ) { ReaderSyncInstrumentedTests.foregroundReopenAndReconnectPullWithNoLocalEdits(this) } + Case(
            ReaderSyncInstrumentedTests::class.java.name,
            "scopedEntityDeletionQueuesOnlyCommittedTombstones",
        ) { ReaderSyncInstrumentedTests.scopedEntityDeletionQueuesOnlyCommittedTombstones(this) } + Case(
            ReaderSyncInstrumentedTests::class.java.name,
            "r660_sqliteImportHookQueuesRehydrationWithZeroOrAbsentCheckpoint",
        ) { ReaderSyncInstrumentedTests.r660_sqliteImportHookQueuesRehydrationWithZeroOrAbsentCheckpoint(this) } + Case(
            PrivateVoiceUploadInstrumentedTests::class.java.name,
            "teardownCancelsBlockedProviderBeforeRelease",
        ) { PrivateVoiceUploadInstrumentedTests.teardownCancelsBlockedProviderBeforeRelease(this) } + Case(
            ReaderModalInstrumentedTests::class.java.name,
            "dimsBehindLightAndDarkDialogsAndRestoresNestedState",
        ) { ReaderModalInstrumentedTests.dimsBehindLightAndDarkDialogsAndRestoresNestedState(this) } + Case(
            ReaderModalInstrumentedTests::class.java.name,
            "rendersFontNamesInTheirOwnTypefacesAndPreservesSelection",
        ) { ReaderModalInstrumentedTests.rendersFontNamesInTheirOwnTypefacesAndPreservesSelection(this) } + Case(
            ReaderServerDialogInstrumentedTests::class.java.name,
            "preservesSavedNarrationAcrossEditorTransitions",
        ) { ReaderServerDialogInstrumentedTests.preservesSavedNarrationAcrossEditorTransitions(this) } + Case(
            ReaderServerInstrumentedTests::class.java.name,
            "verifiedVoiceChoicesPersistAndFailClosedWhenServerRecipesChange",
        ) { ReaderServerInstrumentedTests.verifiedVoiceChoicesPersistAndFailClosedWhenServerRecipesChange(targetContext)         } + Case(
            TxtImportInstrumentedTests::class.java.name,
            "txtImportOpenTocSearchAndReopen",
        ) { TxtImportInstrumentedTests.txtImportOpenTocSearchAndReopen(this, leaveForColdReopen = false) } + Case(
            TxtImportInstrumentedTests::class.java.name,
            "txtEncodingPreviewOverrideCancelAndRelink",
        ) { TxtImportInstrumentedTests.txtEncodingPreviewOverrideCancelAndRelink(this) } + Case(
            MarkdownImportInstrumentedTests::class.java.name,
            "markdownImportOfflineBookmarkSearchReflowTtsAndReopen",
        ) { MarkdownImportInstrumentedTests.markdownImportOfflineBookmarkSearchReflowTtsAndReopen(this) } + Case(
            HtmlImportInstrumentedTests::class.java.name,
            "htmlImportSearchInlineNoteRestoreAndReopen",
        ) { HtmlImportInstrumentedTests.htmlImportSearchInlineNoteRestoreAndReopen(this, leaveForColdReopen = false)         } + Case(
            RtfImportInstrumentedTests::class.java.name,
            "rtfImportPreviewCancelSearchRotateAndReopen",
        ) { RtfImportInstrumentedTests.rtfImportPreviewCancelSearchRotateAndReopen(this, leaveForColdReopen = false) } + Case(
            RtfImportInstrumentedTests::class.java.name,
            "rtfCancellationIntegrityControlMatrix",
        ) { RtfImportInstrumentedTests.rtfCancellationIntegrityControlMatrix(this) } + Case(
            TimingSidecarSaveAndReopenInstrumentedTest::class.java.name,
            "saveDownloadConsumesTimingSidecarAndResolvesColdOfflineSeek",
        ) { TimingSidecarSaveAndReopenInstrumentedTest.saveDownloadConsumesTimingSidecarAndResolvesColdOfflineSeek(targetContext)         } + Case(
            TimingSidecarSaveAndReopenInstrumentedTest::class.java.name,
            "oldServer404SidecarFallsBackCleanlyOnDevice",
        ) { TimingSidecarSaveAndReopenInstrumentedTest.oldServer404SidecarFallsBackCleanlyOnDevice(targetContext) } + Case(
            LocalAudiobookInstrumentedTests::class.java.name,
            "pausedRateChangesAndTimelineInput",
        ) { LocalAudiobookInstrumentedTests.pausedRateChangesAndTimelineInput(this) } + Case(
            LocalAudiobookInstrumentedTests::class.java.name,
            "narrowToolsRemainTappable",
        ) { LocalAudiobookInstrumentedTests.narrowToolsRemainTappable(this) } + Case(
            LocalAudiobookInstrumentedTests::class.java.name,
            "exportedM4bImportSeekSpeedBookmarkMediaSessionAndColdOfflineResume",
        ) { LocalAudiobookInstrumentedTests.exportedM4bImportSeekSpeedBookmarkMediaSessionAndColdOfflineResume(this) } + Case(
            LocalAudiobookInstrumentedTests::class.java.name,
            "syntheticAuthoredM4bLongFileMissingChaptersMp3AndW3cManifestGap",
        ) { LocalAudiobookInstrumentedTests.syntheticAuthoredM4bLongFileMissingChaptersMp3AndW3cManifestGap(this) } + Case(
            DictionaryGlossaryInstrumentedTests::class.java.name,
            "offlineDictionaryLookupAlternativesSaveReviewAndPreservePosition",
        ) { DictionaryGlossaryInstrumentedTests.offlineDictionaryLookupAlternativesSaveReviewAndPreservePosition(this) } + Case(
            DictionaryGlossaryInstrumentedTests::class.java.name,
            "sameLanguageDictionaryMissSavesActualFallbackLanguage",
        ) { DictionaryGlossaryInstrumentedTests.sameLanguageDictionaryMissSavesActualFallbackLanguage(this) } + Case(
            DictionaryGlossaryInstrumentedTests::class.java.name,
            "cachedServerLookupBindsCurrentSurfaceAndKeepsOfflineOnMiss",
        ) { DictionaryGlossaryInstrumentedTests.cachedServerLookupBindsCurrentSurfaceAndKeepsOfflineOnMiss(this) } + Case(
            DictionaryGlossaryInstrumentedTests::class.java.name,
            "spoilerAwareGlossaryDualAliasEditionsAndRollback",
        ) { DictionaryGlossaryInstrumentedTests.spoilerAwareGlossaryDualAliasEditionsAndRollback(this) } + Case(
            DictionaryGlossaryInstrumentedTests::class.java.name,
            "spoilerlessXRayMigrationIdempotencyAndOfflineCheck",
        ) { DictionaryGlossaryInstrumentedTests.spoilerlessXRayMigrationIdempotencyAndOfflineCheck(this) } + Case(
            DictionaryGlossaryInstrumentedTests::class.java.name,
            "spoilerlessXRaySelectionPaginatedAndStrictJumpQualification",
        ) { DictionaryGlossaryInstrumentedTests.spoilerlessXRaySelectionPaginatedAndStrictJumpQualification(this) } + Case(
            SerialUpdatesInstrumentedTests::class.java.name,
            "syntheticThousandChapterFeedAndRecoverableOfflineQueue",
        ) { SerialUpdatesInstrumentedTests.syntheticThousandChapterFeedAndRecoverableOfflineQueue(this) } + Case(
            SerialUpdatesInstrumentedTests::class.java.name,
            "realUiSurvivalAcrossRefreshInterruptAndZeroNetworkOfflineReopen",
        ) { SerialUpdatesInstrumentedTests.realUiSurvivalAcrossRefreshInterruptAndZeroNetworkOfflineReopen(this) } + Case(
            ReaderNarrationControlsInstrumentedTest::class.java.name,
            "verifiesSettingsPersistenceAndNoUnannouncedDowngrade",
        ) { ReaderNarrationControlsInstrumentedTest.verifiesSettingsPersistenceAndNoUnannouncedDowngrade(targetContext) }
        val ordinaryCases = localCases + Case(
            PlayerControlsInstrumentedTests::class.java.name,
            "verifiesPlayerControlActions",
        ) { PlayerControlsInstrumentedTests.verifiesPlayerControlActions(this) } + Case(
            PlayerLayoutInstrumentedTests::class.java.name,
            "verifiesPlayerSheetLayout",
        ) { PlayerLayoutInstrumentedTests.verifiesPlayerSheetLayout(this) } + Case(
            PlayerRateInstrumentedTests::class.java.name,
            "verifiesPlayerRateAndLyrics",
        ) { PlayerRateInstrumentedTests.verifiesPlayerRateAndLyrics(this) } + Case(
            UpdateHandoffInstrumentedTests::class.java.name,
            "backgroundAndRecreationKeepVerifiedInstall",
        ) { UpdateHandoffInstrumentedTests.backgroundAndRecreationKeepVerifiedInstall(this) } + Case(
            ReaderCustomPaletteBackgroundInstrumentedTests::class.java.name,
            "librarySearchAndDescriptionsRemainReadable",
        ) { ReaderCustomPaletteBackgroundInstrumentedTests.librarySearchAndDescriptionsRemainReadable(this) } + Case(
            DictionaryGlossaryInstrumentedTests::class.java.name,
            "glossaryEntryValidationPreservesDraft",
        ) { DictionaryGlossaryInstrumentedTests.glossaryEntryValidationPreservesDraft(this) } + Case(
            DictionaryGlossaryInstrumentedTests::class.java.name,
            "stressPreviewKeepsSavedRules",
        ) { DictionaryGlossaryInstrumentedTests.stressPreviewKeepsSavedRules(this) } + Case(
            SettingsAccessibilityInstrumentedTests::class.java.name,
            "verifiesColorChoicesAndAnnotationEditing",
        ) { SettingsAccessibilityInstrumentedTests.verifiesColorChoicesAndAnnotationEditing(this) } + Case(
            SettingsAccessibilityInstrumentedTests::class.java.name,
            "verifiesStatisticsKeyboardAndTouch",
        ) { SettingsAccessibilityInstrumentedTests.verifiesStatisticsKeyboardAndTouch(this) } + Case(
            SettingsAccessibilityInstrumentedTests::class.java.name,
            "verifiesSheetGesturesAndMotion",
        ) { SettingsAccessibilityInstrumentedTests.verifiesSheetGesturesAndMotion(this) } + Case(
            SettingsAccessibilityInstrumentedTests::class.java.name,
            "verifiesSettingsTabLayoutsAndRestoration",
        ) { SettingsAccessibilityInstrumentedTests.verifiesSettingsTabLayoutsAndRestoration(this) } + Case(
            ReaderServerInstrumentedTests::class.java.name,
            "emotionOptInIsExplicitAndScopedToVerifiedDryProfile",
        ) { ReaderServerInstrumentedTests.emotionOptInIsExplicitAndScopedToVerifiedDryProfile(targetContext) } + Case(
            BookSearchInstrumentedTests::class.java.name,
            "verifiesAuditFortyOneRowPhraseSubstringAndPagination",
        ) { BookSearchInstrumentedTests.verifiesAuditFortyOneRowPhraseSubstringAndPagination(targetContext) } + Case(
            BookSearchInstrumentedTests::class.java.name,
            "benchmarksSixThousandChapterRealEpubAndSqliteOnAvd",
        ) { BookSearchInstrumentedTests.benchmarksSixThousandChapterRealEpubAndSqliteOnAvd(targetContext)         } + Case(
            BookSearchInstrumentedTests::class.java.name,
            "benchmarksSixThousandChapterSustainedScrollAndReflowOnAvd",
        ) { BookSearchInstrumentedTests.benchmarksSixThousandChapterSustainedScrollAndReflowOnAvd(this) } + Case(
            BookSearchInstrumentedTests::class.java.name,
            "verifiesDeleteCancelsIndexAtBatchBoundary",
        ) { BookSearchInstrumentedTests.verifiesDeleteCancelsIndexAtBatchBoundary(targetContext) } + Case(
            BookSearchInstrumentedTests::class.java.name,
            "verifiesUkrainianSearchDialogRacesAndPagination",
        ) { BookSearchInstrumentedTests.verifiesUkrainianSearchDialogRacesAndPagination(this) } + Case(
            BookSearchInstrumentedTests::class.java.name,
            "verifiesInterruptedIndexingResumeWithoutDuplicates",
        ) { BookSearchInstrumentedTests.verifiesInterruptedIndexingResumeWithoutDuplicates(targetContext) } + Case(
            BookSearchInstrumentedTests::class.java.name,
            "verifiesDamagedEpubEmptyAndMissingChapters",
        ) { BookSearchInstrumentedTests.verifiesDamagedEpubEmptyAndMissingChapters(targetContext, w11DamagedEpub) } + Case(
            ReaderOpusLiveInstrumentedTests::class.java.name,
            "verifiesOpusDecoderAndDataSaverGuard",
        ) { ReaderOpusLiveInstrumentedTests.verifiesOpusDecoderAndDataSaverGuard(targetContext) } + Case(
            ReaderOpusLiveInstrumentedTests::class.java.name,
            "verifiesThreeQualityModesUiConsentHandoffAndRecovery",
        ) { ReaderOpusLiveInstrumentedTests.verifiesThreeQualityModesUiConsentHandoffAndRecovery(this) } + Case(
            ReaderNavigationInstrumentedTests::class.java.name,
            "epub3LandmarksPrintPagesJumpReturnFontChangeAndColdReopen",
        ) { ReaderNavigationInstrumentedTests.epub3LandmarksPrintPagesJumpReturnFontChangeAndColdReopen(this) } + Case(
            ReadingRulerAndDialogueInstrumentedTests::class.java.name,
            "verifiesReadingRulerDialogueOverlapTalkBackAndRestart",
        ) { ReadingRulerAndDialogueInstrumentedTests.verifiesReadingRulerDialogueOverlapTalkBackAndRestart(this) } + Case(
            ReaderNavigationInstrumentedTests::class.java.name,
            "epub2NcxPageTargetsAndNoMetadataBook",
        ) { ReaderNavigationInstrumentedTests.epub2NcxPageTargetsAndNoMetadataBook(this) } + Case(
            ReaderFontsThemeGalleryInstrumentedTests::class.java.name,
            "verifiesPackagedFontsLicensesAndBoldFallback",
        ) { ReaderFontsThemeGalleryInstrumentedTests.verifiesPackagedFontsLicensesAndBoldFallback(this) } + Case(
            ReaderFontsThemeGalleryInstrumentedTests::class.java.name,
            "verifiesActualEmbeddedEpubFontPrecedenceAndGalleryNavigation",
        ) { ReaderFontsThemeGalleryInstrumentedTests.verifiesActualEmbeddedEpubFontPrecedenceAndGalleryNavigation(this) } + Case(
            ReaderFontsThemeGalleryInstrumentedTests::class.java.name,
            "verifiesGalleryAccessibilityCoherenceAcrossAsyncTransitions",
        ) { ReaderFontsThemeGalleryInstrumentedTests.verifiesGalleryAccessibilityCoherenceAcrossAsyncTransitions(this) } + Case(
            ReaderFontsThemeGalleryInstrumentedTests::class.java.name,
            "verifiesSvgContentDocsWrappersZoomPanAbsentAssetsAndImageMaps",
        ) { ReaderFontsThemeGalleryInstrumentedTests.verifiesSvgContentDocsWrappersZoomPanAbsentAssetsAndImageMaps(this) } + Case(
            ReaderFontsThemeGalleryInstrumentedTests::class.java.name,
            "verifiesIndependentReaderThemeModeAndReset",
        ) { ReaderFontsThemeGalleryInstrumentedTests.verifiesIndependentReaderThemeModeAndReset(this) } + Case(
            ReaderCustomPaletteBackgroundInstrumentedTests::class.java.name,
            "verifiesUpgradedPrefsCustomPaletteContrastRotationsLocalesAndReset",
        ) { ReaderCustomPaletteBackgroundInstrumentedTests.verifiesUpgradedPrefsCustomPaletteContrastRotationsLocalesAndReset(this) } + Case(
            ReaderCustomPaletteBackgroundInstrumentedTests::class.java.name,
            "verifiesBackgroundBoundedDecodeFallbackPersistenceRemovalAndIllustrations",
        ) { ReaderCustomPaletteBackgroundInstrumentedTests.verifiesBackgroundBoundedDecodeFallbackPersistenceRemovalAndIllustrations(this) } + Case(
            BookmarkNoteRestoreRemappingInstrumentedTests::class.java.name,
            "bookmarkAndNoteSurviveRestoreIdRemappingJumpFontChangeAndColdReopen",
        ) { BookmarkNoteRestoreRemappingInstrumentedTests.bookmarkAndNoteSurviveRestoreIdRemappingJumpFontChangeAndColdReopen(this) } + Case(
            Fb2ReaderInstrumentedTests::class.java.name,
            "verifiesFb2ImportInlineNoterefReturnAfterReflowAndEpubControl",
        ) { Fb2ReaderInstrumentedTests.verifiesFb2ImportInlineNoterefReturnAfterReflowAndEpubControl(this) } + Case(
            ReaderChapterSwipeInstrumentedTests::class.java.name,
            "stageDefaultOffMigrationAndEnableControls",
        ) { ReaderChapterSwipeInstrumentedTests.stageDefaultOffMigrationAndEnableControls(this) } + Case(
            ReaderChapterSwipeInstrumentedTests::class.java.name,
            "verifyPersistedControlsAndSwipeCoexistence",
        ) { ReaderChapterSwipeInstrumentedTests.verifyPersistedControlsAndSwipeCoexistence(this)         } + Case(
            ReaderChapterSwipeInstrumentedTests::class.java.name,
            "verifyLandscapeNarrationAndGestureMatrix",
        ) { ReaderChapterSwipeInstrumentedTests.verifyLandscapeNarrationAndGestureMatrix(this) } + Case(
            PaginatedAndEInkInstrumentedTests::class.java.name,
            "verifiesWordHighlightsOnVisibleSpread",
        ) { PaginatedAndEInkInstrumentedTests.verifiesWordHighlightsOnVisibleSpread(this) } + Case(
            PaginatedAndEInkInstrumentedTests::class.java.name,
            "verifiesBookPositionUsesVisibleRenderer",
        ) { PaginatedAndEInkInstrumentedTests.verifiesBookPositionUsesVisibleRenderer(this) } + Case(
            PaginatedAndEInkInstrumentedTests::class.java.name,
            "verifiesGestureEntranceBelongsToCommittedLoad",
        ) { PaginatedAndEInkInstrumentedTests.verifiesGestureEntranceBelongsToCommittedLoad(this) } + Case(
            PaginatedAndEInkInstrumentedTests::class.java.name,
            "verifiesScrollPaginationAnchorSwitchSpreadRtlAndLayoutInvalidation",
        ) { PaginatedAndEInkInstrumentedTests.verifiesScrollPaginationAnchorSwitchSpreadRtlAndLayoutInvalidation(this) } + Case(
            PaginatedAndEInkInstrumentedTests::class.java.name,
            "verifiesEInkLowMotionProfileHardwareKeysRepeatThrottleAndTalkBackControls",
        ) { PaginatedAndEInkInstrumentedTests.verifiesEInkLowMotionProfileHardwareKeysRepeatThrottleAndTalkBackControls(this) } + Case(
            NarrationExportInstrumentedTests::class.java.name,
            "verifiesM4bBookAndChapterExportPlaybackAndFailureResilience",
        ) { NarrationExportInstrumentedTests.verifiesM4bBookAndChapterExportPlaybackAndFailureResilience(targetContext) } + Case(
            MixedLanguageRoutingInstrumentedTests::class.java.name,
            "verifiesMixedLanguageRoutingStressAndColdOfflineSeek",
        ) { MixedLanguageRoutingInstrumentedTests.verifiesMixedLanguageRoutingStressAndColdOfflineSeek(targetContext) } + Case(
            PreferenceUpgradeInstrumentedTests::class.java.name,
            "verifiesWrongTypedNumericPrefsSurviveReadRepairAndSettingsRender",
        ) { PreferenceUpgradeInstrumentedTests.verifiesWrongTypedNumericPrefsSurviveReadRepairAndSettingsRender(this) } + Case(
            PreferenceUpgradeInstrumentedTests::class.java.name,
            "verifiesCleanV13RestoreAlreadyCorrectMissingKeysAndRestartRecovery",
        ) { PreferenceUpgradeInstrumentedTests.verifiesCleanV13RestoreAlreadyCorrectMissingKeysAndRestartRecovery(this) } + Case(
            PreferenceUpgradeInstrumentedTests::class.java.name,
            "verifiesLegacyPortableArchiveImportAndOverlappingGenerationSqlite",
        ) { PreferenceUpgradeInstrumentedTests.verifiesLegacyPortableArchiveImportAndOverlappingGenerationSqlite(this) } + Case(
            XhtmlTypographyRtlInstrumentedTests::class.java.name,
            "verifiesXhtmlSemanticsReflowTypographyAndMixedDirectionOnDevice",
        ) { XhtmlTypographyRtlInstrumentedTests.verifiesXhtmlSemanticsReflowTypographyAndMixedDirectionOnDevice(this) } + Case(
            XhtmlTypographyRtlInstrumentedTests::class.java.name,
            "verifies2dTableGridCellImagesCalloutsCodeAndFontScaleReadability",
        ) { XhtmlTypographyRtlInstrumentedTests.verifies2dTableGridCellImagesCalloutsCodeAndFontScaleReadability(this) } + Case(
            FixedLayoutAndPdfEvaluationInstrumentedTests::class.java.name,
            "verifiesFixedLayoutMixedSpineCoordinatesZoomPanSpreadRotationAndResume",
        ) { FixedLayoutAndPdfEvaluationInstrumentedTests.verifiesFixedLayoutMixedSpineCoordinatesZoomPanSpreadRotationAndResume(this) } + Case(
            FixedLayoutAndPdfEvaluationInstrumentedTests::class.java.name,
            "evaluatesNativePdfRendererOnDevice",
        ) { FixedLayoutAndPdfEvaluationInstrumentedTests.evaluatesNativePdfRendererOnDevice(this) } + Case(
            MediaOverlayAndDaisyInstrumentedTests::class.java.name,
            "verifiesMediaOverlayEndToEndHighlightSeekSpeedNoteSkipFallbackChapterTransitionAndOfflineResume",
        ) { MediaOverlayAndDaisyInstrumentedTests.verifiesMediaOverlayEndToEndHighlightSeekSpeedNoteSkipFallbackChapterTransitionAndOfflineResume(this) } + Case(
            MediaOverlayAndDaisyInstrumentedTests::class.java.name,
            "verifiesDaisyFixturesTalkBackSemanticsAndKeyboardNavigation",
        ) { MediaOverlayAndDaisyInstrumentedTests.verifiesDaisyFixturesTalkBackSemanticsAndKeyboardNavigation(this) }
        val cases = if (realTimingPhase != null) {
            when (realTimingPhase) {
                "save" -> listOf(Case(RealServerTimingE2eInstrumentedTest::class.java.name, "runSavePhase") {
                    withTemporaryFixtureTrust {
                        RealServerTimingE2eInstrumentedTest.runSavePhase(
                            this,
                            checkNotNull(realTimingOrigin) { "realTimingOrigin is required for save phase" },
                            checkNotNull(realTimingToken) { "realTimingToken is required for save phase" },
                            realTimingExpectFlashSr,
                            realTimingTag,
                        )
                    }
                })
                "offline_reopen" -> listOf(Case(RealServerTimingE2eInstrumentedTest::class.java.name, "runOfflineReopenPhase") {
                    RealServerTimingE2eInstrumentedTest.runOfflineReopenPhase(
                        this,
                        realTimingTag,
                        if (realTimingExpectFlashSr) 48000 else 24000,
                    )
                })
                "fallback_cancel" -> listOf(Case(RealServerTimingE2eInstrumentedTest::class.java.name, "runFallbackAndCancellationPhase") {
                    RealServerTimingE2eInstrumentedTest.runFallbackAndCancellationPhase(this, realTimingTag)
                })
                "previous_download" -> listOf(Case(RealServerTimingE2eInstrumentedTest::class.java.name, "runPreviousDownloadPhase") {
                    withTemporaryFixtureTrust {
                        RealServerTimingE2eInstrumentedTest.runPreviousDownloadPhase(this, realTimingTag, realTimingPreviousServerReachable)
                    }
                })
                "live_latency_trace" -> listOf(Case(RemoteLatencyTraceInstrumentedTest::class.java.name, "runLiveLatencyTrace") {
                    withTemporaryFixtureTrust {
                        RemoteLatencyTraceInstrumentedTest.runLiveLatencyTrace(
                            this,
                            checkNotNull(realTimingOrigin) { "realTimingOrigin is required for live_latency_trace" },
                            checkNotNull(realTimingToken) { "realTimingToken is required for live_latency_trace" },
                            realTimingTag,
                        )
                    }
                })
                "live_play" -> listOf(Case(RealServerTimingE2eInstrumentedTest::class.java.name, "runLivePlayPhase") {
                    withTemporaryFixtureTrust {
                        RealServerTimingE2eInstrumentedTest.runLivePlayPhase(
                            this,
                            checkNotNull(realTimingOrigin) { "realTimingOrigin is required for live_play phase" },
                            checkNotNull(realTimingToken) { "realTimingToken is required for live_play phase" },
                            realTimingExpectFlashSr,
                            realTimingUseOpus,
                            realTimingTag,
                        )
                    }
                })
                else -> error("Unknown realTimingPhase: $realTimingPhase")
            }
        } else if (w11BenchmarkEpub != null) {
            listOf(Case(BookSearchInstrumentedTests::class.java.name, "benchmarksLargePublicationOnAvd") {
                BookSearchInstrumentedTests.benchmarksLargePublicationOnAvd(this, checkNotNull(w11BenchmarkEpub), w11BenchmarkRuns)
            })
        } else if (stageTxtE2e) {
            listOf(
                Case(TxtImportInstrumentedTests::class.java.name, "stageTxtImportOpenTocSearch") {
                    TxtImportInstrumentedTests.txtImportOpenTocSearchAndReopen(this, leaveForColdReopen = true)
                },
            )
        } else if (verifyTxtE2e) {
            listOf(
                Case(TxtImportInstrumentedTests::class.java.name, "verifyTxtColdReopenAfterForceStop") {
                    TxtImportInstrumentedTests.verifyColdReopenAfterForceStop(this)
                },
            )
        } else if (stageHtmlE2e) {
            listOf(
                Case(HtmlImportInstrumentedTests::class.java.name, "stageHtmlE2e") {
                    HtmlImportInstrumentedTests.htmlImportSearchInlineNoteRestoreAndReopen(this, leaveForColdReopen = true)
                },
            )
        } else if (verifyHtmlE2e) {
            listOf(
                Case(HtmlImportInstrumentedTests::class.java.name, "verifyHtmlColdReopenAfterForceStop") {
                    HtmlImportInstrumentedTests.verifyColdReopenAfterForceStop(this)
                },
            )
        } else if (stageRtfE2e) {
            listOf(
                Case(RtfImportInstrumentedTests::class.java.name, "stageRtfImportPreviewCancelSearchRotate") {
                    RtfImportInstrumentedTests.rtfImportPreviewCancelSearchRotateAndReopen(this, leaveForColdReopen = true)
                },
            )
        } else if (stageC02Upgrade) {
            listOf(
                Case(PreferenceUpgradeInstrumentedTests::class.java.name, "stagePre58565088Upgrade") {
                    PreferenceUpgradeInstrumentedTests.stagePre58565088Upgrade(this)
                },
            )
        } else if (verifyC02Upgrade) {
            listOf(
                Case(PreferenceUpgradeInstrumentedTests::class.java.name, "verifyPostUpgradeReadAndUi") {
                    PreferenceUpgradeInstrumentedTests.verifyPostUpgradeReadAndUi(this)
                },
            )
        } else if (verifyRtfE2e) {
            listOf(
                Case(RtfImportInstrumentedTests::class.java.name, "verifyRtfColdReopenAfterForceStop") {
                    RtfImportInstrumentedTests.verifyColdReopenAfterForceStop(this)
                },
            )
        } else if (externalDictionaryOrigin != null) {
            val turkish = testFilter == "optInTurkishTranslationDialogLiveJoin"
            val name = if (turkish) "optInTurkishTranslationDialogLiveJoin" else "optInServerDictionaryAndTranslationLiveJoin"
            listOf(Case(DictionaryGlossaryInstrumentedTests::class.java.name, name) {
                withTemporaryFixtureTrust {
                    val origin = checkNotNull(externalDictionaryOrigin)
                    val token = externalDictionaryToken.orEmpty()
                    if (turkish) DictionaryGlossaryInstrumentedTests.optInTurkishTranslationDialogLiveJoin(this, origin, token)
                    else DictionaryGlossaryInstrumentedTests.optInServerDictionaryAndTranslationLiveJoin(this, origin, token)
                }
            })
        } else if (stageBookmarkReopen) {
            listOf(
                Case(BookmarkNoteRestoreRemappingInstrumentedTests::class.java.name, "stageBookmarkReopenForForceStop") {
                    BookmarkNoteRestoreRemappingInstrumentedTests.bookmarkAndNoteSurviveRestoreIdRemappingJumpFontChangeAndColdReopen(
                        this,
                        leaveForColdReopen = true,
                    )
                },
            )
        } else if (verifyBookmarkReopen) {
            listOf(
                Case(BookmarkNoteRestoreRemappingInstrumentedTests::class.java.name, "verifyBookmarkColdReopenAfterForceStop") {
                    BookmarkNoteRestoreRemappingInstrumentedTests.verifyColdReopenAfterForceStop(this)
                },
            )
        } else if (w11SearchOnly) {
            listOf(
                Case(BookSearchInstrumentedTests::class.java.name, "verifiesAuditFortyOneRowPhraseSubstringAndPagination") {
                    BookSearchInstrumentedTests.verifiesAuditFortyOneRowPhraseSubstringAndPagination(targetContext)
                },
                Case(BookSearchInstrumentedTests::class.java.name, "verifiesDeleteCancelsIndexAtBatchBoundary") {
                    BookSearchInstrumentedTests.verifiesDeleteCancelsIndexAtBatchBoundary(targetContext)
                },
                Case(BookSearchInstrumentedTests::class.java.name, "verifiesUkrainianSearchDialogRacesAndPagination") {
                    BookSearchInstrumentedTests.verifiesUkrainianSearchDialogRacesAndPagination(this)
                },
                Case(BookSearchInstrumentedTests::class.java.name, "verifiesInterruptedIndexingResumeWithoutDuplicates") {
                    BookSearchInstrumentedTests.verifiesInterruptedIndexingResumeWithoutDuplicates(targetContext)
                },
                Case(BookSearchInstrumentedTests::class.java.name, "verifiesDamagedEpubEmptyAndMissingChapters") {
                    BookSearchInstrumentedTests.verifiesDamagedEpubEmptyAndMissingChapters(targetContext, w11DamagedEpub)
                },
            )
        } else if (verifyLiteRt) {
            listOf(Case("LiteRt", "rendersPinnedHolosBundleWithGpuProfile") {
                AccelMatrixInstrumentedTests.verifyLiteRt(
                    targetContext,
                    bundleDirOverride = liteRtBundleDir,
                    allowDownload = liteRtDownload,
                )
            })
        } else if (verifyQnn) {
            listOf(Case("Qnn", "verifiesQualcommQnnCapabilityAndExecution") {
                AccelMatrixInstrumentedTests.verifyQnn(
                    targetContext,
                    allowDownloadModel = qnnDownloadModel,
                )
            })
        } else if (verifyAccelMatrix) {
            listOf(Case("AccelMatrix", "runsComparativeAccelerationMatrix") {
                AccelMatrixInstrumentedTests.runComparativeMatrix(
                    targetContext,
                    bundleDirOverride = liteRtBundleDir,
                    allowLiteRtDownload = liteRtDownload,
                    allowOnnxDownload = qnnDownloadModel,
                )
            })
        } else if (externalOpdsOrigin != null && externalOpdsDropUrl != null) listOf(Case(OpdsInstrumentedTests::class.java.name, "verifiesNativeServer20OpdsResilienceAndPreservedState") {
            withTemporaryFixtureTrust {
                OpdsInstrumentedTests.verifiesNativeServer20OpdsResilienceAndPreservedState(
                    targetContext,
                    checkNotNull(externalOpdsOrigin),
                    checkNotNull(externalOpdsUser),
                    checkNotNull(externalOpdsPass),
                    checkNotNull(externalOpdsExpiredPass),
                    checkNotNull(externalOpdsDropUrl),
                )
            }
        }) else if (externalOpdsOrigin != null) listOf(Case(OpdsInstrumentedTests::class.java.name, "verifiesEndToEndOpdsCatalogAcquisitionOfflineAndCredentials") {
            withTemporaryFixtureTrust {
                OpdsInstrumentedTests.verifiesEndToEndOpdsCatalogAcquisitionOfflineAndCredentials(
                    targetContext,
                    checkNotNull(externalOpdsOrigin),
                    checkNotNull(externalOpdsUser),
                    checkNotNull(externalOpdsPass),
                    checkNotNull(externalOpdsExpiredPass),
                )
            }
        }) else if (c12SyncPhase != null) listOf(Case(ReaderSyncInstrumentedTests::class.java.name, "c12SyncPhase_${c12SyncPhase}") {
            val phase = checkNotNull(c12SyncPhase)
            if (phase == "capacity_write_blocked") {
                require(c12SyncOrigin != null && c12SyncToken != null) {
                    "capacity_write_blocked requires -e c12SyncOrigin <HTTPS proxy> and -e c12SyncToken <fixture token>"
                }
            }
            withTemporaryFixtureTrust {
                ReaderSyncInstrumentedTests.runPhase(this, phase, c12SyncOrigin.orEmpty(), c12SyncToken.orEmpty())
            }
        }) else if (externalNarrationControlsOrigin != null) listOf(Case(ReaderNarrationControlsInstrumentedTest::class.java.name, "verifiesLiveAndSaveWithRealServer") {
            withTemporaryFixtureTrust {
                ReaderNarrationControlsInstrumentedTest.verifiesLiveAndSaveWithRealServer(targetContext, checkNotNull(externalNarrationControlsOrigin), externalNarrationControlsToken)
            }
        }) else if (g09VoiceParityOrigin != null) listOf(Case(VoiceParityServerModeInstrumentedTest::class.java.name, "verify") {
            withTemporaryFixtureTrust {
                VoiceParityServerModeInstrumentedTest.verify(this, checkNotNull(g09VoiceParityOrigin), g09VoiceParityToken)
            }
        }) else if (externalOpusOrigin != null) listOf(Case(ReaderOpusLiveInstrumentedTests::class.java.name, "verifiesLiveOggOpusEndToEndAgainstServer") {
            withTemporaryFixtureTrust {
                ReaderOpusLiveInstrumentedTests.verifiesLiveOggOpusEndToEndAgainstServer(
                    targetContext, checkNotNull(externalOpusOrigin), externalOpusToken, expectFlash
                )
            }
        }) else if (emotionLab != null) listOf(Case(ReaderExternalEmotionLab::class.java.name, "verifiesNativeEmotionPacingOptIn") {
            ReaderExternalEmotionLab.verify(targetContext, checkNotNull(emotionLab))
        }) else if (verifyOffline) listOf(Case(ReaderExternalOfflineSeek::class.java.name, "seeksSavedAdaptiveAudioWithoutNetwork") {
            ReaderExternalOfflineSeek.verify(targetContext)
        }) else externalAdaptive?.let { (origin, legacy) ->
            listOf(Case(ReaderExternalAdaptiveInstrumentedTest::class.java.name, "verifiesNativeAdaptivePlayAndSave") {
                withTemporaryFixtureTrust {
                    ReaderExternalAdaptiveInstrumentedTest.verify(targetContext, origin, legacy, stageOffline, expectFlash, expectCombined)
                }
            })
        } ?: externalNsd?.let { (name, origin) ->
            listOf(Case(ReaderServerInstrumentedTests::class.java.name, "discoversExternalReaderAdvertisement") {
                ReaderServerInstrumentedTests.discoversExternalReaderAdvertisement(this, name, origin)
            })
        } ?: testFilter?.let { filter ->
            val hashIndex = filter.indexOf('#')
            if (hashIndex >= 0) {
                val classFilter = filter.substring(0, hashIndex).trim()
                val methodFilter = filter.substring(hashIndex + 1).trim()
                if (classFilter.isEmpty() || methodFilter.isEmpty()) {
                    emptyList()
                } else {
                    ordinaryCases.filter {
                        (it.suiteName.equals(classFilter, ignoreCase = true) ||
                            it.suiteName.endsWith(".$classFilter", ignoreCase = true)) &&
                            it.name.equals(methodFilter, ignoreCase = true)
                    }
                }
            } else {
                ordinaryCases.filter {
                    it.suiteName.contains(filter, ignoreCase = true) ||
                        it.name.contains(filter, ignoreCase = true)
                }
            }
        } ?: ordinaryCases
        if (cases.isEmpty()) {
            val msg = "No regression test cases matched testFilter='${testFilter.orEmpty()}'"
            finish(Activity.RESULT_CANCELED, Bundle().apply {
                putString("shortMsg", msg)
                putString("stream", "\nERROR: $msg\n")
            })
            return
        }
        var failed = 0
        val started = System.nanoTime()
        for ((index, case) in cases.withIndex()) {
            fun status() = Bundle().apply {
                putString("id", "InstrumentationTestRunner")
                putString("class", case.suiteName)
                putString("test", case.name)
                putInt("numtests", cases.size)
                putInt("current", index + 1)
            }
            sendStatus(1, status())
            try {
                case.run()
                sendStatus(0, status().apply { putString("stream", ".") })
            } catch (error: Throwable) {
                failed++
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                sendStatus(if (error is AssertionError) -2 else -1, status().apply {
                    putString("stack", trace)
                    putString("stream", "\n${case.name}:\n$trace")
                })
            } finally {
                // Cancellation cases use a dedicated worker; do not let an unexpected interrupt
                // poison the remaining cases or Android's instrumentation result delivery.
                Thread.interrupted()
            }
        }
        val elapsed = (System.nanoTime() - started) / 1_000_000_000.0
        finish(Activity.RESULT_OK, Bundle().apply {
            putInt("tests", cases.size)
            putInt("failures", failed)
            putString("stream", if (failed == 0) {
                "\nTime: $elapsed\n\nOK (${cases.size} tests)\n"
            } else {
                "\nTime: $elapsed\n\nFAILURES!!!\nTests run: ${cases.size}, Failures: $failed\n"
            })
        })
    }
    private fun withTemporaryFixtureTrust(action: () -> Unit) {
        val encoded = fixtureCa ?: return action()
        require(encoded.length in 1..4096)
        val ca = CertificateFactory.getInstance("X.509").generateCertificate(java.util.Base64.getDecoder().decode(encoded).inputStream())
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("temporary-fixture", ca)
        }
        val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
        val original = HttpsURLConnection.getDefaultSSLSocketFactory()
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
            action()
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(original)
        }
    }

}
