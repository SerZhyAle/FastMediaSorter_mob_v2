package com.sza.fastmediasorter.ui.dialog

import android.content.Context
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailabilityAccessor
import com.sza.fastmediasorter.domain.delivery.DeliverableSet
import com.sza.fastmediasorter.domain.models.TranslationFontFamily
import com.sza.fastmediasorter.domain.models.TranslationFontSize
import com.sza.fastmediasorter.domain.models.TranslationSessionSettings
import com.sza.fastmediasorter.domain.ocr.OcrLanguageCatalog
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.delivery.DeliveryEnableInterceptorEntryPoint
import com.sza.fastmediasorter.ui.player.helpers.LanguageFlagFormatter
import com.sza.fastmediasorter.ui.player.helpers.TranslationLanguageCatalog
import com.sza.fastmediasorter.util.showBoundToHost
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale

/**
 * Binding-free translation/OCR settings dialog (S0410, extracted from `TranslationButtonManager` so
 * any host can open it). Lets the user pick source/target language, the Lens overlay style, and
 * font size/family; confirming persists the settings and enables translation. The host-specific
 * "apply the new settings to the active viewers/overlays" step is supplied via [onApplied] - the
 * in-app player passes its apply block; the standalone host omits it and re-reads settings on next use.
 */
object TranslationSettingsDialog {

    private const val REQ_SETTINGS_LANGUAGE_PREFIX = "translation_settings_language_"

    fun show(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        settingsRepository: SettingsRepository,
        onApplied: ((TranslationSessionSettings) -> Unit)? = null,
    ) {
        if (!CapabilityAvailabilityAccessor.isTranslationAvailable(context)) {
            Timber.d("TranslationSettingsDialog: not available - translation capability is off")
            return
        }

        val dialogView = android.view.LayoutInflater.from(context)
            .inflate(R.layout.dialog_translation_settings, null)
        val dialog = MaterialAlertDialogBuilder(context)
            .setView(dialogView)
            .create()

        lifecycleOwner.lifecycleScope.launch {
            val settings = settingsRepository.getSettings().first()

            val interfaceLang = settings.language
            var selectedSourceLang = settings.translationSourceLanguage
            var selectedTargetLang = settings.translationTargetLanguage
            var selectedOcrLang = settings.ocrLanguage

            val sourceLanguageCodes = TranslationLanguageCatalog.buildSourceLanguageList(interfaceLang).map { it.code }.toSet()
            val targetLanguageCodes = TranslationLanguageCatalog.buildTargetLanguageList(interfaceLang).map { it.code }.toSet()

            val sourceLanguageView = dialogView.findViewById<TextView>(R.id.spinnerSourceLanguage)
            val targetLanguageView = dialogView.findViewById<TextView>(R.id.spinnerTargetLanguage)
            val ocrLanguageView = dialogView.findViewById<TextView>(R.id.spinnerOcrLanguage)
            val btnSwapLanguages = dialogView.findViewById<android.widget.ImageButton>(R.id.btnSwapLanguages)
            val switchLensStyle = dialogView.findViewById<com.sza.fastmediasorter.ui.common.widget.SettingsToggleRow>(R.id.switchLensStyle)
            // S0567: font size/family dropdowns migrated from raw Spinner to SettingsDropdownRow (ADR-1).
            val spinnerFontSize = dialogView.findViewById<com.sza.fastmediasorter.ui.common.widget.SettingsDropdownRow>(R.id.spinnerFontSize)
            val spinnerFontFamily = dialogView.findViewById<com.sza.fastmediasorter.ui.common.widget.SettingsDropdownRow>(R.id.spinnerFontFamily)
            val btnOk = dialogView.findViewById<android.widget.Button>(R.id.btnOk)
            val btnCancel = dialogView.findViewById<android.widget.Button>(R.id.btnCancel)

            fun updateLanguageViews() {
                applyLanguageLabel(
                    context,
                    sourceLanguageView,
                    selectedSourceLang,
                    interfaceLang,
                    R.string.translation_source_language
                )
                applyLanguageLabel(
                    context, targetLanguageView, selectedTargetLang, interfaceLang,
                    R.string.translation_target_language
                )
                applyOcrLanguageLabel(context, ocrLanguageView, selectedOcrLang, interfaceLang)
            }

            ocrLanguageView.setOnClickListener {
                showOcrLanguagePicker(context, selectedOcrLang, interfaceLang) { code ->
                    selectedOcrLang = code
                    updateLanguageViews()
                }
            }

            sourceLanguageView.setOnClickListener {
                showLanguagePicker(
                    context,
                    selectedCode = selectedSourceLang,
                    mode = SearchableLanguagePickerDialog.Mode.SOURCE,
                    interfaceLanguage = interfaceLang
                ) { code ->
                    selectedSourceLang = code
                    updateLanguageViews()
                }
            }

            targetLanguageView.setOnClickListener {
                showLanguagePicker(
                    context,
                    selectedCode = selectedTargetLang,
                    mode = SearchableLanguagePickerDialog.Mode.TARGET,
                    interfaceLanguage = interfaceLang
                ) { code ->
                    selectedTargetLang = code
                    updateLanguageViews()
                }
            }

            val fontSizeOptions = TranslationFontSize.values()
            val fontSizeNames = fontSizeOptions.map { context.getString(it.stringResId) as CharSequence }
            spinnerFontSize.setEntries(fontSizeNames)

            val fontFamilyOptions = TranslationFontFamily.values()
            val fontFamilyNames = fontFamilyOptions.map { context.getString(it.stringResId) as CharSequence }
            spinnerFontFamily.setEntries(fontFamilyNames)

            updateLanguageViews()
            switchLensStyle.isChecked = settings.translationLensStyle

            val savedFontSize = try {
                TranslationFontSize.valueOf(settings.ocrDefaultFontSize)
            } catch (e: Exception) {
                TranslationFontSize.AUTO
            }
            val savedFontFamily = try {
                TranslationFontFamily.valueOf(settings.ocrDefaultFontFamily)
            } catch (e: Exception) {
                TranslationFontFamily.DEFAULT
            }
            val fontSizeIndex = fontSizeOptions.indexOf(savedFontSize)
            val fontFamilyIndex = fontFamilyOptions.indexOf(savedFontFamily)
            spinnerFontSize.setSelection(fontSizeIndex.coerceAtLeast(0))
            spinnerFontFamily.setSelection(fontFamilyIndex.coerceAtLeast(0))

            btnSwapLanguages.setOnClickListener {
                if (
                    selectedSourceLang != "auto" &&
                    selectedSourceLang in targetLanguageCodes &&
                    selectedTargetLang in sourceLanguageCodes
                ) {
                    val oldSource = selectedSourceLang
                    selectedSourceLang = selectedTargetLang
                    selectedTargetLang = oldSource
                    updateLanguageViews()
                }
            }

            btnCancel.setOnClickListener { dialog.dismiss() }

            btnOk.setOnClickListener {
                val newLensStyle = switchLensStyle.isChecked
                val newFontSize = fontSizeOptions[spinnerFontSize.getSelectedIndex()]
                val newFontFamily = fontFamilyOptions[spinnerFontFamily.getSelectedIndex()]

                // Confirming these settings turns translation ON, so gate on the TRANSLATION
                // deliverable being installed; on refusal close without enabling.
                val applyAndPersist = {
                    lifecycleOwner.lifecycleScope.launch {
                        settingsRepository.updateSettings { current ->
                            current.copy(
                                translationSourceLanguage = selectedSourceLang,
                                translationTargetLanguage = selectedTargetLang,
                                ocrLanguage = selectedOcrLang,
                                translationLensStyle = newLensStyle,
                                enableTranslation = true,
                                ocrDefaultFontSize = newFontSize.name,
                                ocrDefaultFontFamily = newFontFamily.name
                            )
                        }

                        val newSessionSettings = TranslationSessionSettings(
                            fontSize = newFontSize,
                            fontFamily = newFontFamily
                        )
                        Toast.makeText(
                            context,
                            context.getString(R.string.settings_saved),
                            Toast.LENGTH_SHORT
                        ).show()
                        // Host applies the new settings to its active viewers/overlays (in-app only).
                        onApplied?.invoke(newSessionSettings)
                    }
                    // Dismiss synchronously (matches the in-app behaviour); the save runs in the
                    // launched coroutine above. Keeping this as the lambda's last statement makes
                    // applyAndPersist a () -> Unit, the type requireInstalled's onReady expects.
                    dialog.dismiss()
                }

                val gateActivity = context as? FragmentActivity
                if (gateActivity != null) {
                    EntryPointAccessors.fromApplication(
                        context.applicationContext,
                        DeliveryEnableInterceptorEntryPoint::class.java
                    ).deliveryEnableInterceptor().requireInstalled(
                        gateActivity,
                        DeliverableSet.TRANSLATION,
                        onReady = applyAndPersist,
                        onUnavailable = { dialog.dismiss() }
                    )
                } else {
                    applyAndPersist()
                }
            }

            // Enter reuses the view's own confirm button; Escape dismisses without applying,
            // matching btnCancel.
            DialogKeyboardDelegate.applyTo(dialog, onHelp = null, helpSurfaceId = "dialog_translation_settings") {
                btnOk.performClick()
            }
            dialog.showBoundToHost(context)
                ?.let { DialogHelpEntryManager.installButton(it, "dialog_translation_settings") }
        }
    }

    /**
     * S1214: the pick comes back through a FragmentResult keyed per [mode], so the source and target
     * pickers of this dialog never cross. The listener can only be registered here, at open time -
     * this host is a plain AlertDialog and is not itself restored after host recreation, so a pick
     * made across a recreation has no dialog left to return to and stays pending until reopened.
     */
    private fun showLanguagePicker(
        context: Context,
        selectedCode: String,
        mode: SearchableLanguagePickerDialog.Mode,
        interfaceLanguage: String,
        onSelected: (String) -> Unit
    ) {
        val fragmentActivity = context as? FragmentActivity
        if (fragmentActivity == null) {
            Timber.w("TranslationSettingsDialog: cannot show language picker without FragmentActivity context")
            return
        }
        val manager = fragmentActivity.supportFragmentManager
        val tag = "${SearchableLanguagePickerDialog.TAG}_settings_${mode.name}"
        if (manager.findFragmentByTag(tag) != null) return
        val requestKey = "$REQ_SETTINGS_LANGUAGE_PREFIX${mode.name}"
        manager.setFragmentResultListener(requestKey, fragmentActivity) { _, bundle ->
            bundle.getString(SearchableLanguagePickerDialog.RESULT_LANGUAGE_CODE)?.let(onSelected)
        }
        SearchableLanguagePickerDialog.newInstance(
            selectedCode = selectedCode,
            mode = mode,
            interfaceLanguage = interfaceLanguage,
            requestKey = requestKey
        ).show(manager, tag)
    }

    /** Empty [selectedCode] stores "follow the translation source"; every other entry is a catalogue language. */
    private fun showOcrLanguagePicker(
        context: Context,
        selectedCode: String,
        interfaceLanguage: String,
        onSelected: (String) -> Unit
    ) {
        val displayLocale = Locale.forLanguageTag(interfaceLanguage)
        val codes = listOf("") + OcrLanguageCatalog.languages.map { it.mlKitCode }
        val labels = codes.map { ocrLanguageName(context, it, displayLocale) as CharSequence }.toTypedArray()
        val checked = codes.indexOfFirst { it.equals(selectedCode, ignoreCase = true) }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.translation_ocr_language)
            .setSingleChoiceItems(labels, checked) { picker, which ->
                onSelected(codes[which])
                picker.dismiss()
            }
            .show()
    }

    private fun applyOcrLanguageLabel(context: Context, view: TextView, code: String, interfaceLanguage: String) {
        val name = ocrLanguageName(context, code, Locale.forLanguageTag(interfaceLanguage))
        view.text = name
        view.contentDescription = "${context.getString(R.string.translation_ocr_language)}: $name"
    }

    private fun ocrLanguageName(context: Context, code: String, displayLocale: Locale): String {
        val language = OcrLanguageCatalog.byMlKitCode(code)
        return when {
            code.isBlank() -> context.getString(R.string.translation_ocr_language_follow_source)
            language != null -> OcrLanguageCatalog.displayName(language.tag, displayLocale)
            else -> code.uppercase(Locale.ROOT)
        }
    }

    private fun applyLanguageLabel(
        context: Context,
        view: TextView,
        code: String,
        interfaceLanguage: String,
        @androidx.annotation.StringRes titleRes: Int
    ) {
        val displayLocale = Locale.forLanguageTag(interfaceLanguage)
        val item = TranslationLanguageCatalog.findLanguage(code, displayLocale)
            ?: TranslationLanguageCatalog.findLanguage("en", displayLocale)
        if (item != null) {
            LanguageFlagFormatter.applyLabel(view, item)
            view.contentDescription =
                "${context.getString(titleRes)}: ${LanguageFlagFormatter.plainLabel(context, item)}"
        } else {
            val fallback = code.uppercase(Locale.ROOT)
            view.text = fallback
            view.contentDescription = "${context.getString(titleRes)}: $fallback"
        }
    }
}
