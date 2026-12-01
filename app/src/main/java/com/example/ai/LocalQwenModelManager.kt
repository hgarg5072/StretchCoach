package com.example.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.StatFs
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

sealed class LocalQwenState {
    data object NotDownloaded : LocalQwenState()
    data class Downloading(
        val progressPct: Int,
        val downloadedMb: Int,
        val totalMb: Int
    ) : LocalQwenState()
    data class Ready(
        val sizeMb: Int,
        val activeBackend: String = "LiteRT-LM"
    ) : LocalQwenState()
    data class Error(val message: String) : LocalQwenState()
}

/**
 * Manages background download, local storage, and LiteRT-LM inference for the ungated
 * Qwen2.5-1.5B-Instruct (.litertlm, INT8, 4096 context) model — inspired by Google AI Edge Gallery.
 * Adds ~0 MB of model weights to the APK; downloads on-demand into app-internal storage with resume.
 */
object LocalQwenModelManager {

    private const val TAG = "LocalQwenModelManager"
    private const val PREFS_NAME = "ai_offline_model_prefs"
    private const val KEY_AUTO_STARTED = "qwen_auto_download_started"
    private const val KEY_USER_OPTED_OUT = "qwen_user_opted_out"
    private const val MIN_FREE_STORAGE_BYTES = 3_000_000_000L // Require >= 3 GB free before auto-downloading
    const val MODEL_DISPLAY_NAME = "Qwen 2.5 1.5B"
    const val MODEL_FILE_NAME = "qwen2.5-1.5b-instruct-q8-ekv4096.litertlm"
    const val MODEL_PART_FILE_NAME = "$MODEL_FILE_NAME.part"
    const val MODEL_URL =
        "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"
    private const val EXPECTED_MIN_BYTES = 1_400_000_000L // ~1.52 GB expected

    private fun isUnmeteredWifi(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    private fun hasEnoughStorage(context: Context): Boolean = runCatching {
        val stat = StatFs(context.filesDir.absolutePath)
        stat.availableBytes >= MIN_FREE_STORAGE_BYTES
    }.getOrDefault(false)

    private fun isPixelTensorDevice(): Boolean {
        val combined = "${Build.MANUFACTURER} ${Build.MODEL} ${Build.HARDWARE} ${Build.BOARD}".lowercase()
        return "pixel" in combined || "tensor" in combined || "zuma" in combined || "laguna" in combined || "santafe" in combined
    }

    /**
     * Automatically downloads Qwen 2.5 1.5B in the background on first app open when:
     * - The device does not already have AICore Gemini Nano AVAILABLE (e.g. Samsung / non-AICore phones),
     * - The device is on unmetered Wi-Fi with >= 3 GB free storage,
     * - And the user has not manually cancelled or deleted the model.
     */
    fun maybeAutoDownloadOnFirstOpen(context: Context, hasAiCoreNano: Boolean) {
        val appContext = context.applicationContext
        if (isModelReady(appContext)) {
            refreshState(appContext)
            return
        }
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_USER_OPTED_OUT, false)) return
        if (prefs.getBoolean(KEY_AUTO_STARTED, false)) return
        if (hasAiCoreNano) {
            Log.i(TAG, "Skipping auto-download: device already has OS-managed AICore Gemini Nano on TPU/NPU")
            return
        }
        if (!isUnmeteredWifi(appContext) || !hasEnoughStorage(appContext)) {
            Log.i(TAG, "Deferring first-open Qwen auto-download until unmetered Wi-Fi and >=3GB free storage")
            return
        }
        prefs.edit().putBoolean(KEY_AUTO_STARTED, true).apply()
        Log.i(TAG, "First-open background download started for Qwen 2.5 1.5B (unmetered Wi-Fi)")
        startBackgroundDownload(appContext)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineMutex = Mutex()

    @Volatile
    private var downloadJob: Job? = null

    @Volatile
    private var cachedEngine: Engine? = null

    @Volatile
    private var cachedBackendName: String = "LiteRT-LM GPU"

    private val _state = MutableStateFlow<LocalQwenState>(LocalQwenState.NotDownloaded)
    val state: StateFlow<LocalQwenState> = _state.asStateFlow()

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun modelsDir(context: Context): File = File(context.filesDir, "ai_models").apply { mkdirs() }

    fun getModelFile(context: Context): File = File(modelsDir(context), MODEL_FILE_NAME)

    private fun getPartFile(context: Context): File = File(modelsDir(context), MODEL_PART_FILE_NAME)

    fun refreshState(context: Context): LocalQwenState {
        if (downloadJob?.isActive == true) return _state.value
        val file = getModelFile(context)
        val newState = if (file.exists() && file.length() >= EXPECTED_MIN_BYTES) {
            LocalQwenState.Ready(
                sizeMb = (file.length() / (1024L * 1024L)).toInt(),
                activeBackend = cachedBackendName
            )
        } else {
            LocalQwenState.NotDownloaded
        }
        _state.value = newState
        return newState
    }

    fun isModelReady(context: Context): Boolean {
        val file = getModelFile(context)
        return file.exists() && file.length() >= EXPECTED_MIN_BYTES
    }

    /**
     * Starts a resumable background download of Qwen 2.5 1.5B (.litertlm) from Hugging Face (no login).
     */
    fun startBackgroundDownload(context: Context) {
        if (downloadJob?.isActive == true) return
        if (isModelReady(context)) {
            refreshState(context)
            return
        }
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_USER_OPTED_OUT, false).apply()
        downloadJob = scope.launch {
            val partFile = getPartFile(appContext)
            val finalFile = getModelFile(appContext)
            try {
                var existingBytes = if (partFile.exists()) partFile.length() else 0L
                val reqBuilder = Request.Builder().url(MODEL_URL)
                if (existingBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                }

                _state.value = LocalQwenState.Downloading(
                    progressPct = 0,
                    downloadedMb = (existingBytes / (1024L * 1024L)).toInt(),
                    totalMb = 1524
                )

                httpClient.newCall(reqBuilder.build()).execute().use { response ->
                    val isPartial = response.code == 206
                    if (!response.isSuccessful && !isPartial) {
                        // If server rejected range, restart fresh
                        if (response.code == 416 && partFile.exists()) {
                            partFile.delete()
                            existingBytes = 0L
                        }
                        throw IllegalStateException("Download failed (HTTP ${response.code})")
                    }

                    val body = response.body ?: throw IllegalStateException("Empty download response")
                    val contentLen = body.contentLength()
                    val totalBytes = if (isPartial && contentLen > 0L) {
                        existingBytes + contentLen
                    } else if (contentLen > 0L) {
                        existingBytes = 0L
                        contentLen
                    } else {
                        1_597_922_856L
                    }

                    val append = isPartial && existingBytes > 0L
                    var downloaded = if (append) existingBytes else 0L
                    var lastEmitMs = 0L

                    FileOutputStream(partFile, append).use { fos ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (isActive) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                fos.write(buffer, 0, read)
                                downloaded += read

                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs >= 350L || downloaded >= totalBytes) {
                                    lastEmitMs = now
                                    val pct = ((downloaded * 100L) / totalBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 99)
                                    _state.value = LocalQwenState.Downloading(
                                        progressPct = pct,
                                        downloadedMb = (downloaded / (1024L * 1024L)).toInt(),
                                        totalMb = (totalBytes / (1024L * 1024L)).toInt().coerceAtLeast(1)
                                    )
                                }
                            }
                        }
                    }

                    if (!isActive) {
                        _state.value = LocalQwenState.NotDownloaded
                        return@launch
                    }

                    if (partFile.length() < EXPECTED_MIN_BYTES) {
                        throw IllegalStateException("Incomplete model download (${partFile.length() / (1024 * 1024)} MB)")
                    }

                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }

                    val finalMb = (finalFile.length() / (1024L * 1024L)).toInt()
                    Log.i(TAG, "Qwen 2.5 1.5B downloaded successfully (${finalMb} MB)")
                    _state.value = LocalQwenState.Ready(sizeMb = finalMb, activeBackend = cachedBackendName)
                }
            } catch (ce: CancellationException) {
                Log.i(TAG, "Qwen 2.5 1.5B download cancelled by user")
                _state.value = LocalQwenState.NotDownloaded
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Qwen 2.5 1.5B download error: ${t.message}", t)
                _state.value = LocalQwenState.Error(t.message ?: "Download interrupted. Tap to resume.")
            }
        }
    }

    fun cancelDownload(context: Context? = null) {
        downloadJob?.cancel()
        downloadJob = null
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(KEY_USER_OPTED_OUT, true)?.apply()
        if (_state.value is LocalQwenState.Downloading) {
            _state.value = LocalQwenState.NotDownloaded
        }
    }

    suspend fun deleteModel(context: Context) = withContext(Dispatchers.IO) {
        cancelDownload(context)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_USER_OPTED_OUT, true).apply()
        engineMutex.withLock {
            runCatching { cachedEngine?.close() }
            cachedEngine = null
        }
        runCatching { getModelFile(context).delete() }
        runCatching { getPartFile(context).delete() }
        _state.value = LocalQwenState.NotDownloaded
        Log.i(TAG, "Deleted local Qwen 2.5 1.5B model")
    }

    private suspend fun getOrCreateEngine(context: Context): Pair<Engine, String> = engineMutex.withLock {
        cachedEngine?.let { existing ->
            if (existing.isInitialized()) return@withLock existing to cachedBackendName
        }
        val modelFile = getModelFile(context)
        if (!modelFile.exists() || modelFile.length() < EXPECTED_MIN_BYTES) {
            throw IllegalStateException("Qwen 2.5 1.5B model is not downloaded yet.")
        }

        val cacheDir = File(context.cacheDir, "litertlm_cache").apply { mkdirs() }.absolutePath
        val nativeLibDir = context.applicationInfo.nativeLibraryDir

        // Hardware-first acceleration cascade: NPU / Tensor TPU -> GPU -> CPU
        val backendCandidates: List<Pair<Backend, String>> = buildList {
            if (isPixelTensorDevice()) {
                add(Backend.GOOGLE_TENSOR() to "LiteRT-LM Tensor TPU")
            }
            add(Backend.NPU(nativeLibDir) to "LiteRT-LM NPU")
            add(Backend.GPU() to "LiteRT-LM GPU")
            add(Backend.CPU() to "LiteRT-LM CPU")
        }

        var initialized: Pair<Engine, String>? = null
        var lastError: Throwable? = null
        for ((backend, backendLabel) in backendCandidates) {
            val attempt = runCatching {
                val config = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = backend,
                    maxNumTokens = 4096,
                    cacheDir = cacheDir
                )
                val engine = Engine(config)
                engine.initialize()
                engine to backendLabel
            }
            if (attempt.isSuccess) {
                initialized = attempt.getOrThrow()
                break
            } else {
                lastError = attempt.exceptionOrNull()
                Log.i(TAG, "LiteRT-LM backend $backendLabel unavailable (${lastError?.message}); trying next fallback")
            }
        }

        val (engine, label) = initialized
            ?: throw IllegalStateException("Failed to initialize LiteRT-LM on NPU/GPU/CPU: ${lastError?.message}", lastError)

        cachedEngine = engine
        cachedBackendName = label
        if (_state.value is LocalQwenState.Ready) {
            _state.value = (_state.value as LocalQwenState.Ready).copy(activeBackend = label)
        }
        Log.i(TAG, "Initialized Qwen 2.5 1.5B on $label")
        engine to label
    }

    /**
     * Streams a response from the locally downloaded Qwen 2.5 1.5B (.litertlm) model.
     * Returns Pair(fullText, backendLabel).
     */
    suspend fun generateStream(
        context: Context,
        prompt: String,
        onTextChunk: (String) -> Unit
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val (engine, backendLabel) = getOrCreateEngine(context)
        val conversationConfig = ConversationConfig(
            samplerConfig = SamplerConfig(
                topK = 40,
                topP = 0.9,
                temperature = 0.35
            )
        )
        val sb = StringBuilder()
        engine.createConversation(conversationConfig).use { conversation ->
            conversation.sendMessageAsync(prompt).collect { message ->
                val chunk = message.toString()
                if (chunk.isNotEmpty()) {
                    sb.append(chunk)
                    onTextChunk(sb.toString())
                }
            }
        }
        sb.toString() to backendLabel
    }
}
