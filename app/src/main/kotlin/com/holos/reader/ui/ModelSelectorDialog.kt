package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.holos.reader.tts.AccelerationCapability
import com.holos.reader.tts.DeviceCapabilityScanner
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.HolosModelManager
import com.holos.reader.tts.LiteRtBundle
import com.holos.reader.tts.LiteRtRuntime
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TtsModelCatalog
import com.holos.reader.tts.TtsModelId
import com.holos.reader.tts.TtsModelSpec
import java.util.Locale

/**
 * Hardware-aware TTS Model Selector dialog shown on first launch (when no model is installed)
 * and anytime from Library menu or Reader Settings -> TTS.
 *
 * Scans CPU/RAM/GPU via [DeviceCapabilityScanner] and OpenCL GPU availability via
 * [AccelerationCapability.hasOpenClLibrary], highlights the best-fitting model with
 * a `★ Recommended` badge, and includes HolosTTS GPU (LiteRT) as a first-class option.
 */
object ModelSelectorDialog {

    fun show(
        activity: Activity,
        prefs: ReaderPreferences,
        isFirstLaunch: Boolean = false,
        onLiteRtSelected: (() -> Unit)? = null,
        onLiteRtDelete: (() -> Unit)? = null,
        onModelSelected: (TtsModelId) -> Unit,
    ) {
        val en = AppStrings.isEnglish(activity)
        val pal = UiTheme.palette(prefs.theme)
        val report = DeviceCapabilityScanner.scan(activity)
        val activeModel = prefs.selectedTtsModelId
        val downloaded = HolosModelManager.downloadedModels(activity).toSet()

        val liteRtSupported = LiteRtRuntime.available && LiteRtBundle.hasSupportedAbi() && onLiteRtSelected != null
        val liteRtInstalled = liteRtSupported && LiteRtBundle.isInstalled(activity)
        val probedReport = HolosEngineHolder.loadValidProbeReport(activity, activeModel, prefs.cpuThreads)
        val liteRtProbedDisabled = AccelerationCapability.isBackendDisabledByProbe(
            probedReport?.entryFor(HolosEngineHolder.EP_LITERT)
        )
        val liteRtRecommended = liteRtSupported && AccelerationCapability.hasOpenClLibrary() && !liteRtProbedDisabled
        val liteRtActive = liteRtInstalled && activeModel != TtsModelId.SUPERTONIC_3 &&
            prefs.onnxAccelerator == HolosEngineHolder.EP_LITERT

        fun d(dp: Int): Int = (dp * activity.resources.displayMetrics.density).toInt()

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(10), d(16), d(10))
        }

        val hwBanner = TextView(activity).apply {
            text = report.summary(en) + if (liteRtRecommended) {
                if (en) " · OpenCL GPU" else " · OpenCL GPU"
            } else ""
            textSize = 12f
            setTextColor(pal.accentBlue)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(d(12), d(8), d(12), d(8))
            background = UiTheme.rounded(pal.activeCardBg, d(10).toFloat())
        }
        container.addView(
            hwBanner,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(12) },
        )

        var dialogRef: AlertDialog? = null

        fun buildCard(
            titleText: String,
            statusText: String,
            qualityBadge: String,
            isRecommended: Boolean,
            recommendedLabel: String,
            isActive: Boolean,
            isInstalled: Boolean,
            summaryText: String,
            hintText: String,
            deleteActionLabel: String? = null,
            onDeleteClick: (() -> Unit)? = null,
            onClick: () -> Unit,
        ): LinearLayout {
            val borderColor = if (isActive || isRecommended) pal.accentBlue else pal.divider
            val borderWidth = if (isActive || isRecommended) d(2) else 1

            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(d(14), d(12), d(14), d(12))
                background = UiTheme.rounded(pal.cardBg, d(14).toFloat(), borderColor, borderWidth)
                isClickable = true
                isFocusable = true

                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val titleTv = TextView(activity).apply {
                    text = titleText
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(pal.primaryText)
                }
                topRow.addView(titleTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                val statusTv = TextView(activity).apply {
                    text = statusText
                    textSize = 11.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (isActive || isInstalled) pal.accentBlue else pal.secondaryText)
                    setPadding(d(8), d(3), d(8), d(3))
                    background = UiTheme.rounded(
                        if (isActive || isInstalled) pal.activeCardBg else pal.sheetBg,
                        d(8).toFloat(),
                    )
                }
                topRow.addView(statusTv)
                addView(topRow)

                val metaRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val ratingTv = TextView(activity).apply {
                    text = qualityBadge
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(pal.accentBlue)
                }
                metaRow.addView(ratingTv)

                if (isRecommended) {
                    val recTv = TextView(activity).apply {
                        text = recommendedLabel
                        textSize = 11.5f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(pal.accentBlue)
                    }
                    metaRow.addView(recTv)
                }
                addView(metaRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) })

                val descTv = TextView(activity).apply {
                    text = summaryText
                    textSize = 12.5f
                    setTextColor(pal.secondaryText)
                }
                addView(descTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(5) })

                val bottomRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val hintTv = TextView(activity).apply {
                    text = hintText
                    textSize = 11.5f
                    setTextColor(pal.mutedText)
                }
                bottomRow.addView(hintTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (deleteActionLabel != null && onDeleteClick != null) {
                    val delTv = TextView(activity).apply {
                        text = deleteActionLabel
                        textSize = 11.5f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(pal.secondaryText)
                        setPadding(d(10), d(4), d(10), d(4))
                        background = UiTheme.rounded(pal.sheetBg, d(8).toFloat())
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            dialogRef?.dismiss()
                            onDeleteClick()
                        }
                    }
                    bottomRow.addView(delTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = d(8) })
                }
                addView(bottomRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(4) })

                setOnClickListener {
                    dialogRef?.dismiss()
                    onClick()
                }
            }
        }

        fun buildLiteRtCard(): LinearLayout {
            val mb = String.format(Locale.US, "%.0f", LiteRtBundle.totalSizeBytes / (1024.0 * 1024.0))
            val statusText = when {
                liteRtActive -> if (en) "✓ Active" else "✓ Активна"
                liteRtInstalled -> if (en) "✓ Ready" else "✓ Готова"
                else -> "~$mb ${if (en) "MB" else "МБ"}"
            }
            return buildCard(
                titleText = if (en) "HolosTTS GPU (LiteRT)" else "HolosTTS GPU (LiteRT)",
                statusText = statusText,
                qualityBadge = "★★★★★ 4.9/5",
                isRecommended = liteRtRecommended,
                recommendedLabel = if (en) "  ★ Recommended for your GPU" else "  ★ Рекомендовано для вашого GPU",
                isActive = liteRtActive,
                isInstalled = liteRtInstalled,
                summaryText = if (en) {
                    "GPU-accelerated Ukrainian neural TTS (OpenCL) · 27 voices · fastest on Snapdragon/Adreno & Mali GPUs"
                } else {
                    "Український нейро-TTS із GPU-прискоренням (OpenCL) · 27 голосів · найшвидший на Snapdragon/Adreno та Mali"
                },
                hintText = if (en) {
                    "Official Hugging Face bundle (~$mb MB) · SHA-256 · standalone"
                } else {
                    "Офіційний комплект Hugging Face (~$mb МБ) · SHA-256 · автономно"
                },
                deleteActionLabel = if (liteRtInstalled && onLiteRtDelete != null) {
                    if (en) "Delete" else "Видалити"
                } else null,
                onDeleteClick = if (liteRtInstalled) onLiteRtDelete else null,
                onClick = { onLiteRtSelected?.invoke() },
            )
        }

        fun buildModelCard(spec: TtsModelSpec): LinearLayout {
            val isRecommended = !liteRtRecommended && (spec.id == report.recommendedModel)
            val isInstalled = spec.id in downloaded
            val isActive = (spec.id == activeModel && isInstalled && !liteRtActive)
            val statusText = when {
                isActive -> if (en) "✓ Active" else "✓ Активна"
                isInstalled -> if (en) "✓ Ready" else "✓ Готова"
                else -> "~${spec.approxSizeMb} ${if (en) "MB" else "МБ"}"
            }
            return buildCard(
                titleText = spec.displayName(en),
                statusText = statusText,
                qualityBadge = spec.qualityBadge,
                isRecommended = isRecommended,
                recommendedLabel = if (en) "  ★ Recommended for your device" else "  ★ Рекомендовано для вашого пристрою",
                isActive = isActive,
                isInstalled = isInstalled,
                summaryText = spec.summary(en),
                hintText = spec.hardwareHint(en),
                onClick = { onModelSelected(spec.id) },
            )
        }

        if (liteRtSupported && liteRtRecommended) {
            container.addView(
                buildLiteRtCard(),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) },
            )
        }

        val ordered = if (isFirstLaunch) {
            TtsModelCatalog.all.sortedByDescending { it.id == report.recommendedModel }
        } else {
            TtsModelCatalog.all
        }

        for (spec in ordered) {
            container.addView(
                buildModelCard(spec),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) },
            )
        }

        if (liteRtSupported && !liteRtRecommended) {
            container.addView(
                buildLiteRtCard(),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = d(10) },
            )
        }

        val noteTv = TextView(activity).apply {
            text = if (en) {
                "You can switch or add models anytime in Settings → Audio."
            } else {
                "Змінити або додати модель можна будь-коли в Налаштуваннях → Озвучення."
            }
            textSize = 11.5f
            setTextColor(pal.mutedText)
        }
        container.addView(noteTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = d(2) })

        val scroll = ScrollView(activity).apply { addView(container) }

        val title = if (isFirstLaunch) {
            if (en) "Choose Offline Voice Model" else "Оберіть офлайн-модель озвучення"
        } else {
            if (en) "TTS Voice Model" else "Модель озвучення TTS"
        }

        val builder = UiTheme.dialogBuilder(activity, prefs.theme)
            .setTitle(title)
            .setView(scroll)
            .setNegativeButton(if (en) "Later" else "Пізніше", null)

        dialogRef = UiTheme.showThemedDialog(builder, prefs.theme)
    }
}
