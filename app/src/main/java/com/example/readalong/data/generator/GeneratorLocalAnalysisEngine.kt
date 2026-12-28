package com.example.readalong.data.generator

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first

/** JNI bridge to the pinned llama.cpp Android runtime. */
internal object NativeLlamaRuntime {
    @Volatile private var loaded = false

    @Synchronized
    fun ensureLoaded() {
        if (!loaded) {
            System.loadLibrary("readalong_llama_jni")
            loaded = true
        }
    }

    external fun nativeRuntimeInfo(): String
    external fun nativeLoad(modelPath: String, contextTokens: Int, threads: Int, gpuLayers: Int): Long
    external fun nativeGenerate(handle: Long, systemPrompt: String, userPrompt: String, maxTokens: Int): String
    external fun nativeRelease(handle: Long)
}

/**
 * Single-context, single-request local inference. A mutex prevents overlapping generation from
 * exhausting the phone's memory or corrupting the llama KV cache.
 */
class GeneratorLocalAnalysisEngine(
    private val modelStore: GeneratorAnalysisModelStore,
    private val preferences: com.example.readalong.data.preferences.AppPreferencesStore,
) {
    private val mutex = Mutex()
    private var handle: Long = 0L
    private var loadedThreads: Int = -1
    private var loadedGpuLayers: Int = Int.MIN_VALUE
    @Volatile var onModelProgress: ((GeneratorAnalysisModelProgress) -> Unit)? = null

    suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            NativeLlamaRuntime.ensureLoaded()
            modelStore.memoryStatus(reserveBytes()).ready
        }.getOrDefault(false)
    }

    suspend fun runtimeInfo(): String = withContext(Dispatchers.IO) {
        NativeLlamaRuntime.ensureLoaded()
        NativeLlamaRuntime.nativeRuntimeInfo()
    }

    suspend fun load(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock { loadLocked() }
    }

    suspend fun generate(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 1_200,
    ): String = withContext(Dispatchers.IO) {
        require(systemPrompt.length <= 8_000) { "Local system prompt is too large." }
        require(userPrompt.length <= 16_000) { "Local chapter excerpt is too large. Analyze a smaller text chunk." }
        require(maxTokens in 1..2_048) { "Local generation token limit is outside the safe range." }
        mutex.withLock {
            check(loadLocked()) { "Local Qwen3 model could not be loaded." }
            NativeLlamaRuntime.nativeGenerate(handle, systemPrompt, userPrompt, maxTokens)
                .also { output ->
                    require(output.isNotBlank()) { "The local model returned an empty response." }
                    require(output.length <= 128 * 1024) { "Local analysis output exceeded the response size limit." }
                }
        }
    }

    suspend fun unload() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (handle != 0L) {
                NativeLlamaRuntime.nativeRelease(handle)
                handle = 0L
                loadedThreads = -1
                loadedGpuLayers = Int.MIN_VALUE
            }
        }
    }

    private suspend fun loadLocked(): Boolean {
        val memory = modelStore.memoryStatus(reserveBytes())
        check(memory.ready) { memory.message }
        if (!modelStore.status().verified) {
            modelStore.download { progress -> onModelProgress?.invoke(progress) }
        }
        val prefs = preferences.preferences.first()
        val configuredThreads = prefs.generatorCpuThreads
        val threads = if (configuredThreads == 0) Runtime.getRuntime().availableProcessors().coerceIn(2, 6) else configuredThreads.coerceIn(1, 8)
        NativeLlamaRuntime.ensureLoaded()
        val runtimeInfo = NativeLlamaRuntime.nativeRuntimeInfo()
        val vulkanAvailable = runtimeInfo.contains("Vulkan", ignoreCase = true)
        val requestedGpuLayers = when (prefs.generatorGpuMode) {
            "CPU" -> 0
            "GPU" -> -1
            else -> if (vulkanAvailable) -1 else 0
        }
        if (handle != 0L && loadedThreads == threads && loadedGpuLayers == requestedGpuLayers) return true
        if (handle != 0L) {
            NativeLlamaRuntime.nativeRelease(handle)
            handle = 0L
            loadedThreads = -1
            loadedGpuLayers = Int.MIN_VALUE
        }
        val model = modelStore.modelFile()
        val gpuAttempt = runCatching {
            NativeLlamaRuntime.nativeLoad(model.absolutePath, CONTEXT_TOKENS, threads, requestedGpuLayers)
        }.getOrNull() ?: 0L
        val actualGpuLayers = if (gpuAttempt != 0L || requestedGpuLayers == 0) requestedGpuLayers else 0
        handle = if (gpuAttempt != 0L) gpuAttempt else if (requestedGpuLayers != 0) {
            NativeLlamaRuntime.nativeLoad(model.absolutePath, CONTEXT_TOKENS, threads, 0)
        } else 0L
        loadedThreads = if (handle != 0L) threads else -1
        loadedGpuLayers = if (handle != 0L) actualGpuLayers else Int.MIN_VALUE
        return handle != 0L
    }

    private suspend fun reserveBytes(): Long = preferences.preferences.first().generatorRamReserveMb.toLong() * 1024L * 1024L

    companion object {
        const val CONTEXT_TOKENS = 4_096
        const val RUNTIME_COMMIT = "050ee92d04c2e1f639025786dea701c70e7d4204"
    }
}
