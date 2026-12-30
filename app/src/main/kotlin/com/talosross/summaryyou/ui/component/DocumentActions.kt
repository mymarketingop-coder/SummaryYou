package com.talosross.summaryyou.ui.component

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.talosross.summaryyou.R
import com.talosross.summaryyou.llm.AIProvider
import com.talosross.summaryyou.translate.PdfTranslator
import com.talosross.summaryyou.translate.TargetLanguage
import com.talosross.summaryyou.translate.TranslateService
import com.talosross.summaryyou.translate.viewPdf
import com.talosross.summaryyou.vm.SettingsUiState

/**
 * The Arabic summary button and the two buttons that translate a whole PDF.
 * [pdf] is the PDF already chosen, if any; otherwise a translation button asks for one.
 */
@Composable
internal fun DocumentActions(
    settings: SettingsUiState,
    pdf: Uri?,
    canSummarize: Boolean,
    onSummarizeArabic: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val state by PdfTranslator.state.collectAsState()
    var chosen by rememberSaveable { mutableStateOf(TargetLanguage.ARABIC) }
    var needsKey by rememberSaveable { mutableStateOf(false) }

    fun translate(uri: Uri) {
        PdfTranslator.start(context, uri, chosen, settings.apiKey.orEmpty())
        TranslateService.start(context)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) translate(uri)
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notifications.launch("android.permission.POST_NOTIFICATIONS")
    }

    fun onTranslate(language: TargetLanguage) {
        needsKey = settings.aiProvider != AIProvider.GEMINI || settings.apiKey.isNullOrBlank()
        if (needsKey) return
        chosen = language
        if (pdf != null) translate(pdf) else picker.launch(arrayOf("application/pdf"))
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onSummarizeArabic, enabled = canSummarize, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.summarize_arabic))
        }
        OutlinedButton(
            onClick = { onTranslate(TargetLanguage.FRENCH) },
            enabled = !state.running,
            modifier = Modifier.fillMaxWidth()
        ) { Text(stringResource(R.string.translate_to_french)) }
        OutlinedButton(
            onClick = { onTranslate(TargetLanguage.ARABIC) },
            enabled = !state.running,
            modifier = Modifier.fillMaxWidth()
        ) { Text(stringResource(R.string.translate_to_arabic)) }
        if (needsKey) {
            Text(stringResource(R.string.translate_need_gemini), color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.translate_open_settings))
            }
        }
        if (state.running) {
            LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
        }
        if (state.message.isNotEmpty()) Text(state.message)
        if (state.running) {
            OutlinedButton(onClick = { PdfTranslator.cancel() }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.translate_cancel))
            }
        }
        state.result?.let { result ->
            Button(
                onClick = { runCatching { context.startActivity(viewPdf(result)) } },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.translate_open)) }
        }
    }
}
