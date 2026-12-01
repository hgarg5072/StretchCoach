package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.OfflineBolt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ai.AiEnginePreference
import com.example.ai.GeneratedRoutinePlan
import com.example.ai.InferenceTier
import com.example.ai.LocalQwenState
import com.example.ai.OnDeviceCapability
import com.example.ai.PosturePreference
import com.example.ui.AiRoutineBuilderState

@Composable
fun AiRoutineBuilderDialog(
    state: AiRoutineBuilderState,
    capability: OnDeviceCapability,
    qwenState: LocalQwenState = LocalQwenState.NotDownloaded,
    onDownloadQwen: () -> Unit = {},
    onCancelQwenDownload: () -> Unit = {},
    onDeleteQwen: () -> Unit = {},
    onGenerate: (prompt: String, targetMinutes: Int, posture: PosturePreference, engine: AiEnginePreference) -> Unit,
    onRefine: (editInstruction: String, posture: PosturePreference, engine: AiEnginePreference) -> Unit = { _, _, _ -> },
    onSavePlan: (GeneratedRoutinePlan) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    var prompt by remember { mutableStateOf("") }
    var targetMinutes by remember { mutableIntStateOf(10) }
    var posturePreference by remember { mutableStateOf(PosturePreference.ANY) }
    var enginePreference by remember { mutableStateOf(AiEnginePreference.AUTO) }

    val quickPresets = listOf(
        "Desk neck & shoulders relief" to 8,
        "Tight hips & lower back" to 12,
        "Bedtime floor unwind" to 10,
        "Post-run hamstrings & calves" to 10
    )
    val durationOptions = listOf(5, 10, 15, 20)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        text = "AI Routine Coach",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                // Hardware / Engine status pill
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (capability.isAvailable) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f)
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = if (capability.isAvailable) Icons.Default.Memory else Icons.Default.OfflineBolt,
                            contentDescription = null,
                            tint = if (capability.isAvailable) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = capability.statusLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = if (capability.isAvailable) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        },
        text = {
            when (state) {
                is AiRoutineBuilderState.Generating -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.5.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = when {
                                    state.isRefining && enginePreference == AiEnginePreference.QWEN_1_5B ->
                                        "Refining routine with Qwen 2.5 1.5B (Offline)..."
                                    state.isRefining && capability.isAvailable && enginePreference != AiEnginePreference.CLOUD ->
                                        "Refining routine on ${capability.hardwareAccelerator}..."
                                    state.isRefining ->
                                        "Refining routine with Cloud Gemini..."
                                    enginePreference == AiEnginePreference.QWEN_1_5B ->
                                        "Thinking with Qwen 2.5 1.5B (Offline LiteRT-LM)..."
                                    enginePreference == AiEnginePreference.CLOUD ->
                                        "Thinking with Cloud Gemini 3.5 Flash-Lite..."
                                    capability.isAvailable && enginePreference != AiEnginePreference.CLOUD ->
                                        "Thinking with Gemini Nano on ${capability.hardwareAccelerator}..."
                                    else ->
                                        "Thinking with Cloud Gemini 3.5 Flash-Lite..."
                                },
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        if (state.streamingThinking.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("ai_live_streaming_thinking")
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "Coach Thinking (live)",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = state.streamingThinking,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }

                is AiRoutineBuilderState.Preview -> {
                    val plan = state.plan
                    val totalMin = (plan.totalDurationSeconds / 60).coerceAtLeast(1)
                    var showThinking by remember(plan) { mutableStateOf(true) }
                    var followUpPrompt by remember(plan) { mutableStateOf("") }
                    val quickEdits = listOf("Gentler on knees", "+5 mins", "-5 mins", "More neck & shoulders")
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Engine badge + title card
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = plan.name,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    InferenceTierBadge(
                                        tier = plan.inferenceTier,
                                        hardwareName = plan.hardwareAccelerator
                                    )
                                }

                                Text(
                                    text = "${plan.stretches.size} stretches • ~$totalMin min • Smart Flow ordered",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary
                                )

                                if (plan.thinkingSteps.isNotEmpty()) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { showThinking = !showThinking }
                                            .testTag("ai_thinking_toggle")
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                            verticalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = if (showThinking) "Thinking ▾" else "Thinking ▸",
                                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                                if (plan.latencyMs > 0L) {
                                                    val secLabel = if (plan.latencyMs >= 1000L) {
                                                        String.format("%.1fs", plan.latencyMs / 1000.0)
                                                    } else "${plan.latencyMs}ms"
                                                    Text(
                                                        text = "${plan.modelName} • $secLabel",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                            AnimatedVisibility(visible = showThinking) {
                                                Column(
                                                    modifier = Modifier.padding(top = 4.dp),
                                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                                ) {
                                                    plan.thinkingSteps.forEachIndexed { idx, step ->
                                                        Text(
                                                            text = "${idx + 1}. $step",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Stretch sequence preview
                        plan.stretches.forEachIndexed { index, stretch ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${index + 1}. ${stretch.name}",
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = stretch.category,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = "${stretch.holdSeconds}s",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }

                        // Continuous Multi-Turn Cloud AI Refinement Chat
                        Spacer(modifier = Modifier.height(4.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val refineEngineLabel = when {
                                        enginePreference == AiEnginePreference.QWEN_1_5B && qwenState is LocalQwenState.Ready ->
                                            "Refine with Qwen 1.5B (Offline)"
                                        capability.isAvailable && enginePreference != AiEnginePreference.CLOUD ->
                                            "Refine with On-Device TPU"
                                        else ->
                                            "Refine with Cloud AI"
                                    }
                                    Text(
                                        text = refineEngineLabel,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    val refineCount = (state.chatHistory.size - 1).coerceAtLeast(0)
                                    if (refineCount > 0) {
                                        Text(
                                            text = "Edited ${refineCount}x",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                if (!state.refineError.isNullOrBlank()) {
                                    Text(
                                        text = state.refineError,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    quickEdits.forEach { chip ->
                                        Surface(
                                            onClick = { onRefine(chip, posturePreference, enginePreference) },
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surface
                                        ) {
                                            Text(
                                                text = chip,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                            )
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    OutlinedTextField(
                                        value = followUpPrompt,
                                        onValueChange = { followUpPrompt = it },
                                        placeholder = {
                                            Text(
                                                "e.g. swap Pigeon, add wrists, make 15m",
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        },
                                        singleLine = true,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("ai_refine_chat_input")
                                    )
                                    IconButton(
                                        onClick = {
                                            if (followUpPrompt.isNotBlank()) {
                                                val msg = followUpPrompt.trim()
                                                followUpPrompt = ""
                                                onRefine(msg, posturePreference, enginePreference)
                                            }
                                        },
                                        enabled = followUpPrompt.isNotBlank(),
                                        modifier = Modifier.testTag("ai_refine_send_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.Send,
                                            contentDescription = "Send refinement",
                                            tint = if (followUpPrompt.isNotBlank()) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                is AiRoutineBuilderState.Idle, is AiRoutineBuilderState.Error -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Describe how your body feels or your goal. Switch between On-Device TPU (Gemini Nano) and Cloud Gemini below to compare.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (state is AiRoutineBuilderState.Error) {
                            Text(
                                text = state.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        OutlinedTextField(
                            value = prompt,
                            onValueChange = { prompt = it },
                            label = { Text("What do you need today?") },
                            placeholder = { Text("e.g. 12 min, tight hamstrings & stiff neck, floor only") },
                            minLines = 2,
                            maxLines = 3,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("ai_routine_prompt_input")
                        )

                        Text(
                            text = "Quick ideas:",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            quickPresets.forEach { (presetText, mins) ->
                                Surface(
                                    onClick = {
                                        prompt = presetText
                                        targetMinutes = mins
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                                ) {
                                    Text(
                                        text = presetText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }

                        Text(
                            text = "Target duration:",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            durationOptions.forEach { mins ->
                                FilterChip(
                                    selected = targetMinutes == mins,
                                    onClick = { targetMinutes = mins },
                                    label = { Text("${mins}m", style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }

                        Text(
                            text = "Posture filter:",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            PosturePreference.entries.forEach { pref ->
                                FilterChip(
                                    selected = posturePreference == pref,
                                    onClick = { posturePreference = pref },
                                    label = { Text(pref.label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }

                        Text(
                            text = "AI Engine:",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            AiEnginePreference.entries.forEach { eng ->
                                val enabled = eng != AiEnginePreference.ON_DEVICE || capability.isAvailable
                                FilterChip(
                                    selected = enginePreference == eng,
                                    enabled = enabled,
                                    onClick = { enginePreference = eng },
                                    label = { Text(eng.label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }

                        // On-demand Qwen 2.5 1.5B background downloader card (shown when Qwen selected or actively downloading/ready)
                        if (enginePreference == AiEnginePreference.QWEN_1_5B || qwenState is LocalQwenState.Downloading) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    when (qwenState) {
                                        is LocalQwenState.NotDownloaded -> {
                                            Text(
                                                text = "Qwen 2.5 1.5B (Offline LiteRT-LM • 1.5 GB)",
                                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                text = "Downloads in the background (no login). Runs 100% offline with no 256-token output cap.",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Button(
                                                onClick = onDownloadQwen,
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Text("Download Qwen 1.5B (1.5 GB)", fontWeight = FontWeight.Bold)
                                            }
                                        }
                                        is LocalQwenState.Downloading -> {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = "Downloading Qwen 1.5B… ${qwenState.progressPct}% (${qwenState.downloadedMb}/${qwenState.totalMb} MB)",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                                TextButton(onClick = onCancelQwenDownload) {
                                                    Text("Cancel", style = MaterialTheme.typography.labelSmall)
                                                }
                                            }
                                            LinearProgressIndicator(
                                                progress = { (qwenState.progressPct / 100f).coerceIn(0f, 1f) },
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                        is LocalQwenState.Ready -> {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = "Qwen 2.5 1.5B Ready (${qwenState.sizeMb} MB)",
                                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                                        color = MaterialTheme.colorScheme.primary
                                                    )
                                                    Text(
                                                        text = "100% offline • ${qwenState.activeBackend}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                IconButton(onClick = onDeleteQwen) {
                                                    Icon(
                                                        imageVector = Icons.Default.Delete,
                                                        contentDescription = "Delete Qwen 1.5B",
                                                        tint = MaterialTheme.colorScheme.error,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                        is LocalQwenState.Error -> {
                                            Text(
                                                text = qwenState.message,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.error
                                            )
                                            OutlinedButton(
                                                onClick = onDownloadQwen,
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Text("Resume Download")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when (state) {
                is AiRoutineBuilderState.Preview -> {
                    Button(
                        onClick = { onSavePlan(state.plan) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("ai_routine_save_button")
                    ) {
                        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save Routine", fontWeight = FontWeight.Bold)
                    }
                }
                is AiRoutineBuilderState.Generating -> {
                    Button(
                        onClick = {},
                        enabled = false,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Building...")
                    }
                }
                else -> {
                    Button(
                        onClick = {
                            onGenerate(
                                prompt.ifBlank { "Balanced full-body mobility" },
                                targetMinutes,
                                posturePreference,
                                enginePreference
                            )
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier.testTag("ai_routine_generate_button")
                    ) {
                        Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Build Routine", fontWeight = FontWeight.Bold)
                    }
                }
            }
        },
        dismissButton = {
            when (state) {
                is AiRoutineBuilderState.Preview -> {
                    OutlinedButton(
                        onClick = onReset,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Edit Prompt")
                    }
                }
                else -> {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                }
            }
        },
        shape = RoundedCornerShape(22.dp),
        containerColor = MaterialTheme.colorScheme.surface
    )
}

@Composable
private fun InferenceTierBadge(tier: InferenceTier, hardwareName: String = "") {
    val icon = when (tier) {
        InferenceTier.ON_DEVICE_NPU -> Icons.Default.Memory
        InferenceTier.LOCAL_QWEN -> Icons.Default.Memory
        InferenceTier.CLOUD_GEMINI -> Icons.Default.Cloud
        InferenceTier.LOCAL_SMART_FLOW -> Icons.Default.OfflineBolt
    }
    val label = when (tier) {
        InferenceTier.ON_DEVICE_NPU -> if (hardwareName.isNotBlank()) "Using $hardwareName" else tier.badgeLabel
        InferenceTier.LOCAL_QWEN -> if (hardwareName.isNotBlank()) "Qwen 1.5B • $hardwareName" else tier.badgeLabel
        InferenceTier.CLOUD_GEMINI -> tier.badgeLabel
        InferenceTier.LOCAL_SMART_FLOW -> tier.badgeLabel
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.secondaryContainer
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(12.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
