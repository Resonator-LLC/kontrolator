//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  ModelScreen.kt
//
//  Which model answers the pilotator. Two kinds, one selection:
//
//  - KONTROLATOR AI, the hosted model: half a turn per request from this phone's
//    wallet. Built in, nothing to configure, cannot be deleted.
//  - MODELS OVER HTTPS, called directly from this phone: Anthropic or any
//    OpenAI-compatible endpoint, with a base URL, a model name and an API key.
//    The key is stored encrypted and only ever shown by its ends.
//
//  Every entry has a Test button, because "is this one working" is the first
//  question and the answer should not need a whole agent run.

package am.resonator.kontrolator.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import am.resonator.kontrolator.AppContainer
import am.resonator.kontrolator.core.pilotator.BackendConfig
import am.resonator.kontrolator.core.pilotator.local.AnthropicProvider
import am.resonator.kontrolator.core.pilotator.local.OpenAiCompatibleProvider
import java.util.UUID
import kotlinx.coroutines.launch

@Composable
fun ModelScreen(container: AppContainer, onClose: () -> Unit) {
    // A full-screen overlay, not a destination: system Back closes it rather than the app.
    BackHandler(onBack = onClose)
    val scope = rememberCoroutineScope()
    val settings by container.pilotatorSettings.collectAsState()
    val walletInfo by container.wallet.info.collectAsState()
    val tests = remember { mutableStateMapOf<String, String>() }
    var editing by remember { mutableStateOf<BackendConfig.Https?>(null) }

    // The hosted row shows the wallet; read it once if nothing has yet.
    LaunchedEffect(settings.selectedId) {
        if (settings.selected is BackendConfig.Hosted && container.wallet.info.value == null) container.wallet.refresh()
    }

    fun test(config: BackendConfig) {
        tests[config.id] = "testing…"
        scope.launch {
            tests[config.id] = container.backendFor(config).test().fold(
                onSuccess = { "ok · $it" },
                onFailure = { "failed · ${it.message}" },
            )
            // Test read the wallet; the row's subtitle should agree with it.
            if (config is BackendConfig.Hosted) container.wallet.refresh()
        }
    }

    // A Surface, not a background: it also sets the content colour, without
    // which the headings drew in the default dark text on this dark sheet.
    Surface(
        Modifier
            .fillMaxSize()
            // Swallow touches so nothing reaches the screen underneath.
            .clickable(enabled = true, onClick = {}),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Model", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Who answers the pilotator: kontrolator AI, paid in turns, or any model you reach over HTTPS with your own key.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onClose) { Text("Done") }
        }

        editing?.let { draft ->
            Editor(
                initial = draft,
                isNew = settings.backends.none { it.id == draft.id },
                savedKey = container.maskedApiKey(draft.id),
                onSave = { config, key ->
                    container.saveBackend(config, key)
                    editing = null
                },
                onCancel = { editing = null },
            )
        }

        // MARK: kontrolator AI
        SectionTitle("Hosted")
        Text(
            "The phone plans on its own and sends photos of the target's screen to kontrolator.com, which asks the model. " +
                "Each AI action costs ½ turn. A task may take several actions.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (hosted in settings.backends.filterIsInstance<BackendConfig.Hosted>()) {
            val selected = settings.selectedId == hosted.id
            EntryCard(
                selected = selected,
                title = hosted.name,
                detail = buildString {
                    append("kontrolator.com")
                    if (selected) append(" · ").append(walletInfo?.let { "${it.balance} turns · ${it.codeGrouped}" } ?: "wallet not read yet")
                },
                testResult = tests[hosted.id],
                onSelect = { container.selectBackend(hosted.id) },
                onTest = { test(hosted) },
                onEdit = null,
                // a second hosted entry is a leftover node from 0.4.x: it may go
                onDelete = if (hosted.id == BackendConfig.BUILT_IN_ID) null else ({ container.removeBackend(hosted.id) }),
            )
        }

        // MARK: HTTPS models
        SectionTitle("Models over HTTPS")
        Text(
            "The phone plans on its own and sends photos of the target's screen straight to that provider. " +
                "The API key is stored encrypted on this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (model in settings.backends.filterIsInstance<BackendConfig.Https>()) {
            EntryCard(
                selected = settings.selectedId == model.id,
                title = model.name,
                detail = "${model.style.label} · ${model.host} · ${model.model} · ${container.maskedApiKey(model.id)}",
                testResult = tests[model.id],
                onSelect = { container.selectBackend(model.id) },
                onTest = { test(model) },
                onEdit = { editing = model },
                onDelete = { container.removeBackend(model.id) },
            )
        }
        OutlinedButton(onClick = {
            editing = BackendConfig.Https(
                UUID.randomUUID().toString(), "", BackendConfig.Style.ANTHROPIC, AnthropicProvider.DEFAULT_BASE_URL, "",
            )
        }) { Text("Add model") }
    }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun EntryCard(
    selected: Boolean,
    title: String,
    detail: String,
    testResult: String?,
    onSelect: () -> Unit,
    onTest: () -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            )
            .clickable(onClick = onSelect)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected, onClick = onSelect)
            Column(Modifier.weight(1f)) {
                Text(title.ifBlank { "(unnamed)" }, style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onTest) { Text("Test") }
            if (onEdit != null) TextButton(onClick = onEdit) { Text("Edit") }
            if (onDelete != null) TextButton(onClick = onDelete) { Text("Delete") }
        }
        testResult?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = if (it.startsWith("failed")) MaterialTheme.colorScheme.error else Color.Unspecified,
                modifier = Modifier.padding(start = 48.dp, bottom = 4.dp),
            )
        }
    }
}

@Composable
private fun Editor(
    initial: BackendConfig.Https,
    isNew: Boolean,
    savedKey: String,
    onSave: (BackendConfig, String?) -> Unit,
    onCancel: () -> Unit,
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var style by remember(initial.id) { mutableStateOf(initial.style) }
    var baseUrl by remember(initial.id) { mutableStateOf(initial.baseUrl) }
    var model by remember(initial.id) { mutableStateOf(initial.model) }
    var apiKey by remember(initial.id) { mutableStateOf("") }
    var problem by remember(initial.id) { mutableStateOf<String?>(null) }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            (if (isNew) "Add " else "Edit ") + "model over HTTPS",
            style = MaterialTheme.typography.titleSmall,
        )
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())

        run {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                BackendConfig.Style.entries.forEachIndexed { index, option ->
                    SegmentedButton(
                        selected = style == option,
                        onClick = {
                            // Swap the prefilled address along with the style, but never a typed one.
                            val defaults = listOf(AnthropicProvider.DEFAULT_BASE_URL, OpenAiCompatibleProvider.DEFAULT_BASE_URL, "")
                            if (baseUrl.trim() in defaults) {
                                baseUrl = if (option == BackendConfig.Style.ANTHROPIC) AnthropicProvider.DEFAULT_BASE_URL
                                else OpenAiCompatibleProvider.DEFAULT_BASE_URL
                            }
                            style = option
                        },
                        shape = SegmentedButtonDefaults.itemShape(index, BackendConfig.Style.entries.size),
                    ) { Text(option.label) }
                }
            }
            OutlinedTextField(
                baseUrl, { baseUrl = it }, label = { Text("Base URL (https://)") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                model, { model = it },
                label = { Text(if (style == BackendConfig.Style.ANTHROPIC) "Model (e.g. claude-opus-5)" else "Model (e.g. gpt-5)") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                apiKey, { apiKey = it },
                label = { Text(if (isNew) "API key" else "API key (saved: $savedKey — leave empty to keep)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val issue = BackendConfig.problemWith(baseUrl, model)
                if (issue != null) {
                    problem = issue
                    return@Button
                }
                val config = BackendConfig.Https(initial.id, name.trim().ifBlank { model.trim() }, style, baseUrl.trim().trimEnd('/'), model.trim())
                onSave(config, apiKey.takeIf { isNew || it.isNotBlank() })
            }) { Text("Save") }
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}
