package com.example.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.example.data.LibraryStretch
import com.example.data.PoseManifestRepository
import com.example.data.PostureHub
import com.example.data.StretchCategory
import com.example.data.StretchEntity
import com.example.data.StretchLibrary
import com.google.firebase.Firebase
import com.google.firebase.ai.DownloadStatus
import com.google.firebase.ai.InferenceMode
import com.google.firebase.ai.OnDeviceConfig
import com.google.firebase.ai.OnDeviceModelStatus
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

enum class PosturePreference(val label: String) {
    ANY("Any Posture"),
    FLOOR_ONLY("Floor Only"),
    SEATED("Seated Only"),
    STANDING("Standing Only")
}

enum class AiEnginePreference(val label: String) {
    AUTO("Auto"),
    ON_DEVICE("On-Device TPU"),
    QWEN_1_5B("Qwen 1.5B"),
    CLOUD("Cloud Gemini")
}

enum class InferenceTier(val badgeLabel: String, val detailLabel: String) {
    ON_DEVICE_NPU(
        badgeLabel = "On-Device NPU",
        detailLabel = "Generated privately on your device NPU/TPU (Gemini Nano)"
    ),
    LOCAL_QWEN(
        badgeLabel = "Qwen 1.5B (Offline)",
        detailLabel = "Generated privately offline via LiteRT-LM (Qwen 2.5 1.5B)"
    ),
    CLOUD_GEMINI(
        badgeLabel = "Cloud Gemini",
        detailLabel = "Generated via Firebase AI Logic (Gemini 3.8 Flash)"
    ),
    LOCAL_SMART_FLOW(
        badgeLabel = "Instant Smart Flow",
        detailLabel = "Built instantly offline with Smart Flow posture matching"
    )
}

data class OnDeviceCapability(
    val isAvailable: Boolean = false,
    val isDownloadable: Boolean = false,
    val modelName: String? = null,
    val hardwareAccelerator: String = HybridRoutineGenerator.detectDeviceAcceleratorName(),
    val statusLabel: String = "Cloud Gemini 3.5 Flash-Lite • ${HybridRoutineGenerator.detectDeviceAcceleratorName()}"
)

data class AiChatTurn(
    val userMessage: String,
    val coachSummary: String
)

data class GeneratedRoutinePlan(
    val name: String,
    val description: String,
    val stretches: List<StretchEntity>,
    val inferenceTier: InferenceTier,
    val rationale: String = "",
    val hardwareAccelerator: String = HybridRoutineGenerator.detectDeviceAcceleratorName(),
    val modelName: String = "Gemini 3.5 Flash-Lite",
    val latencyMs: Long = 0L,
    val thinkingSteps: List<String> = emptyList()
) {
    val totalDurationSeconds: Int
        get() = stretches.sumOf { it.preparationSeconds + it.holdSeconds }
}

/**
 * 3-Tier Hybrid AI Routine Builder:
 * - Tier 1: On-Device NPU/TPU (Pixel Tensor TPU, Snapdragon Hexagon NPU, MediaTek Dimensity APU)
 *           via Firebase AI Logic + AICore Gemini Nano (~0 MB APK impact, 100% offline).
 * - Tier 2: Cloud Gemini Flash fallback via Firebase AI Logic when AICore is unavailable & online.
 * - Tier 3: Deterministic Offline Smart-Flow Matcher so 100% of Android devices work offline.
 */
object HybridRoutineGenerator {

    private const val TAG = "HybridRoutineGenerator"
    private const val PRIMARY_CLOUD_MODEL = "gemini-3.5-flash-lite"
    private const val SECONDARY_CLOUD_MODEL = "gemini-3.8-flash"
    private const val TERTIARY_CLOUD_MODEL = "gemini-flash-latest"
    private const val CLOUD_AI_DEADLINE_MS = 18_000L
    private const val ON_DEVICE_AI_DEADLINE_MS = 28_000L
    private const val LOCAL_QWEN_DEADLINE_MS = 60_000L
    private const val JSON_DELIMITER = "---JSON---"

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isDownloadingOnDevice = AtomicBoolean(false)

    private val _capabilityFlow = MutableStateFlow(OnDeviceCapability())
    val capabilityFlow: StateFlow<OnDeviceCapability> = _capabilityFlow.asStateFlow()

    @Volatile
    private var cachedOnDeviceAvailable: Boolean? = null

    private data class CloudModelCandidate(
        val modelId: String,
        val displayName: String,
        val thinkingLevel: ThinkingLevel,
        val maxOutputTokens: Int
    )

    private val CLOUD_MODEL_CHAIN = listOf(
        CloudModelCandidate(
            modelId = PRIMARY_CLOUD_MODEL,
            displayName = "Gemini 3.5 Flash-Lite",
            thinkingLevel = ThinkingLevel.MINIMAL,
            maxOutputTokens = 1536
        ),
        CloudModelCandidate(
            modelId = SECONDARY_CLOUD_MODEL,
            displayName = "Gemini 3.8 Flash",
            thinkingLevel = ThinkingLevel.LOW,
            maxOutputTokens = 1536
        ),
        CloudModelCandidate(
            modelId = TERTIARY_CLOUD_MODEL,
            displayName = "Gemini Flash Latest",
            thinkingLevel = ThinkingLevel.LOW,
            maxOutputTokens = 1536
        )
    )

    @OptIn(PublicPreviewAPI::class)
    private fun createOnDeviceModel() = Firebase.ai(
        backend = GenerativeBackend.googleAI()
    ).generativeModel(
        modelName = PRIMARY_CLOUD_MODEL,
        onDeviceConfig = OnDeviceConfig(
            mode = InferenceMode.ONLY_ON_DEVICE,
            maxOutputTokens = 256,
            temperature = 0.25f
        )
    )

    @OptIn(PublicPreviewAPI::class)
    private fun createCloudModel(candidate: CloudModelCandidate) = Firebase.ai(
        backend = GenerativeBackend.googleAI()
    ).generativeModel(
        modelName = candidate.modelId,
        generationConfig = generationConfig {
            temperature = 0.35f
            maxOutputTokens = candidate.maxOutputTokens
            thinkingConfig = thinkingConfig {
                thinkingLevel = candidate.thinkingLevel
            }
        },
        onDeviceConfig = OnDeviceConfig(
            mode = InferenceMode.ONLY_IN_CLOUD
        )
    )

    private fun hasValidatedInternet(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(true)
    }

    /**
     * Detects the actual Android device NPU / TPU / SoC hardware name (e.g. "Google Tensor G4 TPU",
     * "Snapdragon 8 Gen 3 Hexagon NPU", "Samsung Exynos 9810 NPU", "Dimensity 9300 APU").
     */
    fun detectDeviceAcceleratorName(): String {
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { Build.SOC_MODEL }.getOrNull().orEmpty().trim()
        } else ""
        val socMfg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { Build.SOC_MANUFACTURER }.getOrNull().orEmpty().trim()
        } else ""
        val hw = runCatching { Build.HARDWARE }.getOrNull().orEmpty().trim()
        val board = runCatching { Build.BOARD }.getOrNull().orEmpty().trim()
        val combined = "$socMfg $socModel $hw $board".lowercase()

        // Google Tensor TPU
        if ("tensor" in combined || "gs101" in combined || "gs201" in combined ||
            "zuma" in combined || "laguna" in combined || "santafe" in combined || "cloudripper" in combined
        ) {
            val gen = when {
                "g6" in combined || "santafe" in combined -> "G6"
                "g5" in combined || "laguna" in combined -> "G5"
                "g4" in combined || "zumapro" in combined -> "G4"
                "g3" in combined || "zuma" in combined -> "G3"
                "g2" in combined || "gs201" in combined || "cloudripper" in combined -> "G2"
                "gs101" in combined -> "G1"
                else -> ""
            }
            return listOf("Google Tensor", gen, "TPU").filter { it.isNotBlank() }.joinToString(" ")
        }

        // Qualcomm Snapdragon Hexagon NPU
        if ("qualcomm" in combined || "qcom" in combined || "snapdragon" in combined ||
            socModel.startsWith("SM", ignoreCase = true) || socModel.startsWith("SDM", ignoreCase = true)
        ) {
            val friendly = when {
                "sm8750" in combined -> "Snapdragon 8 Elite"
                "sm8650" in combined -> "Snapdragon 8 Gen 3"
                "sm8550" in combined -> "Snapdragon 8 Gen 2"
                "sm8475" in combined -> "Snapdragon 8+ Gen 1"
                "sm8450" in combined -> "Snapdragon 8 Gen 1"
                "sm8350" in combined -> "Snapdragon 888"
                "sm8250" in combined -> "Snapdragon 865"
                "sm7675" in combined -> "Snapdragon 7+ Gen 3"
                "sm7550" in combined -> "Snapdragon 7 Gen 3"
                socModel.isNotBlank() -> "Qualcomm $socModel"
                else -> "Snapdragon"
            }
            return "$friendly Hexagon NPU"
        }

        // Samsung Exynos NPU
        if ("exynos" in combined || "s5e" in combined || "universal98" in combined || "samsung" in socMfg.lowercase()) {
            val friendly = when {
                "s5e9955" in combined || "2500" in combined -> "Exynos 2500"
                "s5e9945" in combined || "2400" in combined -> "Exynos 2400"
                "s5e9925" in combined || "2200" in combined -> "Exynos 2200"
                "exynos2100" in combined || "2100" in combined -> "Exynos 2100"
                "9810" in combined -> "Exynos 9810"
                "9820" in combined || "9825" in combined -> "Exynos 9820"
                socModel.isNotBlank() -> socModel
                hw.isNotBlank() -> hw.replaceFirstChar { it.uppercase() }
                else -> "Exynos"
            }
            return "Samsung $friendly NPU"
        }

        // MediaTek Dimensity APU
        if ("mediatek" in combined || "dimensity" in combined || socModel.startsWith("MT", ignoreCase = true)) {
            val friendly = when {
                "mt6991" in combined -> "Dimensity 9400"
                "mt6989" in combined -> "Dimensity 9300"
                "mt6985" in combined -> "Dimensity 9200"
                "mt6983" in combined -> "Dimensity 9000"
                socModel.isNotBlank() -> "MediaTek $socModel"
                else -> "MediaTek Dimensity"
            }
            return "$friendly APU"
        }

        val fallbackChip = socModel.ifBlank { hw.ifBlank { Build.MODEL.orEmpty() } }.ifBlank { "Device" }
        return "$fallbackChip On-Device NPU/CPU"
    }

    /**
     * Checks whether the current device supports AICore / Gemini Nano on its NPU/TPU.
     * When status is DOWNLOADABLE/DOWNLOADING, actually collects `extension.download()` in a
     * background coroutine (required because `download()` returns a cold Flow) and emits live
     * progress updates to [capabilityFlow].
     */
    @OptIn(PublicPreviewAPI::class)
    suspend fun checkOnDeviceCapability(): OnDeviceCapability = withContext(Dispatchers.IO) {
        val hwName = detectDeviceAcceleratorName()
        var shouldTriggerDownload = false
        var downloadExtension: com.google.firebase.ai.OnDeviceExtension? = null
        var downloadModelName: String? = null

        val capability = try {
            val model = createOnDeviceModel()
            val extension = model.onDeviceExtension
            if (extension == null) {
                Log.i(TAG, "onDeviceExtension is null on $hwName")
                cachedOnDeviceAvailable = false
                OnDeviceCapability(
                    isAvailable = false,
                    hardwareAccelerator = hwName,
                    statusLabel = "Cloud Gemini / Smart Flow • $hwName"
                )
            } else {
                val status = extension.checkStatus()
                val modelName = runCatching { extension.getModelName() }.getOrNull()
                Log.i(TAG, "AICore checkStatus=$status modelName=$modelName hw=$hwName")
                when (status) {
                    OnDeviceModelStatus.AVAILABLE -> {
                        cachedOnDeviceAvailable = true
                        backgroundScope.launch {
                            runCatching {
                                extension.warmUp()
                                Log.i(TAG, "AICore Gemini Nano warmed up on $hwName")
                            }
                        }
                        OnDeviceCapability(
                            isAvailable = true,
                            modelName = modelName,
                            hardwareAccelerator = hwName,
                            statusLabel = "Using $hwName (${modelName ?: "Gemini Nano"})"
                        )
                    }
                    OnDeviceModelStatus.DOWNLOADABLE, OnDeviceModelStatus.DOWNLOADING -> {
                        cachedOnDeviceAvailable = false
                        shouldTriggerDownload = true
                        downloadExtension = extension
                        downloadModelName = modelName
                        OnDeviceCapability(
                            isAvailable = false,
                            isDownloadable = true,
                            modelName = modelName,
                            hardwareAccelerator = hwName,
                            statusLabel = "$hwName • Downloading Gemini Nano…"
                        )
                    }
                    else -> {
                        cachedOnDeviceAvailable = false
                        OnDeviceCapability(
                            isAvailable = false,
                            hardwareAccelerator = hwName,
                            statusLabel = "Cloud Gemini / Smart Flow • $hwName"
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            cachedOnDeviceAvailable = false
            Log.w(TAG, "On-device AI check fell back cleanly: ${t.javaClass.simpleName}: ${t.message}")
            OnDeviceCapability(
                isAvailable = false,
                hardwareAccelerator = hwName,
                statusLabel = "Cloud Gemini / Smart Flow • $hwName"
            )
        }
        // Publish initial status BEFORE launching async download so fast DownloadFailed/Completed events are never overwritten
        _capabilityFlow.value = capability
        if (shouldTriggerDownload) {
            downloadExtension?.let { ext ->
                startOnDeviceDownloadIfNeeded(ext, hwName, downloadModelName)
            }
        }
        capability
    }

    @OptIn(PublicPreviewAPI::class)
    private fun startOnDeviceDownloadIfNeeded(
        extension: com.google.firebase.ai.OnDeviceExtension,
        hwName: String,
        initialModelName: String?
    ) {
        if (!isDownloadingOnDevice.compareAndSet(false, true)) return
        backgroundScope.launch {
            var totalBytes = 0L
            var terminalHandled = false
            try {
                Log.i(TAG, "Starting AICore Gemini Nano download on $hwName...")
                extension.download().collect { status ->
                    when (status) {
                        is DownloadStatus.DownloadStarted -> {
                            totalBytes = status.bytesToDownload
                            Log.i(TAG, "AICore DownloadStarted: bytesToDownload=$totalBytes")
                            val totalMb = if (totalBytes > 0) " (${totalBytes / (1024 * 1024)} MB)" else ""
                            _capabilityFlow.value = OnDeviceCapability(
                                isAvailable = false,
                                isDownloadable = true,
                                modelName = initialModelName,
                                hardwareAccelerator = hwName,
                                statusLabel = "$hwName • Downloading Gemini Nano$totalMb…"
                            )
                        }
                        is DownloadStatus.DownloadInProgress -> {
                            val progressText = if (totalBytes > 0) {
                                val pct = ((status.totalBytesDownloaded * 100L) / totalBytes).coerceIn(0, 99)
                                "$pct%"
                            } else {
                                "${status.totalBytesDownloaded / (1024 * 1024)} MB"
                            }
                            Log.d(TAG, "AICore DownloadInProgress: ${status.totalBytesDownloaded}/$totalBytes ($progressText)")
                            _capabilityFlow.value = OnDeviceCapability(
                                isAvailable = false,
                                isDownloadable = true,
                                modelName = initialModelName,
                                hardwareAccelerator = hwName,
                                statusLabel = "$hwName • Downloading Gemini Nano ($progressText)"
                            )
                        }
                        is DownloadStatus.DownloadCompleted -> {
                            terminalHandled = true
                            cachedOnDeviceAvailable = true
                            val resolvedName = runCatching { extension.getModelName() }.getOrNull() ?: initialModelName
                            Log.i(TAG, "AICore DownloadCompleted! modelName=$resolvedName")
                            runCatching { extension.warmUp() }
                            _capabilityFlow.value = OnDeviceCapability(
                                isAvailable = true,
                                isDownloadable = false,
                                modelName = resolvedName,
                                hardwareAccelerator = hwName,
                                statusLabel = "Using $hwName (${resolvedName ?: "Gemini Nano"})"
                            )
                        }
                        is DownloadStatus.DownloadFailed -> {
                            terminalHandled = true
                            cachedOnDeviceAvailable = false
                            val errMsg = status.exception.message.orEmpty()
                            Log.w(TAG, "AICore DownloadFailed (${status.exception.javaClass.simpleName}): $errMsg", status.exception)
                            val reasonHint = when {
                                "battery" in errMsg.lowercase() || "charging" in errMsg.lowercase() -> "Charge >20% to finish Nano download"
                                "network" in errMsg.lowercase() || "wifi" in errMsg.lowercase() -> "Connect to Wi-Fi for Nano download"
                                "storage" in errMsg.lowercase() || "space" in errMsg.lowercase() -> "Free storage for Nano download"
                                else -> "Nano paused • Using Cloud / Smart Flow"
                            }
                            _capabilityFlow.value = OnDeviceCapability(
                                isAvailable = false,
                                isDownloadable = true,
                                modelName = initialModelName,
                                hardwareAccelerator = hwName,
                                statusLabel = "$hwName • $reasonHint"
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                terminalHandled = true
                Log.w(TAG, "Gemini Nano download stream error (${t.javaClass.simpleName}): ${t.message}", t)
                _capabilityFlow.value = OnDeviceCapability(
                    isAvailable = false,
                    isDownloadable = true,
                    modelName = initialModelName,
                    hardwareAccelerator = hwName,
                    statusLabel = "Cloud Gemini / Smart Flow • $hwName"
                )
            } finally {
                isDownloadingOnDevice.set(false)
                if (!terminalHandled) {
                    val recheck = runCatching { extension.checkStatus() }.getOrNull()
                    Log.i(TAG, "AICore download flow ended without terminal event; recheck=$recheck")
                    if (recheck == OnDeviceModelStatus.AVAILABLE) {
                        cachedOnDeviceAvailable = true
                        val resolvedName = runCatching { extension.getModelName() }.getOrNull() ?: initialModelName
                        _capabilityFlow.value = OnDeviceCapability(
                            isAvailable = true,
                            isDownloadable = false,
                            modelName = resolvedName,
                            hardwareAccelerator = hwName,
                            statusLabel = "Using $hwName (${resolvedName ?: "Gemini Nano"})"
                        )
                    } else if (recheck != OnDeviceModelStatus.DOWNLOADING) {
                        _capabilityFlow.value = OnDeviceCapability(
                            isAvailable = false,
                            isDownloadable = recheck == OnDeviceModelStatus.DOWNLOADABLE,
                            modelName = initialModelName,
                            hardwareAccelerator = hwName,
                            statusLabel = "Cloud Gemini / Smart Flow • $hwName"
                        )
                    }
                }
            }
        }
    }

    /**
     * Extracts human-readable coach reasoning from a live streaming buffer, hiding raw JSON once
     * the delimiter or opening brace appears.
     */
    internal fun extractLiveStreamedThoughts(rawSoFar: String): String {
        if (rawSoFar.isBlank()) return ""
        val delimIdx = rawSoFar.indexOf(JSON_DELIMITER, ignoreCase = true)
        val braceIdx = rawSoFar.indexOf('{')
        val cutIdx = listOf(delimIdx, braceIdx).filter { it >= 0 }.minOrNull()
        val thoughtPart = if (cutIdx != null) rawSoFar.substring(0, cutIdx) else rawSoFar
        val cleaned = thoughtPart
            .replace(Regex("(?i)^\\s*thoughts\\s*:?\\s*"), "")
            .replace("```json", "")
            .replace("```", "")
            .trim()
        return if (cutIdx != null && cleaned.isNotBlank()) {
            "$cleaned\n\nBuilding pose sequence…"
        } else {
            cleaned
        }
    }

    internal fun extractThoughtBullets(rawText: String): List<String> {
        val delimIdx = rawText.indexOf(JSON_DELIMITER, ignoreCase = true)
        val braceIdx = rawText.indexOf('{')
        val cutIdx = listOf(delimIdx, braceIdx).filter { it >= 0 }.minOrNull() ?: return emptyList()
        val header = rawText.substring(0, cutIdx)
            .replace(Regex("(?i)^\\s*thoughts\\s*:?\\s*"), "")
            .replace("```json", "")
            .replace("```", "")
            .trim()
        if (header.isBlank()) return emptyList()
        return header.lines()
            .map { it.trim().removePrefix("-").removePrefix("•").removePrefix("*").trim() }
            .filter { it.length >= 8 }
            .take(6)
    }

    /**
     * Generates a personalized routine using a 3-Tier Hybrid pipeline with live streaming Thinking
     * on both On-Device TPU (Gemini Nano) and Cloud Gemini.
     */
    @OptIn(PublicPreviewAPI::class)
    suspend fun generateRoutine(
        context: Context,
        userPrompt: String,
        targetMinutes: Int = 10,
        posturePreference: PosturePreference = PosturePreference.ANY,
        enginePreference: AiEnginePreference = AiEnginePreference.AUTO,
        onStreamingThought: (String) -> Unit = {}
    ): GeneratedRoutinePlan = withContext(Dispatchers.IO) {
        val cleanPrompt = userPrompt.trim().ifBlank { "Balanced full-body mobility and relaxation" }
        val resolvedMinutes = extractTargetMinutes(cleanPrompt, targetMinutes)
        val resolvedPosture = extractPosturePreference(cleanPrompt, posturePreference)
        val hwName = detectDeviceAcceleratorName()

        val allLibrary = StretchLibrary.ALL_100_STRETCHES
        val hubById = buildHubMap(context, allLibrary)

        val fullCatalogForAi = buildFullDeduplicatedCatalog(allLibrary, hubById, resolvedPosture)
        val fullRankedPool = selectCandidatePool(
            prompt = cleanPrompt,
            posturePreference = resolvedPosture,
            allLibrary = allLibrary,
            hubById = hubById,
            maxCandidates = 65
        )

        val llmPrompt = buildCompactPrompt(
            userGoal = cleanPrompt,
            defaultChipMinutes = targetMinutes,
            posturePreference = resolvedPosture,
            fullCatalog = fullCatalogForAi,
            hubById = hubById
        )

        val onDeviceReady = cachedOnDeviceAvailable ?: false
        val qwenReady = LocalQwenModelManager.isModelReady(context)
        val isOnline = hasValidatedInternet(context)

        var fallbackReason = "AI did not respond in time — switched to Instant Smart Flow"
        val totalStartMs = System.currentTimeMillis()

        // Tier 1b: Downloaded Offline Qwen 2.5 1.5B via LiteRT-LM (when explicitly selected, or in AUTO if Nano unavailable)
        val tryQwen = qwenReady && (enginePreference == AiEnginePreference.QWEN_1_5B || (enginePreference == AiEnginePreference.AUTO && !onDeviceReady && !isOnline))
        if (tryQwen) {
            val startedMs = System.currentTimeMillis()
            val qwenPrompt = buildCompactPrompt(
                userGoal = cleanPrompt,
                defaultChipMinutes = targetMinutes,
                posturePreference = resolvedPosture,
                fullCatalog = fullCatalogForAi,
                hubById = hubById
            )
            val deferred = backgroundScope.async {
                runCatching {
                    val (rawText, backendLabel) = LocalQwenModelManager.generateStream(
                        context = context,
                        prompt = qwenPrompt,
                        onTextChunk = { fullSoFar ->
                            val live = extractLiveStreamedThoughts(fullSoFar)
                            if (live.isNotBlank()) onStreamingThought(live)
                        }
                    )
                    val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                    Log.i(TAG, "Offline Qwen 1.5B ($backendLabel) streamed in ${elapsedMs}ms (${rawText.length} chars)")
                    parseModelResponseToPlan(
                        rawText = rawText,
                        inferenceTier = InferenceTier.LOCAL_QWEN,
                        targetMinutes = resolvedMinutes,
                        allLibrary = allLibrary,
                        context = context,
                        hardwareAccelerator = backendLabel,
                        modelName = LocalQwenModelManager.MODEL_DISPLAY_NAME,
                        latencyMs = elapsedMs,
                        candidateCount = fullCatalogForAi.size,
                        fallbackCandidates = fullRankedPool
                    )
                }.onFailure { t ->
                    Log.w(TAG, "Offline Qwen 1.5B failed (${t.javaClass.simpleName}): ${t.message}", t)
                    fallbackReason = "Qwen 1.5B could not finish — switched to Instant Smart Flow"
                }.getOrNull()
            }
            val qwenPlan = withTimeoutOrNull(LOCAL_QWEN_DEADLINE_MS) { deferred.await() }
            if (qwenPlan != null) return@withContext qwenPlan
            deferred.cancel()
            if (enginePreference == AiEnginePreference.QWEN_1_5B) {
                val elapsedMs = (System.currentTimeMillis() - totalStartMs).coerceAtLeast(1L)
                return@withContext generateLocalSmartFlowRoutine(
                    prompt = cleanPrompt,
                    targetMinutes = resolvedMinutes,
                    posturePreference = resolvedPosture,
                    candidates = fullRankedPool,
                    allLibrary = allLibrary,
                    context = context,
                    hardwareAccelerator = hwName,
                    latencyMs = elapsedMs,
                    fallbackReason = fallbackReason
                )
            }
        }

        // Tier 1: On-Device Gemini Nano with live streaming Thinking
        val tryOnDevice = onDeviceReady && enginePreference != AiEnginePreference.CLOUD && enginePreference != AiEnginePreference.QWEN_1_5B
        if (tryOnDevice) {
            val startedMs = System.currentTimeMillis()
            val nanoPrompt = buildNanoPrompt(
                userGoal = cleanPrompt,
                defaultChipMinutes = targetMinutes,
                posturePreference = resolvedPosture,
                fullCatalog = fullCatalogForAi
            )
            val deferred = backgroundScope.async {
                runCatching {
                    val model = createOnDeviceModel()
                    val sb = StringBuilder()
                    model.generateContentStream(nanoPrompt).collect { chunk ->
                        val piece = chunk.text.orEmpty()
                        if (piece.isNotEmpty()) {
                            sb.append(piece)
                            val live = extractLiveStreamedThoughts(sb.toString())
                            if (live.isNotBlank()) onStreamingThought(live)
                        }
                    }
                    val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                    val rawText = sb.toString()
                    Log.i(TAG, "On-device Gemini Nano streamed in ${elapsedMs}ms (${rawText.length} chars): ${rawText.take(220)}")
                    val plan = parseModelResponseToPlan(
                        rawText = rawText,
                        inferenceTier = InferenceTier.ON_DEVICE_NPU,
                        targetMinutes = resolvedMinutes,
                        allLibrary = allLibrary,
                        context = context,
                        hardwareAccelerator = hwName,
                        modelName = _capabilityFlow.value.modelName ?: "Gemini Nano",
                        latencyMs = elapsedMs,
                        candidateCount = fullCatalogForAi.size,
                        fallbackCandidates = fullRankedPool
                    )
                    if (plan == null) {
                        Log.w(TAG, "On-device Gemini Nano returned unparseable output: $rawText")
                    }
                    plan
                }.onFailure { t ->
                    Log.w(TAG, "On-device Gemini Nano failed (${t.javaClass.simpleName}): ${t.message}", t)
                }.getOrNull()
            }
            val onDevicePlan = withTimeoutOrNull(ON_DEVICE_AI_DEADLINE_MS) { deferred.await() }
            if (onDevicePlan != null) return@withContext onDevicePlan
            deferred.cancel()
        }

        // Tier 2: Cloud Gemini with live streaming Thinking
        if (enginePreference == AiEnginePreference.ON_DEVICE) {
            fallbackReason = "On-Device TPU did not finish in time — switched to Instant Smart Flow"
        } else if (enginePreference == AiEnginePreference.QWEN_1_5B) {
            fallbackReason = "Download Qwen 1.5B first — switched to Instant Smart Flow"
        } else if (!isOnline) {
            fallbackReason = "Offline — built instantly with Smart Flow"
        } else {
            val deferred = backgroundScope.async {
                for (candidate in CLOUD_MODEL_CHAIN) {
                    val startedMs = System.currentTimeMillis()
                    val cloudPlan = runCatching {
                        val model = createCloudModel(candidate)
                        val sb = StringBuilder()
                        model.generateContentStream(llmPrompt).collect { chunk ->
                            val piece = chunk.text.orEmpty()
                            if (piece.isNotEmpty()) {
                                sb.append(piece)
                                val live = extractLiveStreamedThoughts(sb.toString())
                                if (live.isNotBlank()) onStreamingThought(live)
                            }
                        }
                        val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                        parseModelResponseToPlan(
                            rawText = sb.toString(),
                            inferenceTier = InferenceTier.CLOUD_GEMINI,
                            targetMinutes = resolvedMinutes,
                            allLibrary = allLibrary,
                            context = context,
                            hardwareAccelerator = hwName,
                            modelName = candidate.displayName,
                            latencyMs = elapsedMs,
                            candidateCount = fullCatalogForAi.size,
                            fallbackCandidates = fullRankedPool
                        )
                    }.onFailure { t ->
                        Log.w(TAG, "Cloud model ${candidate.modelId} failed (${t.javaClass.simpleName}: ${t.message})")
                        fallbackReason = "Cloud AI unavailable — switched to Instant Smart Flow"
                    }.getOrNull()

                    if (cloudPlan != null) {
                        Log.i(TAG, "Cloud model ${candidate.modelId} streamed in ${cloudPlan.latencyMs}ms (${cloudPlan.stretches.size} stretches)")
                        return@async cloudPlan
                    }
                }
                null
            }
            val cloudPlan = withTimeoutOrNull(CLOUD_AI_DEADLINE_MS) { deferred.await() }
            if (cloudPlan != null) return@withContext cloudPlan
            deferred.cancel()
        }

        // Tier 3: Instant Offline Smart Flow Matcher
        val elapsedMs = (System.currentTimeMillis() - totalStartMs).coerceAtLeast(1L)
        generateLocalSmartFlowRoutine(
            prompt = cleanPrompt,
            targetMinutes = resolvedMinutes,
            posturePreference = resolvedPosture,
            candidates = fullRankedPool,
            allLibrary = allLibrary,
            context = context,
            hardwareAccelerator = hwName,
            latencyMs = elapsedMs,
            fallbackReason = fallbackReason
        )
    }

    /**
     * Continuous Multi-Turn AI refinement: edits an existing [currentPlan] based on the user's
     * follow-up chat instruction while streaming live coaching thoughts.
     * Supports On-Device TPU (Gemini Nano, 100% offline), Cloud Gemini, or Auto (TPU -> Cloud).
     */
    @OptIn(PublicPreviewAPI::class)
    suspend fun refineRoutineWithChat(
        context: Context,
        currentPlan: GeneratedRoutinePlan,
        editInstruction: String,
        chatHistory: List<AiChatTurn>,
        posturePreference: PosturePreference = PosturePreference.ANY,
        enginePreference: AiEnginePreference = AiEnginePreference.AUTO,
        onStreamingThought: (String) -> Unit = {}
    ): GeneratedRoutinePlan? = withContext(Dispatchers.IO) {
        val cleanEdit = editInstruction.trim()
        if (cleanEdit.isBlank()) return@withContext null

        val hwName = detectDeviceAcceleratorName()
        val allLibrary = StretchLibrary.ALL_100_STRETCHES
        val hubById = buildHubMap(context, allLibrary)
        val fullCatalogForAi = buildFullDeduplicatedCatalog(allLibrary, hubById, posturePreference)
        val fullRankedPool = selectCandidatePool(
            prompt = cleanEdit,
            posturePreference = posturePreference,
            allLibrary = allLibrary,
            hubById = hubById,
            maxCandidates = 65
        )
        val currentMinutes = (currentPlan.totalDurationSeconds / 60).coerceIn(3, 60)
        val targetMinutes = extractTargetMinutes(cleanEdit, currentMinutes)
        val onDeviceReady = cachedOnDeviceAvailable ?: false
        val qwenReady = LocalQwenModelManager.isModelReady(context)

        // Tier 1b: Offline Qwen 2.5 1.5B multi-turn refinement (no 256-token output cap!)
        if (enginePreference == AiEnginePreference.QWEN_1_5B && qwenReady) {
            val refinePrompt = buildCloudRefinementPrompt(
                currentPlan = currentPlan,
                editInstruction = cleanEdit,
                chatHistory = chatHistory,
                posturePreference = posturePreference,
                fullCatalog = fullCatalogForAi,
                hubById = hubById
            )
            val startedMs = System.currentTimeMillis()
            val deferred = backgroundScope.async {
                runCatching {
                    val (rawText, backendLabel) = LocalQwenModelManager.generateStream(
                        context = context,
                        prompt = refinePrompt,
                        onTextChunk = { fullSoFar ->
                            val live = extractLiveStreamedThoughts(fullSoFar)
                            if (live.isNotBlank()) onStreamingThought(live)
                        }
                    )
                    val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                    Log.i(TAG, "Offline Qwen 1.5B refined routine in ${elapsedMs}ms (${rawText.length} chars)")
                    parseRefinementOrFullPlan(
                        rawText = rawText,
                        currentPlan = currentPlan,
                        inferenceTier = InferenceTier.LOCAL_QWEN,
                        targetMinutes = targetMinutes,
                        allLibrary = allLibrary,
                        context = context,
                        hardwareAccelerator = backendLabel,
                        modelName = LocalQwenModelManager.MODEL_DISPLAY_NAME,
                        latencyMs = elapsedMs,
                        candidateCount = fullCatalogForAi.size,
                        fallbackCandidates = fullRankedPool
                    )
                }.onFailure { t ->
                    Log.w(TAG, "Offline Qwen 1.5B refine failed (${t.javaClass.simpleName}): ${t.message}")
                }.getOrNull()
            }
            val qwenResult = withTimeoutOrNull(LOCAL_QWEN_DEADLINE_MS) { deferred.await() }
            if (qwenResult != null) return@withContext qwenResult
            deferred.cancel()
            return@withContext null
        }

        // Tier 1: On-Device TPU refinement (runs offline when available and not forced to Cloud)
        val tryOnDevice = onDeviceReady && enginePreference != AiEnginePreference.CLOUD && enginePreference != AiEnginePreference.QWEN_1_5B
        if (tryOnDevice) {
            val nanoRefinePrompt = buildNanoRefinementPrompt(
                currentPlan = currentPlan,
                editInstruction = cleanEdit,
                posturePreference = posturePreference,
                fullCatalog = fullCatalogForAi
            )
            val startedMs = System.currentTimeMillis()
            val deferred = backgroundScope.async {
                runCatching {
                    val model = createOnDeviceModel()
                    val sb = StringBuilder()
                    model.generateContentStream(nanoRefinePrompt).collect { chunk ->
                        val piece = chunk.text.orEmpty()
                        if (piece.isNotEmpty()) {
                            sb.append(piece)
                            val live = extractLiveStreamedThoughts(sb.toString())
                            if (live.isNotBlank()) onStreamingThought(live)
                        }
                    }
                    val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                    val rawText = sb.toString()
                    Log.i(TAG, "On-device TPU refined routine in ${elapsedMs}ms (${rawText.length} chars)")
                    parseRefinementOrFullPlan(
                        rawText = rawText,
                        currentPlan = currentPlan,
                        inferenceTier = InferenceTier.ON_DEVICE_NPU,
                        targetMinutes = targetMinutes,
                        allLibrary = allLibrary,
                        context = context,
                        hardwareAccelerator = hwName,
                        modelName = _capabilityFlow.value.modelName ?: "Gemini Nano",
                        latencyMs = elapsedMs,
                        candidateCount = fullCatalogForAi.size,
                        fallbackCandidates = fullRankedPool
                    )
                }.onFailure { t ->
                    Log.w(TAG, "On-device TPU refine failed (${t.javaClass.simpleName}): ${t.message}")
                }.getOrNull()
            }
            val nanoResult = withTimeoutOrNull(ON_DEVICE_AI_DEADLINE_MS) { deferred.await() }
            if (nanoResult != null) return@withContext nanoResult
            deferred.cancel()
        }

        if (enginePreference == AiEnginePreference.ON_DEVICE || !hasValidatedInternet(context)) {
            return@withContext null
        }

        // Tier 2: Cloud Gemini refinement
        val refinePrompt = buildCloudRefinementPrompt(
            currentPlan = currentPlan,
            editInstruction = cleanEdit,
            chatHistory = chatHistory,
            posturePreference = posturePreference,
            fullCatalog = fullCatalogForAi,
            hubById = hubById
        )

        val deferred = backgroundScope.async {
            for (candidate in CLOUD_MODEL_CHAIN) {
                val startedMs = System.currentTimeMillis()
                val refined = runCatching {
                    val model = createCloudModel(candidate)
                    val sb = StringBuilder()
                    model.generateContentStream(refinePrompt).collect { chunk ->
                        val piece = chunk.text.orEmpty()
                        if (piece.isNotEmpty()) {
                            sb.append(piece)
                            val live = extractLiveStreamedThoughts(sb.toString())
                            if (live.isNotBlank()) onStreamingThought(live)
                        }
                    }
                    val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                    parseModelResponseToPlan(
                        rawText = sb.toString(),
                        inferenceTier = InferenceTier.CLOUD_GEMINI,
                        targetMinutes = targetMinutes,
                        allLibrary = allLibrary,
                        context = context,
                        hardwareAccelerator = hwName,
                        modelName = candidate.displayName,
                        latencyMs = elapsedMs,
                        candidateCount = fullCatalogForAi.size,
                        fallbackCandidates = fullRankedPool
                    )
                }.onFailure { t ->
                    Log.w(TAG, "Cloud chat refine (${candidate.modelId}) failed: ${t.message}")
                }.getOrNull()

                if (refined != null) {
                    Log.i(TAG, "Cloud chat refined routine in ${refined.latencyMs}ms (${refined.stretches.size} stretches)")
                    return@async refined
                }
            }
            null
        }
        val result = withTimeoutOrNull(CLOUD_AI_DEADLINE_MS) { deferred.await() }
        if (result == null) deferred.cancel()
        result
    }

    internal fun generateLocalSmartFlowRoutine(
        prompt: String,
        targetMinutes: Int,
        posturePreference: PosturePreference,
        candidates: List<LibraryStretch>,
        allLibrary: List<LibraryStretch>,
        context: Context?,
        hardwareAccelerator: String = detectDeviceAcceleratorName(),
        latencyMs: Long = 1L,
        fallbackReason: String = "Instant Smart Flow (offline)"
    ): GeneratedRoutinePlan {
        val targetSeconds = targetMinutes * 60
        val byId = allLibrary.associateBy { it.id }
        val picked = mutableListOf<LibraryStretch>()
        val seenIds = mutableSetOf<String>()
        val seenPoseKeys = mutableSetOf<String>()
        var accumulatedSec = 0

        for (stretch in candidates) {
            if (accumulatedSec >= targetSeconds && picked.size >= 4) break
            val poseKey = poseDeduplicationKey(stretch)
            if (stretch.id in seenIds || poseKey in seenPoseKeys) continue

            picked.add(stretch)
            seenIds.add(stretch.id)
            seenPoseKeys.add(poseKey)
            accumulatedSec += stretch.defaultPrepSeconds + stretch.defaultHoldSeconds

            val partnerId = findBilateralPartnerId(stretch.id)
            if (partnerId != null && partnerId !in seenIds) {
                byId[partnerId]?.let { partner ->
                    val partnerKey = poseDeduplicationKey(partner)
                    if (seenPoseKeys.add(partnerKey)) {
                        picked.add(partner)
                        seenIds.add(partner.id)
                        accumulatedSec += partner.defaultPrepSeconds + partner.defaultHoldSeconds
                    }
                }
            }
        }

        val entities = buildSmartFlowEntities(picked, targetMinutes, context)
        val name = buildFriendlyRoutineTitle(prompt, targetMinutes, posturePreference)
        val description = "Personalized $targetMinutes-minute Smart Flow routine for \"$prompt\"."
        val rationale = "Matched top stretches for your goal, balanced left & right sides, and ordered them smoothly by posture."

        val thinkingSteps = listOf(
            "Engine: Instant Smart Flow (no LLM, ${latencyMs}ms)",
            fallbackReason,
            "Scored ${allLibrary.size} unique stretches for \"$prompt\" (${posturePreference.label})",
            "Paired left/right bilateral stretches and removed duplicate poses",
            "Sequenced ${entities.size} stretches in Smart Flow posture order (~${targetMinutes} min)"
        )

        return GeneratedRoutinePlan(
            name = name,
            description = description,
            stretches = entities,
            inferenceTier = InferenceTier.LOCAL_SMART_FLOW,
            rationale = rationale,
            hardwareAccelerator = hardwareAccelerator,
            modelName = "Instant Smart Flow",
            latencyMs = latencyMs,
            thinkingSteps = thinkingSteps
        )
    }

    internal fun buildHubMap(
        context: Context?,
        allLibrary: List<LibraryStretch>
    ): Map<String, PostureHub> {
        return allLibrary.associate { stretch ->
            val manifestHub = context?.let { ctx ->
                PoseManifestRepository.getPoseMetaForStretch(ctx, stretch.name, stretch.category.title)?.postureHub
            }
            stretch.id to (manifestHub ?: inferHubFromText(stretch))
        }
    }

    internal fun inferHubFromText(stretch: LibraryStretch): PostureHub {
        val text = "${stretch.name} ${stretch.prepCue} ${stretch.holdCue}".lowercase()
        return when {
            listOf("lie on your back", "supine", "savasana", "reclining", "happy baby", "bridge", "wind-relieving", "legs up").any { it in text } -> PostureHub.SUPINE
            listOf("lie on your stomach", "prone", "cobra", "sphinx", "locust", "bow pose", "bhujangasana").any { it in text } -> PostureHub.PRONE
            listOf("kneel", "all fours", "tabletop", "child's pose", "cat-cow", "puppy pose", "pigeon", "lunge").any { it in text } -> PostureHub.KNEELING
            listOf("sit", "seated", "cross-legged", "sukhasana", "padmasana", "butterfly", "baddha konasana", "boat", "passthrough").any { it in text } -> PostureHub.SEATED
            else -> PostureHub.STANDING
        }
    }

    internal fun extractTargetMinutes(prompt: String, fallbackMinutes: Int): Int {
        val regex = Regex("""(\d{1,2})\s*(min|mins|minute|minutes|m)\b""", RegexOption.IGNORE_CASE)
        val match = regex.find(prompt)
        val parsed = match?.groupValues?.getOrNull(1)?.toIntOrNull()
        return (parsed ?: fallbackMinutes).coerceIn(3, 60)
    }

    internal fun extractPosturePreference(prompt: String, explicit: PosturePreference): PosturePreference {
        if (explicit != PosturePreference.ANY) return explicit
        val lower = prompt.lowercase()
        return when {
            listOf("floor only", "on the floor", "mat only", "no standing", "bedtime", "before sleep", "in bed").any { it in lower } ->
                PosturePreference.FLOOR_ONLY
            listOf("seated only", "at my desk", "desk break", "office chair", "sitting only").any { it in lower } ->
                PosturePreference.SEATED
            listOf("standing only", "no floor", "stay standing").any { it in lower } ->
                PosturePreference.STANDING
            else -> PosturePreference.ANY
        }
    }

    internal fun matchesPosture(hub: PostureHub, pref: PosturePreference): Boolean = when (pref) {
        PosturePreference.ANY -> true
        PosturePreference.FLOOR_ONLY -> hub != PostureHub.STANDING
        PosturePreference.SEATED -> hub == PostureHub.SEATED
        PosturePreference.STANDING -> hub == PostureHub.STANDING
    }

    internal fun selectCandidatePool(
        prompt: String,
        posturePreference: PosturePreference,
        allLibrary: List<LibraryStretch>,
        hubById: Map<String, PostureHub>,
        maxCandidates: Int = 34
    ): List<LibraryStretch> {
        val postureFiltered = allLibrary.filter { s ->
            matchesPosture(hubById[s.id] ?: PostureHub.STANDING, posturePreference)
        }.ifEmpty { allLibrary }

        val scored = postureFiltered.map { stretch ->
            stretch to scoreStretchForPrompt(stretch, prompt, hubById[stretch.id] ?: PostureHub.STANDING)
        }.sortedByDescending { it.second }

        val top = scored.take(maxCandidates).map { it.first }.toMutableList()
        // Ensure bilateral partners are present in the candidate pool
        val topIds = top.map { it.id }.toMutableSet()
        val byId = allLibrary.associateBy { it.id }
        top.toList().forEach { s ->
            val partnerId = findBilateralPartnerId(s.id)
            if (partnerId != null && partnerId !in topIds && byId.containsKey(partnerId)) {
                top.add(byId.getValue(partnerId))
                topIds.add(partnerId)
            }
        }
        return top
    }

    internal fun scoreStretchForPrompt(
        stretch: LibraryStretch,
        prompt: String,
        hub: PostureHub
    ): Int {
        val lowerPrompt = prompt.lowercase()
        val haystack = "${stretch.name} ${stretch.category.title} ${stretch.benefits} ${stretch.prepCue} ${stretch.holdCue} ${stretch.indianName.orEmpty()}".lowercase()
        var score = 0

        val keywordGroups = listOf(
            listOf("neck", "cervical", "headache", "jaw") to listOf("neck", "cervical", "trapezius", "levator", "scm"),
            listOf("shoulder", "shoulders", "rotator", "scapula") to listOf("shoulder", "deltoid", "scapula", "trapezius", "rotator", "eagle arms"),
            listOf("desk", "office", "computer", "work", "posture", "slouch") to listOf("desk", "slouch", "neck", "shoulder", "chest", "wrist", "thoracic", "forward head"),
            listOf("chest", "upper back", "thoracic", "hunch") to listOf("chest", "pectoral", "thoracic", "upper back", "rhomboid", "heart"),
            listOf("lower back", "back pain", "spine", "lumbar", "sciatica") to listOf("lower back", "lumbar", "spine", "spinal", "cat-cow", "child", "twist", "cobra", "bridge"),
            listOf("hip", "hips", "glute", "glutes", "groin", "piriformis", "pelvis") to listOf("hip", "glute", "piriformis", "pigeon", "butterfly", "lunge", "groin", "figure-4"),
            listOf("hamstring", "hamstrings", "leg", "legs", "run", "running", "runner", "post-run") to listOf("hamstring", "quad", "calf", "calves", "leg", "hip flexor", "lunge", "forward fold"),
            listOf("quad", "quads", "thigh", "knee") to listOf("quad", "thigh", "hip flexor", "lunge"),
            listOf("calf", "calves", "ankle", "foot", "feet", "plantar") to listOf("calf", "calves", "achilles", "ankle", "foot", "feet"),
            listOf("wrist", "wrists", "arm", "arms", "forearm", "hand", "typing") to listOf("wrist", "forearm", "arm", "triceps", "biceps"),
            listOf("morning", "wake", "energy", "energize", "sun", "surya") to listOf("morning", "spine", "chest", "standing", "cat-cow", "cobra", "sun", "reach"),
            listOf("sleep", "bedtime", "night", "relax", "calm", "stress", "anxiety", "unwind") to listOf("relax", "calm", "restorative", "savasana", "child", "supine", "breathe", "gentle", "twist", "pranayama"),
            listOf("yoga", "asana", "pranayama", "breath", "meditation") to listOf("asana", "yoga", "pranayama", "breath", "warrior", "cobra", "lotus", "tree")
        )

        keywordGroups.forEach { (triggers, targets) ->
            if (triggers.any { it in lowerPrompt }) {
                targets.forEach { target ->
                    if (target in haystack) score += 12
                }
            }
        }

        // Direct token overlap
        val promptTokens = lowerPrompt.split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }
        promptTokens.forEach { token ->
            if (token in stretch.name.lowercase()) score += 15
            else if (token in stretch.category.title.lowercase()) score += 10
            else if (token in haystack) score += 4
        }

        // Restorative/sleep boost for floor poses
        if (listOf("sleep", "bedtime", "night", "relax", "unwind").any { it in lowerPrompt }) {
            if (hub == PostureHub.SUPINE || hub == PostureHub.SEATED || hub == PostureHub.KNEELING) score += 8
        }

        // Gentle baseline diversity so empty/generic prompts pick well-rounded poses
        if (score == 0) {
            score = when (stretch.category) {
                StretchCategory.LOWER_BACK_CORE, StretchCategory.HIPS_GLUTES -> 5
                StretchCategory.NECK_SHOULDERS, StretchCategory.HAMSTRINGS_QUADS -> 4
                else -> 3
            }
        }
        return score
    }

    internal fun buildFullDeduplicatedCatalog(
        allLibrary: List<LibraryStretch>,
        hubById: Map<String, PostureHub>,
        posturePreference: PosturePreference
    ): List<LibraryStretch> {
        val seenKeys = mutableSetOf<String>()
        val uniqueAll = allLibrary.filter { seenKeys.add(poseDeduplicationKey(it)) }
        val filtered = uniqueAll.filter { s ->
            matchesPosture(hubById[s.id] ?: PostureHub.STANDING, posturePreference)
        }
        return filtered.ifEmpty { uniqueAll }
    }

    internal fun buildNanoPrompt(
        userGoal: String,
        defaultChipMinutes: Int,
        posturePreference: PosturePreference,
        fullCatalog: List<LibraryStretch>
    ): String {
        val allIds = fullCatalog.joinToString(",") { it.id }
        return """
            You are Stretch Coach, a yoga & mobility coach.
            User request: "$userGoal"
            Default duration (ONLY if request omits a time): $defaultChipMinutes min. Posture: ${posturePreference.label}.
            Structure: gentle warm-up -> targeted peak stretches -> restorative cool-down. Pair left/right poses.
            First stream 3 concise anatomical bullets under THOUGHTS: (why these poses & holds fit), then $JSON_DELIMITER, then ONE JSON object with keys name, target_minutes, items ([{"id":"...","hold":45}]).
            Example:
            THOUGHTS:
            - Warms up the lumbar spine gently before deeper hip opening.
            - Uses longer 50s unilateral holds to release tight hip flexors and glutes.
            - Finishes with supine twists to decompress the lower back.
            $JSON_DELIMITER
            {"name":"Hip & Spine Flow","target_minutes":10,"items":[{"id":"cat_cow_spinal_flow","hold":45},{"id":"child_pose_lat_reach","hold":45}]}
            Full pose ID catalog:
            $allIds
        """.trimIndent()
    }

    internal fun buildNanoRefinementPrompt(
        currentPlan: GeneratedRoutinePlan,
        editInstruction: String,
        posturePreference: PosturePreference,
        fullCatalog: List<LibraryStretch>
    ): String {
        val currentCompact = currentPlan.stretches.joinToString(",") { s ->
            "${s.libraryId ?: s.name}:${s.holdSeconds}"
        }
        val currentMin = (currentPlan.totalDurationSeconds / 60).coerceAtLeast(1)
        val allIds = fullCatalog.joinToString(",") { it.id }
        return """
            Edit this routine ("${currentPlan.name}", ~${currentMin}m): $currentCompact
            User edit: "$editInstruction". Posture: ${posturePreference.label}.
            Return a COMPACT JSON PATCH (only what changes — do NOT repeat unchanged poses!) with optional keys:
            - "hold_delta_sec": integer to add/subtract from every pose's hold (e.g. 5 or -5)
            - "remove": ["id_to_remove"]
            - "add": [{"id":"new_id","hold":45}] (ONLY valid IDs from catalog)
            - "name": optional new routine name
            First write 2 short bullets under THOUGHTS: explaining what you changed and why, then $JSON_DELIMITER, then ONE JSON patch object.
            Example:
            THOUGHTS:
            - Added 5 seconds to each stretch hold to deepen tissue release.
            - Kept the existing balanced posture sequence intact.
            $JSON_DELIMITER
            {"hold_delta_sec":5}
            Catalog IDs:
            $allIds
        """.trimIndent()
    }

    internal fun buildCompactPrompt(
        userGoal: String,
        defaultChipMinutes: Int,
        posturePreference: PosturePreference,
        fullCatalog: List<LibraryStretch>,
        hubById: Map<String, PostureHub>
    ): String {
        val catalogLines = fullCatalog.joinToString("\n") { s ->
            val hub = hubById[s.id]?.name ?: "STANDING"
            "${s.id}|${s.name}|$hub"
        }
        return """
            You are Stretch Coach, a senior yoga therapist & sports physiotherapist.
            User request: "$userGoal"
            Default duration (ONLY use if the user's request does not mention a duration): $defaultChipMinutes minutes.
            Posture filter: ${posturePreference.label}.

            Coaching & Sequencing Principles:
            - If the user mentions a duration in their request (e.g. "50 mins", "half an hour", "7 min"), honor THAT duration over the default and return it in "target_minutes".
            - Structure the session intelligently: gentle joint warm-up -> targeted peak stretches for the user's stated muscles/pain points -> restorative decompression cool-down.
            - Choose ONLY stretch IDs from the Full Catalog below. Set "hold" (seconds, 20-120s) per pose so total session time (~8s prep + hold per pose) naturally matches target_minutes.
            - Always pair unilateral Right/Left stretches with matching hold times. Never pick duplicate poses.

            Output Format (STRICT — stream THOUGHTS first so the user can read your live reasoning):
            THOUGHTS:
            - <4 to 5 insightful, anatomical coaching bullets explaining WHY you chose this progression, specific muscle groups targeted, and hold duration strategy. Never mention catalog counts or system rules.>
            $JSON_DELIMITER
            {"name":"...","target_minutes":10,"description":"...","rationale":"...","items":[{"id":"cat_cow_spinal_flow","hold":45},{"id":"supta_matsyendrasana_twist_right","hold":50},{"id":"supta_matsyendrasana_twist_left","hold":50}]}

            Full Catalog (id|name|hub):
            $catalogLines
        """.trimIndent()
    }

    internal fun buildCloudRefinementPrompt(
        currentPlan: GeneratedRoutinePlan,
        editInstruction: String,
        chatHistory: List<AiChatTurn>,
        posturePreference: PosturePreference,
        fullCatalog: List<LibraryStretch>,
        hubById: Map<String, PostureHub>
    ): String {
        val currentLines = currentPlan.stretches.joinToString("\n") { s ->
            "${s.libraryId ?: s.name}|${s.name}|${s.holdSeconds}s"
        }
        val historyBlock = if (chatHistory.isEmpty()) {
            "None"
        } else {
            chatHistory.takeLast(4).joinToString("\n") { turn ->
                "User: ${turn.userMessage}\nCoach: ${turn.coachSummary}"
            }
        }
        val catalogLines = fullCatalog.joinToString("\n") { s ->
            val hub = hubById[s.id]?.name ?: "STANDING"
            "${s.id}|${s.name}|$hub"
        }
        val currentMin = (currentPlan.totalDurationSeconds / 60).coerceAtLeast(1)
        return """
            You are Stretch Coach, a senior yoga therapist & sports physiotherapist editing an existing routine in a continuous conversation.

            Current Routine: "${currentPlan.name}" (~$currentMin min)
            Current Stretches (id|name|hold):
            $currentLines

            Recent Conversation:
            $historyBlock

            New User Edit Request: "$editInstruction"
            Posture filter: ${posturePreference.label}.

            Rules:
            - Keep stretches that still fit well, and surgically swap, add, remove, or adjust hold times to fulfill the user's edit request.
            - Choose ONLY valid IDs from the Full Catalog below. Pair Right/Left stretches with equal hold times. No duplicate poses.
            - If the user asks to shorten/lengthen the routine, update "target_minutes" and pose holds accordingly.

            Output Format (STRICT — stream THOUGHTS first):
            THOUGHTS:
            - <3 to 4 clear coaching bullets explaining WHAT you changed and WHY it better serves the user's body/request.>
            $JSON_DELIMITER
            {"name":"...","target_minutes":$currentMin,"description":"...","rationale":"...","items":[{"id":"...","hold":45}]}

            Full Catalog (id|name|hub):
            $catalogLines
        """.trimIndent()
    }

    /**
     * Parses either a compact JSON refinement patch (`hold_delta_sec`, `remove`, `add`) OR a full
     * routine JSON (`items` / `stretch_ids`), including truncated Nano output salvage.
     */
    internal fun parseRefinementOrFullPlan(
        rawText: String,
        currentPlan: GeneratedRoutinePlan,
        inferenceTier: InferenceTier,
        targetMinutes: Int,
        allLibrary: List<LibraryStretch>,
        context: Context?,
        hardwareAccelerator: String,
        modelName: String,
        latencyMs: Long,
        candidateCount: Int,
        fallbackCandidates: List<LibraryStretch> = emptyList()
    ): GeneratedRoutinePlan? {
        val streamedBullets = extractThoughtBullets(rawText)
        val delimIdx = rawText.indexOf(JSON_DELIMITER, ignoreCase = true)
        val jsonRegion = if (delimIdx >= 0) rawText.substring(delimIdx + JSON_DELIMITER.length) else rawText
        val jsonStart = jsonRegion.indexOf('{')
        val jsonEnd = jsonRegion.lastIndexOf('}')
        val obj = if (jsonStart >= 0 && jsonEnd > jsonStart) {
            runCatching { JSONObject(jsonRegion.substring(jsonStart, jsonEnd + 1)) }.getOrNull()
        } else null

        val isPatch = obj != null && (
            obj.has("hold_delta_sec") || obj.has("remove") || obj.has("add")
        ) && !obj.has("items") && !obj.has("stretch_ids")

        if (isPatch && obj != null) {
            val holdDelta = obj.optInt("hold_delta_sec", 0).coerceIn(-60, 90)
            val removeIds = mutableSetOf<String>()
            obj.optJSONArray("remove")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.isNotBlank()) {
                        removeIds.add(id)
                        findBilateralPartnerId(id)?.let { removeIds.add(it) }
                    }
                }
            }

            val byId = allLibrary.associateBy { it.id }
            val updatedStretches = currentPlan.stretches
                .filter { s -> (s.libraryId ?: s.name) !in removeIds }
                .map { s -> s.copy(holdSeconds = (s.holdSeconds + holdDelta).coerceIn(15, 180)) }
                .toMutableList()

            val existingIds = updatedStretches.mapNotNull { it.libraryId }.toMutableSet()
            obj.optJSONArray("add")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val itemObj = arr.optJSONObject(i)
                    val id = itemObj?.optString("id")?.trim() ?: arr.optString(i).trim()
                    val customHold = itemObj?.optInt("hold", -1)?.takeIf { it in 15..180 }
                    val lib = byId[id] ?: StretchLibrary.getById(id) ?: continue
                    if (existingIds.add(lib.id)) {
                        updatedStretches.add(
                            StretchEntity(
                                routineId = 0L,
                                libraryId = lib.id,
                                name = lib.name,
                                indianName = lib.indianName,
                                category = lib.category.title,
                                preparationSeconds = lib.defaultPrepSeconds,
                                holdSeconds = customHold ?: lib.defaultHoldSeconds,
                                prepCue = lib.prepCue,
                                holdCue = lib.holdCue,
                                notes = lib.benefits,
                                enabled = true,
                                voiceCueEnabled = true,
                                sortOrder = updatedStretches.size
                            )
                        )
                    }
                    findBilateralPartnerId(lib.id)?.let { partnerId ->
                        if (existingIds.add(partnerId)) {
                            byId[partnerId]?.let { partner ->
                                updatedStretches.add(
                                    StretchEntity(
                                        routineId = 0L,
                                        libraryId = partner.id,
                                        name = partner.name,
                                        indianName = partner.indianName,
                                        category = partner.category.title,
                                        preparationSeconds = partner.defaultPrepSeconds,
                                        holdSeconds = customHold ?: partner.defaultHoldSeconds,
                                        prepCue = partner.prepCue,
                                        holdCue = partner.holdCue,
                                        notes = partner.benefits,
                                        enabled = true,
                                        voiceCueEnabled = true,
                                        sortOrder = updatedStretches.size
                                    )
                                )
                            }
                        }
                    }
                }
            }

            if (updatedStretches.isEmpty()) return null

            val ordered = if (context != null) {
                PoseManifestRepository.sortStretchesBySmartFlow(context, updatedStretches)
            } else {
                updatedStretches
            }.mapIndexed { idx, s -> s.copy(sortOrder = idx) }

            val actualMin = (ordered.sumOf { it.preparationSeconds + it.holdSeconds } / 60).coerceAtLeast(1)
            val latencySec = String.format(java.util.Locale.US, "%.1fs", latencyMs / 1000.0)
            val engineSummary = if (inferenceTier == InferenceTier.ON_DEVICE_NPU) {
                "$modelName • $hardwareAccelerator • ~${actualMin} min ($latencySec)"
            } else {
                "$modelName • Cloud • ~${actualMin} min ($latencySec)"
            }
            val thinking = mutableListOf(engineSummary)
            if (streamedBullets.isNotEmpty()) {
                thinking.addAll(streamedBullets)
            } else {
                val desc = buildList {
                    if (holdDelta != 0) add("Adjusted each hold by ${if (holdDelta > 0) "+$holdDelta" else "$holdDelta"}s")
                    if (removeIds.isNotEmpty()) add("Removed ${removeIds.size} pose(s)")
                }.joinToString(" • ").ifBlank { "Refined routine sequence" }
                thinking.add(desc)
            }

            return currentPlan.copy(
                name = obj.optString("name").trim().ifBlank { currentPlan.name }.take(80),
                stretches = ordered,
                inferenceTier = inferenceTier,
                rationale = streamedBullets.firstOrNull() ?: currentPlan.rationale,
                hardwareAccelerator = hardwareAccelerator,
                modelName = modelName,
                latencyMs = latencyMs,
                thinkingSteps = thinking
            )
        }

        // Otherwise fall back to full-plan parsing (with truncated-JSON salvage)
        return parseModelResponseToPlan(
            rawText = rawText,
            inferenceTier = inferenceTier,
            targetMinutes = targetMinutes,
            allLibrary = allLibrary,
            context = context,
            hardwareAccelerator = hardwareAccelerator,
            modelName = modelName,
            latencyMs = latencyMs,
            candidateCount = candidateCount,
            fallbackCandidates = fallbackCandidates
        )
    }

    internal fun parseModelResponseToPlan(
        rawText: String,
        inferenceTier: InferenceTier,
        targetMinutes: Int,
        allLibrary: List<LibraryStretch>,
        context: Context?,
        hardwareAccelerator: String = detectDeviceAcceleratorName(),
        modelName: String = if (inferenceTier == InferenceTier.ON_DEVICE_NPU) "Gemini Nano" else "Gemini 3.8 Flash",
        latencyMs: Long = 0L,
        candidateCount: Int = 34,
        fallbackCandidates: List<LibraryStretch> = emptyList()
    ): GeneratedRoutinePlan? {
        val streamedBullets = extractThoughtBullets(rawText)
        val delimIdx = rawText.indexOf(JSON_DELIMITER, ignoreCase = true)
        val jsonSearchRegion = if (delimIdx >= 0) rawText.substring(delimIdx + JSON_DELIMITER.length) else rawText
        val jsonStart = jsonSearchRegion.indexOf('{')
        if (jsonStart < 0) return null
        val jsonEnd = jsonSearchRegion.lastIndexOf('}')

        val obj = if (jsonEnd > jsonStart) {
            runCatching { JSONObject(jsonSearchRegion.substring(jsonStart, jsonEnd + 1)) }.getOrNull()
        } else null

        val rawJsonSlice = jsonSearchRegion.substring(jsonStart)
        val aiTargetMinutes = obj?.optInt("target_minutes", -1)?.takeIf { it in 3..60 }
            ?: Regex(""""target_minutes"\s*:\s*(\d{1,2})""").find(rawJsonSlice)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 3..60 }
        val effectiveTargetMinutes = aiTargetMinutes ?: targetMinutes

        val byId = allLibrary.associateBy { it.id }
        val picked = mutableListOf<LibraryStretch>()
        val aiHoldById = mutableMapOf<String, Int>()
        val seenIds = mutableSetOf<String>()

        if (obj != null) {
            // Preferred format: "items": [{"id": "...", "hold": 45}, ...]
            val itemsArray = obj.optJSONArray("items")
            if (itemsArray != null && itemsArray.length() > 0) {
                for (i in 0 until itemsArray.length()) {
                    val itemObj = itemsArray.optJSONObject(i) ?: continue
                    val id = itemObj.optString("id").trim()
                    val aiHold = itemObj.optInt("hold", -1).takeIf { it in 15..180 }
                    val match = byId[id] ?: StretchLibrary.getById(id) ?: continue
                    if (seenIds.add(match.id)) {
                        picked.add(match)
                        if (aiHold != null) aiHoldById[match.id] = aiHold
                    }
                    val partnerId = findBilateralPartnerId(match.id)
                    if (partnerId != null && seenIds.add(partnerId)) {
                        byId[partnerId]?.let { partner ->
                            picked.add(partner)
                            if (aiHold != null) aiHoldById[partner.id] = aiHold
                        }
                    }
                }
            }

            // Backwards-compatible fallback: "stretch_ids": ["id1", "id2", ...]
            if (picked.isEmpty()) {
                val idsArray = obj.optJSONArray("stretch_ids")
                if (idsArray != null) {
                    for (i in 0 until idsArray.length()) {
                        val id = idsArray.optString(i).trim()
                        val match = byId[id] ?: StretchLibrary.getById(id) ?: continue
                        if (seenIds.add(match.id)) {
                            picked.add(match)
                        }
                        val partnerId = findBilateralPartnerId(match.id)
                        if (partnerId != null && seenIds.add(partnerId)) {
                            byId[partnerId]?.let { picked.add(it) }
                        }
                    }
                }
            }
        } else {
            // Salvage complete {"id":"...","hold":45} entries if Gemini Nano truncated at 256 output tokens
            val itemRegex = Regex(""""id"\s*:\s*"([a-z0-9_]+)"[^}]*?"hold"\s*:\s*(\d{2,3})""", RegexOption.IGNORE_CASE)
            itemRegex.findAll(rawJsonSlice).forEach { m ->
                val id = m.groupValues[1].trim()
                val aiHold = m.groupValues[2].toIntOrNull()?.takeIf { it in 15..180 }
                val match = byId[id] ?: StretchLibrary.getById(id) ?: return@forEach
                if (seenIds.add(match.id)) {
                    picked.add(match)
                    if (aiHold != null) aiHoldById[match.id] = aiHold
                }
                val partnerId = findBilateralPartnerId(match.id)
                if (partnerId != null && seenIds.add(partnerId)) {
                    byId[partnerId]?.let { partner ->
                        picked.add(partner)
                        if (aiHold != null) aiHoldById[partner.id] = aiHold
                    }
                }
            }
        }

        if (picked.size < 2) return null

        // Only top up if the model returned far less than the requested duration (e.g. Nano's 256-token output cap on 30-60m)
        val targetSec = effectiveTargetMinutes * 60
        var toppedUpCount = 0
        if (fallbackCandidates.isNotEmpty()) {
            val seenPoseKeys = picked.map { poseDeduplicationKey(it) }.toMutableSet()
            val currentSec = picked.sumOf { it.defaultPrepSeconds + (aiHoldById[it.id] ?: it.defaultHoldSeconds) }
            val maxScale = if (effectiveTargetMinutes >= 30) 1.65f else 1.25f
            if ((currentSec * maxScale).toInt() < (targetSec * 0.80f).toInt()) {
                var accumSec = currentSec
                val fillTargetSec = (targetSec / (if (effectiveTargetMinutes >= 30) 1.35f else 1.05f)).toInt()
                for (cand in fallbackCandidates) {
                    if (accumSec >= fillTargetSec || picked.size >= 50) break
                    if (cand.id in seenIds || !seenPoseKeys.add(poseDeduplicationKey(cand))) continue
                    seenIds.add(cand.id)
                    picked.add(cand)
                    accumSec += cand.defaultPrepSeconds + cand.defaultHoldSeconds
                    toppedUpCount++
                    val partnerId = findBilateralPartnerId(cand.id)
                    if (partnerId != null && partnerId !in seenIds) {
                        byId[partnerId]?.let { partner ->
                            if (seenPoseKeys.add(poseDeduplicationKey(partner))) {
                                seenIds.add(partnerId)
                                picked.add(partner)
                                accumSec += partner.defaultPrepSeconds + partner.defaultHoldSeconds
                                toppedUpCount++
                            }
                        }
                    }
                }
            }
        }

        val salvagedName = Regex(""""name"\s*:\s*"([^"]+)"""").find(rawJsonSlice)?.groupValues?.getOrNull(1)
        val name = (obj?.optString("name") ?: salvagedName).orEmpty().trim()
            .ifBlank { "AI Custom Flow ($effectiveTargetMinutes min)" }.take(80)
        val description = obj?.optString("description").orEmpty().trim()
            .ifBlank { "Personalized $effectiveTargetMinutes-minute mobility sequence." }
            .take(240)
        val topCategories = picked.map { it.category.title }.distinct().take(3).joinToString(", ")
        val rationale = obj?.optString("rationale").orEmpty().trim()
            .ifBlank { "Focused on $topCategories with balanced left/right symmetry for your ${effectiveTargetMinutes}-minute goal." }
            .take(200)

        val entities = buildSmartFlowEntities(picked, effectiveTargetMinutes, context, aiHoldById)
        val actualMin = (entities.sumOf { it.preparationSeconds + it.holdSeconds } / 60).coerceAtLeast(1)

        val modelThinking = mutableListOf<String>()
        val latencySec = String.format(java.util.Locale.US, "%.1fs", latencyMs / 1000.0)
        val engineSummary = when (inferenceTier) {
            InferenceTier.ON_DEVICE_NPU -> "$modelName • $hardwareAccelerator • ~${actualMin} min ($latencySec)"
            InferenceTier.LOCAL_QWEN -> "$modelName • $hardwareAccelerator (Offline) • ~${actualMin} min ($latencySec)"
            else -> "$modelName • Cloud • ~${actualMin} min ($latencySec)"
        }
        modelThinking.add(engineSummary)
        val thinkingArr = obj?.optJSONArray("thinking")
        if (streamedBullets.isNotEmpty()) {
            modelThinking.addAll(streamedBullets)
        } else if (thinkingArr != null && thinkingArr.length() > 0) {
            for (i in 0 until thinkingArr.length()) {
                val step = thinkingArr.optString(i).trim()
                if (step.isNotBlank()) modelThinking.add(step)
            }
        } else if (rationale.isNotBlank()) {
            modelThinking.add(rationale)
        }

        return GeneratedRoutinePlan(
            name = name,
            description = description,
            stretches = entities,
            inferenceTier = inferenceTier,
            rationale = rationale,
            hardwareAccelerator = hardwareAccelerator,
            modelName = modelName,
            latencyMs = latencyMs,
            thinkingSteps = modelThinking
        )
    }

    /**
     * Canonical pose deduplication key (visual drawable + side) so AI routines never include
     * two stretches representing the same physical pose on the same side (e.g. English + Sanskrit variants).
     */
    internal fun poseDeduplicationKey(stretch: LibraryStretch): String {
        val drawableRes = com.example.data.ArtworkMapper.getDrawableForStretch(stretch.name, stretch.category.title)
        val lower = "${stretch.id} ${stretch.name}".lowercase()
        val side = when {
            Regex("\\bleft\\b").containsMatchIn(lower) || stretch.id.endsWith("_left") -> "left"
            Regex("\\bright\\b").containsMatchIn(lower) || stretch.id.endsWith("_right") -> "right"
            else -> "center"
        }
        return if (drawableRes != null) "res_${drawableRes}_$side" else "id_${stretch.id}"
    }

    private fun buildSmartFlowEntities(
        selected: List<LibraryStretch>,
        targetMinutes: Int,
        context: Context?,
        aiHoldById: Map<String, Int> = emptyMap()
    ): List<StretchEntity> {
        val seenKeys = mutableSetOf<String>()
        val uniqueSelected = selected.filter { seenKeys.add(poseDeduplicationKey(it)) }
        val hasAiHolds = aiHoldById.isNotEmpty()
        val rawTotal = uniqueSelected.sumOf { it.defaultPrepSeconds + (aiHoldById[it.id] ?: it.defaultHoldSeconds) }.coerceAtLeast(1)
        val targetSec = targetMinutes * 60
        val maxScale = if (targetMinutes >= 30) 1.85f else 1.35f
        val maxHold = if (targetMinutes >= 30) 120 else 90
        // If the AI explicitly provided hold durations per pose and total is already within ±20% of target, preserve exact AI holds
        val holdScale = if (hasAiHolds && rawTotal in (targetSec * 0.80f).toInt()..(targetSec * 1.20f).toInt()) {
            1.0f
        } else {
            (targetSec.toFloat() / rawTotal.toFloat()).coerceIn(0.75f, maxScale)
        }

        val rawEntities = uniqueSelected.mapIndexed { idx, lib ->
            val baseHold = aiHoldById[lib.id] ?: lib.defaultHoldSeconds
            val scaledHold = if (holdScale == 1.0f) baseHold else ((baseHold * holdScale) / 5f).roundToInt() * 5
            StretchEntity(
                routineId = 0L,
                libraryId = lib.id,
                name = lib.name,
                indianName = lib.indianName,
                category = lib.category.title,
                preparationSeconds = lib.defaultPrepSeconds,
                holdSeconds = scaledHold.coerceIn(15, maxHold),
                prepCue = lib.prepCue,
                holdCue = lib.holdCue,
                notes = lib.benefits,
                enabled = true,
                voiceCueEnabled = true,
                sortOrder = idx
            )
        }

        val ordered = if (context != null) {
            PoseManifestRepository.sortStretchesBySmartFlow(context, rawEntities)
        } else {
            rawEntities
        }
        return ordered.mapIndexed { idx, entity -> entity.copy(sortOrder = idx) }
    }

    internal fun findBilateralPartnerId(id: String): String? = when {
        id.endsWith("_right") -> id.removeSuffix("_right") + "_left"
        id.endsWith("_left") -> id.removeSuffix("_left") + "_right"
        else -> null
    }

    private fun buildFriendlyRoutineTitle(
        prompt: String,
        targetMinutes: Int,
        posturePreference: PosturePreference
    ): String {
        val lower = prompt.lowercase()
        val theme = when {
            "desk" in lower || "office" in lower -> "Desk Reset Flow"
            "neck" in lower && "shoulder" in lower -> "Neck & Shoulder Relief"
            "neck" in lower -> "Neck Tension Release"
            "lower back" in lower || "back" in lower || "spine" in lower -> "Spine & Back Relief"
            "hip" in lower || "glute" in lower -> "Deep Hip Opener"
            "run" in lower || "hamstring" in lower || "leg" in lower -> "Runner's Leg Recovery"
            "sleep" in lower || "bedtime" in lower || "night" in lower -> "Bedtime Unwind"
            "morning" in lower || "wake" in lower -> "Morning Mobility"
            posturePreference == PosturePreference.FLOOR_ONLY -> "Floor Sanctuary Flow"
            posturePreference == PosturePreference.SEATED -> "Seated Mobility Flow"
            posturePreference == PosturePreference.STANDING -> "Standing Energy Flow"
            else -> "Custom Mobility Flow"
        }
        return "$theme (${targetMinutes}m)"
    }
}
