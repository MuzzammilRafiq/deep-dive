package com.deep.dive.ui.settings

import com.deep.dive.log.logTaps
import com.deep.dive.i18n.tr
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.deep.dive.app.AppGraph
import com.deep.dive.app.AuthMode
import com.deep.dive.app.ModelProviders
import com.deep.dive.app.MODEL_PRESETS
import com.deep.dive.app.ReasoningEffort
import com.deep.dive.app.SettingsStore
import com.deep.dive.auth.PlanConfig
import com.deep.dive.ui.theme.ButtonKind
import com.deep.dive.ui.theme.PlexMono
import com.deep.dive.ui.theme.PuButton
import com.deep.dive.ui.theme.PuIcons
import com.deep.dive.ui.theme.PuSwitch
import com.deep.dive.ui.theme.Segmented
import com.deep.dive.ui.theme.pu

/** "gpt-6.1-terra" → "GPT-6.1 Terra"; ids that are not `gpt-<version>-…` are shown as they are. */
fun modelDisplayName(id: String): String {
    val parts = id.trim().split('-').filter { it.isNotEmpty() }
    if (parts.size < 2 || !parts[0].equals("gpt", ignoreCase = true)) return id.trim()
    val words = parts.drop(2).joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
    return "GPT-${parts[1]}" + if (words.isEmpty()) "" else " $words"
}

val EFFORT_OPTIONS get() = listOf(ReasoningEffort.LOW to tr("Low", "낮음"), ReasoningEffort.MEDIUM to tr("Medium", "보통"), ReasoningEffort.HIGH to tr("High", "높음"))

/** The names of these two settings, shared by this sheet and Settings so the two screens cannot drift apart. */
val FAST_MODE_LABEL get() = tr("Fast mode", "빠른 모드")
val REASONING_EFFORT_LABEL get() = tr("Reasoning effort", "추론 강도")

/**
 * What the model list offers for the chosen provider: [presets] first, then the ids its own models endpoint
 * [listed] for the user's key ([listError] when that failed), whether fast mode applies, and whether requests use
 * the signed-in ChatGPT plan ([planUsage]).
 */
data class ModelChoices(
    val presets: List<String> = MODEL_PRESETS,
    val listed: List<String> = emptyList(),
    val defaultModel: String = SettingsStore.DEFAULT_MODEL,
    val fastSupported: Boolean = true,
    val listError: String? = null,
    val planUsage: Boolean = false,
)

/** The ModelSheet board: model presets + custom id, fast mode, reasoning effort. Changes apply at once. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSheet(
    model: String,
    fast: Boolean,
    effort: ReasoningEffort,
    onModel: (String) -> Unit,
    onFast: (Boolean) -> Unit,
    onEffort: (ReasoningEffort) -> Unit,
    onDismiss: () -> Unit,
    choices: ModelChoices = ModelChoices(),
    auto: Boolean = false,
    onAuto: (() -> Unit)? = null,
) {
    ModalBottomSheet(
        modifier = Modifier.logTaps("sheet"),
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = pu.surface,
        scrimColor = pu.scrim,
        dragHandle = {
            Box(Modifier.padding(top = 10.dp, bottom = 10.dp).size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(pu.inputBorder))
        },
    ) {
        val scope = rememberCoroutineScope()
        val settings = AppGraph.settings
        val provider by settings.authMode.collectAsState(null)
        provider?.let { current ->
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                SheetLabel(tr("Task backend", "작업 제공자"))
                Segmented(AuthMode.entries.map { it to ModelProviders.label(it) }, current, { mode ->
                    scope.launch { settings.setAuthMode(mode) }
                })
            }
        }
        // A manual model ID and the list scroll position belong to one provider only.
        key(provider) {
            ModelSettingsContent(
                model, fast, effort, onModel, onFast, onEffort,
                Modifier.padding(horizontal = 20.dp), choices, auto, onAuto,
            )
        }
    }
}

@Composable
private fun SheetLabel(label: String) {
    Text(
        label.uppercase(), Modifier.padding(start = 4.dp, bottom = 8.dp),
        fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.8.sp, color = pu.textSub,
    )
}

@Composable
private fun ModelCheck(selected: Boolean) {
    if (selected) {
        Icon(PuIcons.Check, null, tint = pu.accentText, modifier = Modifier.padding(start = 8.dp).size(20.dp))
    }
}

@Composable
fun ModelSettingsContent(
    model: String,
    fast: Boolean,
    effort: ReasoningEffort,
    onModel: (String) -> Unit,
    onFast: (Boolean) -> Unit,
    onEffort: (ReasoningEffort) -> Unit,
    modifier: Modifier = Modifier,
    choices: ModelChoices = ModelChoices(),
    auto: Boolean = false,
    onAuto: (() -> Unit)? = null,
) {
    val c = pu
    val context = LocalContext.current
    val known = (choices.presets + choices.listed).distinct()
    var custom by remember { mutableStateOf(false) }
    var customText by remember { mutableStateOf(if (model in known) "" else model) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SheetLabel(tr("Model", "모델"))
        // "자동": follows the newest of the default's family; any row below pins that model, today's newest too.
        if (onAuto != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (auto) c.accentSoft else Color.Transparent)
                    .selectable(selected = auto, role = Role.RadioButton) { onAuto(); custom = false }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        tr("Auto · always the newest", "자동 · 항상 최신 모델"),
                        fontSize = 15.sp,
                        fontWeight = if (auto) FontWeight.Medium else FontWeight.Normal,
                        color = c.text,
                    )
                    Text(
                        modelDisplayName(choices.defaultModel), fontSize = 13.sp, lineHeight = 19.sp,
                        color = c.textSub, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
                ModelCheck(auto)
            }
        }
        val options = if (model in known) known else known + model
        // Leave room for reasoning and speed even with a large provider catalog.
        val preview = (options.take(3) + model).distinct()
        for (id in if (showAll) options else preview) {
            val on = id == model && !(onAuto != null && auto)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (on) c.accentSoft else Color.Transparent)
                    .selectable(selected = on, role = Role.RadioButton) { onModel(id); custom = false }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    modelDisplayName(id),
                    Modifier.weight(1f),
                    fontSize = 15.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) c.accentText else c.text,
                    lineHeight = 21.sp,
                )
                if (onAuto == null && id == choices.defaultModel) {
                    Text(
                        tr("Default", "기본"),
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(c.surface)
                            .border(1.dp, c.accentBorder, RoundedCornerShape(6.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.accentText,
                    )
                }
                ModelCheck(on)
            }
        }
        if (options.size > preview.size) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .clickable(role = Role.Button) { showAll = !showAll }
                    .heightIn(min = 48.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(if (showAll) PuIcons.ChevronUp else PuIcons.ChevronDown, null, tint = c.text2, modifier = Modifier.size(20.dp))
                Text(
                    if (showAll) tr("Show fewer models", "모델 접기") else tr("All models (${options.size})", "모든 모델 (${options.size})"),
                    fontSize = 15.sp, color = c.text2,
                )
            }
        }
        if (!custom) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(role = Role.Button) { custom = true }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(PuIcons.Plus, null, tint = c.text2, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text(tr("Enter manually", "직접 입력"), fontSize = 15.sp, color = c.text2)
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val save = {
                    if (customText.isNotBlank()) {
                        onModel(customText.trim())
                        custom = false
                    }
                }
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .border(1.dp, c.inputBorder, RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (customText.isEmpty()) {
                        val example = choices.defaultModel.ifBlank { null }
                        Text(if (example != null) tr("Model ID (e.g. $example)", "모델 ID (예: $example)") else tr("Model ID", "모델 ID"), fontSize = 14.sp, color = c.textSub)
                    }
                    BasicTextField(
                        customText,
                        { customText = it },
                        singleLine = true,
                        textStyle = TextStyle(fontFamily = PlexMono, fontSize = 14.sp, color = c.text),
                        cursorBrush = SolidColor(c.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { save() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                PuButton(tr("Save", "저장"), save, height = 48.dp, enabled = customText.isNotBlank(), kind = ButtonKind.PRIMARY, fontSize = 14)
            }
        }

        choices.listError?.let { Text(it, Modifier.padding(horizontal = 14.dp), fontSize = 12.5.sp, color = c.textSub) }

        Box(Modifier.padding(horizontal = 4.dp, vertical = 10.dp).fillMaxWidth().height(1.dp).background(c.lineSoft))

        SheetLabel(REASONING_EFFORT_LABEL)
        Segmented(EFFORT_OPTIONS, effort, onEffort)
        Text(
            tr("Choose High for complex tasks or Low for faster replies.", "복잡한 작업은 높음, 빠른 답변은 낮음을 선택하세요."),
            Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
            fontSize = 13.sp, lineHeight = 19.sp, color = c.textSub,
        )

        if (choices.fastSupported) {
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp)
                    .background(c.sunken, RoundedCornerShape(18.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(PuIcons.Bolt, null, tint = c.accentText, modifier = Modifier.size(20.dp))
                Column(Modifier.weight(1f)) {
                    Text(FAST_MODE_LABEL, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.text)
                    Text(
                        tr("Faster replies use more of your plan or credits.", "응답이 빨라지고 요금제나 크레딧을 더 많이 써요."),
                        fontSize = 13.sp, lineHeight = 19.sp, color = c.textSub,
                    )
                }
                PuSwitch(fast, onFast, FAST_MODE_LABEL, width = 48.dp, height = 28.dp)
            }
        }
        if (choices.planUsage) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .clickable(role = Role.Button) {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PlanConfig.MANAGE_USAGE_URL))) }
                    }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    tr("Using ChatGPT plan · Manage usage", "ChatGPT 요금제 사용 중 · 사용량 관리"),
                    Modifier.weight(1f), fontSize = 13.sp, color = c.text2,
                )
                Icon(PuIcons.ChevronRight, null, tint = c.textSub, modifier = Modifier.size(16.dp))
            }
        }
    }
}
