package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.holos.reader.remote.ReaderAdaptivePlan
import com.holos.reader.remote.ReaderVerifiedVoiceCatalog
import com.holos.reader.tts.VoiceRole
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.ReaderTheme

internal fun showRemoteAdaptiveNotice(
    activity: Activity,
    theme: ReaderTheme,
    settings: ReaderServerSettings,
    endpoint: ReaderServerSettings.Endpoint,
    onChoice: () -> Unit = {},
) {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    val catalog = settings.overview()?.voiceCatalog
    if (catalog != null) {
        val current = settings.remoteVoicePlan(endpoint)
        val ids = catalog.voices.map { it.id }
        val flashSelected = settings.flashSrWasRequested(endpoint)
        val roleSource = if (flashSelected) settings.overview()?.flashVoiceCatalog?.takeIf { settings.flashSrFor(endpoint) != null }
            else catalog
        val canAssignRoles = roleSource?.voices?.groupBy { it.liveRate to it.offlineRate }?.values?.any { group ->
            group.mapNotNull { voice -> catalog.plan(List(3) { voice.id }) }
                .groupBy { it.liveRate to it.offlineRate }.values.any { it.size > 1 }
        } == true
        val actions = mutableListOf<IconMenuItem>()
        val icon = com.holos.reader.R.drawable.ic_headphones
        if (settings.adaptiveVoiceWasRequested(endpoint) && current == null) actions += IconMenuItem(
            icon,
            tr("Збережений голос змінився", "Saved voice no longer matches"),
            tr("Оберіть голос знову. Озвучення не перемкнеться автоматично.", "Choose a voice again. Narration will not switch automatically."),
            enabled = false,
        ) {}
        actions += IconMenuItem(
            icon, tr("Один голос сервера", "One server voice"),
            current?.takeIf { it.isSingle }?.voiceIds?.first(),
        ) {
            UiTheme.showIconMenuDialog(
                activity, theme, tr("Оберіть голос сервера", "Choose a server voice"),
                ids.map { id ->
                    val picked = checkNotNull(catalog.plan(List(3) { id }))
                    val allowed = settings.canChooseVoiceWithFlashSr(endpoint, picked)
                    IconMenuItem(icon, id, checked = current?.isSingle == true && current.voiceIds.first() == id,
                        enabled = allowed,
                        disabledExplanation = if (allowed) null else tr(
                            "Спершу вимкніть серверний FlashSR.", "Turn off server FlashSR first.",
                        ),
                    ) { if (settings.chooseRemoteVoicePlan(endpoint, picked)) onChoice() }
                },
                cancelLabel = tr("Скасувати", "Cancel"),
                singleChoice = true,
            )
        }
        actions += IconMenuItem(
            icon, tr("Адаптивні ролі", "Adaptive roles"),
            tr("Оповідач, система й діалоги", "Narrator, system, and dialogue"),
            enabled = canAssignRoles,
            disabledExplanation = when {
                canAssignRoles -> null
                flashSelected -> tr("Цей сервер не підтримує FlashSR для адаптивних ролей.", "This server cannot use FlashSR for adaptive roles.")
                else -> tr("Для ролей потрібні два сумісні голоси сервера.", "Roles require two compatible server voices.")
            },
        ) {
            roleSource?.let { source ->
                chooseRoles(activity, theme, source, current, validate = { selected ->
                    catalog.plan(selected)?.let { settings.canChooseVoiceWithFlashSr(endpoint, it) } == true
                }) { plan ->
                    val dryPlan = catalog.plan(plan.voiceIds)
                    if (dryPlan != null && settings.chooseRemoteVoicePlan(endpoint, dryPlan)) onChoice()
                }
            }
        }
        actions += IconMenuItem(icon, tr("Озвучувати на пристрої", "Use on-device narration")) {
            if (settings.disableNarrationIfAllowed(endpoint)) onChoice()
        }
        UiTheme.showIconMenuDialog(activity, theme, tr("Голоси сервера", "Server voices"), actions,
            cancelLabel = tr("Скасувати", "Cancel"))
        return
    }
    UiTheme.showThemedDialog(
        UiTheme.dialogBuilder(activity, theme)
            .setTitle(tr("Адаптивні голоси недоступні віддалено", "Adaptive voices unavailable remotely"))
            .setMessage(tr(
                "Це підключення може використовувати один голос сервера. Щоб зберегти адаптивні голоси, перейдіть на озвучення на пристрої. Локальні налаштування голосів не зміняться.",
                "This connection can use one server voice. To keep adaptive voices, switch to on-device narration. Your on-device voice settings will stay unchanged.",
            ))
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setNeutralButton(tr("На пристрої", "Use on-device")) { _, _ ->
                if (settings.disableNarrationIfAllowed(endpoint)) onChoice()
            }
            .setPositiveButton(tr("Один голос сервера", "Use one server voice")) { _, _ ->
                if (settings.chooseSingleVoice(endpoint)) onChoice()
            },
        theme,
    )
}


private fun chooseRoles(
    activity: Activity,
    theme: ReaderTheme,
    catalog: ReaderVerifiedVoiceCatalog,
    current: ReaderAdaptivePlan?,
    validate: (List<String>) -> Boolean,
    onSelected: (ReaderAdaptivePlan) -> Unit,
) {
    fun tr(uk: String, en: String) = AppStrings.t(activity, uk, en)
    fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
    val colors = UiTheme.palette(theme)
    val ids = catalog.voices.map { it.id }
    val group = catalog.voices.groupBy { it.liveRate to it.offlineRate }.values.firstOrNull { it.size > 1 } ?: return
    val defaults = listOf(group[0].id, group[1].id, group.getOrElse(2) { group[1] }.id)
    val context = UiTheme.dialogBuilder(activity, theme).context
    val status = TextView(context).apply {
        setTextColor(colors.primaryText)
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val form = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), 0, dp(20), dp(12))
    }
    val selectors = VoiceRole.entries.mapIndexed { index, role ->
        val spinner = Spinner(context).apply {
            id = View.generateViewId()
            minimumHeight = dp(48)
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, ids).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(ids.indexOf(current?.voiceIds?.get(index) ?: defaults[index]).coerceAtLeast(0))
        }
        form.addView(TextView(context).apply {
            text = role.label(AppStrings.isEnglish(activity))
            setTextColor(colors.primaryText)
            labelFor = spinner.id
        })
        form.addView(spinner)
        spinner
    }
    form.addView(status)
    val dialog = UiTheme.showThemedDialog(
        UiTheme.dialogBuilder(activity, theme).setTitle(tr("Голоси за ролями", "Assign voices to roles"))
            .setView(ScrollView(context).apply { addView(form) })
            .setNegativeButton(tr("Скасувати", "Cancel"), null)
            .setPositiveButton(tr("Зберегти", "Save"), null),
        theme,
    )
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val selected = selectors.map { ids[it.selectedItemPosition] }
        val plan = catalog.plan(selected)?.takeUnless { it.isSingle }?.takeIf { validate(selected) }
        if (plan == null) {
            status.text = tr("Оберіть щонайменше два голоси з однаковою частотою звуку.",
                "Choose at least two voices with matching audio rates.")
            status.visibility = View.VISIBLE
        } else {
            dialog.dismiss()
            onSelected(plan)
        }
    }
}
