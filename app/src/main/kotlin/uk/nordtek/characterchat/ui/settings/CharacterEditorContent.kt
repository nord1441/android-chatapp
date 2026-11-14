package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.avatar.Emotion
import java.io.File
import java.util.Locale

data class CharacterEditorCallbacks(
    val onBack: () -> Unit = {},
    val onName: (String) -> Unit = {},
    val onPersona: (String) -> Unit = {},
    val onPickModel: () -> Unit = {},
    val onClearModel: () -> Unit = {},
    val onPickMotions: () -> Unit = {},
    val onRemoveIdle: (String) -> Unit = {},
    val onSuggestMorphs: () -> Unit = {},
    val onAddMorph: (Emotion) -> Unit = {},
    val onMorphName: (Emotion, Int, String) -> Unit = { _, _, _ -> },
    val onMorphWeight: (Emotion, Int, Float) -> Unit = { _, _, _ -> },
    val onRemoveMorph: (Emotion, Int) -> Unit = { _, _ -> },
    val onPickAction: (Emotion) -> Unit = {},
    val onClearAction: (Emotion) -> Unit = {},
    val onX: (Float) -> Unit = {},
    val onY: (Float) -> Unit = {},
    val onScale: (Float) -> Unit = {},
    val onRotY: (Float) -> Unit = {},
    val onResetTransform: () -> Unit = {},
    val onSave: () -> Unit = {},
    val onConfirmDiscard: () -> Unit = {},
    val onDismissDiscard: () -> Unit = {},
    val onRequestExport: () -> Unit = {},
    val onConfirmExport: () -> Unit = {},
    val onDismissExport: () -> Unit = {},
    val onExportShown: () -> Unit = {},
)

object EditorTags {
    const val NAME = "editor_name"
    const val PERSONA = "editor_persona"
    fun morphName(e: Emotion, key: Int) = "morph_name_${e.tag}_$key"
    fun morphWeight(e: Emotion, key: Int) = "morph_weight_${e.tag}_$key"
    fun emotionHeader(e: Emotion) = "emotion_header_${e.tag}"
    const val EXPORT = "editor_export"
    const val SLIDER_X = "slider_x"
    const val SLIDER_Y = "slider_y"
    const val SLIDER_SCALE = "slider_scale"
    const val SLIDER_ROT = "slider_rot"
}

@Composable
internal fun emotionLabel(e: Emotion): String = stringResource(
    when (e) {
        Emotion.NEUTRAL -> R.string.emotion_neutral
        Emotion.JOY -> R.string.emotion_joy
        Emotion.SAD -> R.string.emotion_sad
        Emotion.ANGRY -> R.string.emotion_angry
        Emotion.SURPRISED -> R.string.emotion_surprised
        Emotion.TROUBLED -> R.string.emotion_troubled
        Emotion.SHY -> R.string.emotion_shy
    },
)

@Composable
internal fun problemText(p: ImportProblem): String = stringResource(
    when (p) {
        ImportProblem.NO_PMX -> R.string.editor_err_no_pmx
        ImportProblem.INVALID_PATH -> R.string.editor_err_bad_path
        ImportProblem.IO -> R.string.editor_err_io
        ImportProblem.TOO_LARGE -> R.string.editor_err_too_large
        ImportProblem.NOT_VMD -> R.string.editor_err_not_vmd
    },
)

/** Stateless character form. All pickers / persistence are callbacks; see [CharacterEditorViewModel]. */
@Composable
fun CharacterEditorContent(state: CharacterEditorState, cb: CharacterEditorCallbacks, modifier: Modifier = Modifier) {
    SettingsScaffold(
        title = stringResource(if (state.isNew) R.string.editor_title_new else R.string.editor_title_edit),
        onBack = cb.onBack,
        modifier = modifier,
    ) {
        when {
            state.loading -> Unit
            state.loadFailed -> Text(stringResource(R.string.editor_load_failed), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(24.dp))
            else -> Form(state, cb)
        }
    }
    if (state.confirmExport) {
        AlertDialog(
            onDismissRequest = cb.onDismissExport,
            title = { Text(stringResource(R.string.editor_export_confirm_title)) },
            text = { Text(stringResource(R.string.editor_export_confirm_body)) },
            confirmButton = { TextButton(onClick = cb.onConfirmExport) { Text(stringResource(R.string.editor_export_confirm_ok)) } },
            dismissButton = { TextButton(onClick = cb.onDismissExport) { Text(stringResource(R.string.editor_keep_editing)) } },
        )
    }
    if (state.confirmDiscard) {
        AlertDialog(
            onDismissRequest = cb.onDismissDiscard,
            title = { Text(stringResource(R.string.editor_discard_title)) },
            text = { Text(stringResource(R.string.editor_discard_body)) },
            confirmButton = { TextButton(onClick = cb.onConfirmDiscard) { Text(stringResource(R.string.editor_discard)) } },
            dismissButton = { TextButton(onClick = cb.onDismissDiscard) { Text(stringResource(R.string.editor_keep_editing)) } },
        )
    }
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })

@Composable
private fun ErrorText(text: String) =
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Form(state: CharacterEditorState, cb: CharacterEditorCallbacks) {
    val d = state.draft
    val busy = state.busy != EditorBusy.NONE
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // ---- name + persona
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = d.name,
                onValueChange = cb.onName,
                label = { Text(stringResource(R.string.editor_name)) },
                singleLine = true,
                isError = state.nameError,
                supportingText = if (state.nameError) ({ Text(stringResource(R.string.editor_name_error)) }) else null,
                modifier = Modifier.fillMaxWidth().testTag(EditorTags.NAME),
            )
            OutlinedTextField(
                value = d.persona,
                onValueChange = cb.onPersona,
                label = { Text(stringResource(R.string.editor_persona)) },
                minLines = 4,
                maxLines = 12,
                supportingText = {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.editor_persona_hint), modifier = Modifier.weight(1f))
                        Text(stringResource(R.string.editor_persona_counter, d.persona.length, CharacterInput.PERSONA_MAX))
                    }
                },
                modifier = Modifier.fillMaxWidth().testTag(EditorTags.PERSONA),
            )
        }

        // ---- model
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle(stringResource(R.string.editor_section_model))
                Text(
                    if (d.modelPmx != null) stringResource(R.string.character_model_loaded) + "：" + displayName(d.modelPmx) else stringResource(R.string.character_model_missing),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(onClick = cb.onPickModel, enabled = !busy, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                        Text(stringResource(if (d.modelPmx == null) R.string.editor_model_pick else R.string.editor_model_replace))
                    }
                    if (d.modelPmx != null) {
                        TextButton(onClick = cb.onClearModel, enabled = !busy, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                            Text(stringResource(R.string.editor_model_clear))
                        }
                    }
                }
                if (state.busy == EditorBusy.MODEL) BusyRow(stringResource(R.string.editor_model_busy))
                state.modelProblem?.let { ErrorText(problemText(it)) }
            }
        }

        // ---- idle motions
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle(stringResource(R.string.editor_section_idle))
                if (d.idleVmds.isEmpty()) Text(stringResource(R.string.editor_idle_empty), style = MaterialTheme.typography.bodyMedium)
                d.idleVmds.forEach { path ->
                    val label = displayName(path)
                    val removeDesc = removeDescription(label)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton(
                            onClick = { cb.onRemoveIdle(path) },
                            modifier = Modifier.sizeIn(minHeight = 48.dp).semantics { contentDescription = removeDesc },
                        ) { Text(stringResource(R.string.common_delete)) }
                    }
                }
                OutlinedButton(onClick = cb.onPickMotions, enabled = !busy, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.editor_idle_add))
                }
                if (state.busy == EditorBusy.MOTION) BusyRow(stringResource(R.string.editor_model_busy))
                state.motionProblem?.let { ErrorText(problemText(it)) }
            }
        }

        // ---- emotion mapping
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionTitle(stringResource(R.string.editor_section_emotion))
                if (state.morphNames.isNotEmpty()) {
                    OutlinedButton(onClick = cb.onSuggestMorphs, enabled = !busy, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                        Text(stringResource(R.string.editor_morph_autofill))
                    }
                    Text(stringResource(R.string.editor_morph_autofill_note), style = MaterialTheme.typography.bodySmall)
                }
                Emotion.entries.forEachIndexed { i, e ->
                    if (i > 0) HorizontalDivider()
                    EmotionSection(e, d.emotions[e] ?: EmotionDraft(), state.morphNames, busy, cb)
                }
            }
        }

        // ---- transform
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionTitle(stringResource(R.string.editor_section_transform))
                Text(stringResource(R.string.editor_transform_note), style = MaterialTheme.typography.bodySmall)
                TransformSlider(stringResource(R.string.editor_transform_x, fmt(d.x)), d.x, CharacterInput.X_MIN..CharacterInput.X_MAX, EditorTags.SLIDER_X, cb.onX)
                TransformSlider(stringResource(R.string.editor_transform_y, fmt(d.y)), d.y, CharacterInput.Y_MIN..CharacterInput.Y_MAX, EditorTags.SLIDER_Y, cb.onY)
                TransformSlider(stringResource(R.string.editor_transform_scale, fmt(d.scale)), d.scale, CharacterInput.SCALE_MIN..CharacterInput.SCALE_MAX, EditorTags.SLIDER_SCALE, cb.onScale)
                TransformSlider(stringResource(R.string.editor_transform_rot, d.rotYDeg.toInt().toString()), d.rotYDeg, CharacterInput.ROT_MIN..CharacterInput.ROT_MAX, EditorTags.SLIDER_ROT, cb.onRotY)
                TextButton(onClick = cb.onResetTransform, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.editor_transform_reset)) }
            }
        }

        if (state.saveFailed) ErrorText(stringResource(R.string.editor_save_failed))
        Button(onClick = cb.onSave, enabled = !busy, modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)) {
            Text(stringResource(R.string.editor_save))
        }
        OutlinedButton(
            onClick = cb.onRequestExport,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp).testTag(EditorTags.EXPORT),
        ) {
            Text(stringResource(R.string.editor_export_card))
        }
        if (state.exporting) BusyRow(stringResource(R.string.editor_export_busy))
        state.exportProblem?.let { ErrorText(cardProblemText(it)) }
    }
}

@Composable
private fun BusyRow(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(Modifier.padding(2.dp).sizeIn(maxWidth = 24.dp, maxHeight = 24.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun removeDescription(label: String) = stringResource(R.string.editor_remove_desc, label)

/** File name without the generated token prefix. */
internal fun displayName(path: String): String {
    val n = File(path).name
    return if (n.endsWith(".vmd", ignoreCase = true) && '-' in n) n.substringAfter('-') else n
}

private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

@Composable
private fun TransformSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, tag: String, onChange: (Float) -> Unit) {
    Column {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            modifier = Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = label },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmotionSection(e: Emotion, draft: EmotionDraft, suggestions: List<String>, busy: Boolean, cb: CharacterEditorCallbacks) {
    var expanded by rememberSaveable(e.name) { mutableStateOf(false) }
    val label = emotionLabel(e)
    val actionText = stringResource(if (draft.actionVmd != null) R.string.editor_emotion_action_set else R.string.editor_emotion_action_none)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp).testTag(EditorTags.emotionHeader(e)),
        ) {
            Text(
                label + "  " + stringResource(R.string.editor_emotion_summary, draft.morphs.size, actionText),
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        if (expanded) {
            draft.morphs.forEach { row -> MorphRowView(e, row, suggestions, cb) }
            if (draft.morphs.size >= CharacterInput.MAX_MORPH_ROWS) {
                Text(stringResource(R.string.editor_morph_limit), style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(
                onClick = { cb.onAddMorph(e) },
                enabled = draft.morphs.size < CharacterInput.MAX_MORPH_ROWS,
                modifier = Modifier.sizeIn(minHeight = 48.dp),
            ) { Text(stringResource(R.string.editor_morph_add)) }
            draft.actionVmd?.let { Text(stringResource(R.string.editor_action_current, displayName(it)), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = { cb.onPickAction(e) }, enabled = !busy, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.editor_action_pick))
                }
                if (draft.actionVmd != null) {
                    TextButton(onClick = { cb.onClearAction(e) }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                        Text(stringResource(R.string.editor_action_clear))
                    }
                }
            }
        }
    }
}

@Composable
private fun MorphRowView(e: Emotion, row: MorphRow, suggestions: List<String>, cb: CharacterEditorCallbacks) {
    var menu by remember { mutableStateOf(false) }
    val removeDesc = stringResource(R.string.editor_morph_remove_desc)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedTextField(
                value = row.name,
                onValueChange = { cb.onMorphName(e, row.key, it) },
                label = { Text(stringResource(R.string.editor_morph_name)) },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag(EditorTags.morphName(e, row.key)),
            )
            if (suggestions.isNotEmpty()) {
                val suggestDesc = stringResource(R.string.editor_morph_suggest_desc)
                Column {
                    TextButton(onClick = { menu = true }, modifier = Modifier.sizeIn(minHeight = 48.dp).semantics { contentDescription = suggestDesc }) {
                        Text(stringResource(R.string.editor_morph_suggest))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        val q = row.name.trim()
                        val shown = suggestions.filter { q.isEmpty() || it.contains(q, ignoreCase = true) }.take(MAX_SUGGESTIONS)
                        shown.forEach { n ->
                            DropdownMenuItem(text = { Text(n) }, onClick = { cb.onMorphName(e, row.key, n); menu = false })
                        }
                    }
                }
            }
            IconButton(onClick = { cb.onRemoveMorph(e, row.key) }, modifier = Modifier.semantics { contentDescription = removeDesc }) { Text("×") }
        }
        val weightLabel = stringResource(R.string.editor_morph_weight, fmt(row.weight))
        Text(weightLabel, style = MaterialTheme.typography.bodySmall)
        Slider(
            value = row.weight,
            onValueChange = { cb.onMorphWeight(e, row.key, it) },
            valueRange = 0f..1f,
            modifier = Modifier.fillMaxWidth().testTag(EditorTags.morphWeight(e, row.key)).semantics { contentDescription = weightLabel },
        )
    }
}

private const val MAX_SUGGESTIONS = 40
