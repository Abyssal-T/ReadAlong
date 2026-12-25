package com.example.readalong.data.generator

/** Provider execution order. TTS providers are deliberately not part of this text-analysis policy. */
enum class GeneratorAnalysisMode {
    CLOUD_FIRST,
    LOCAL_FIRST,
    HYBRID,
    LOCAL_ONLY,
    CLOUD_ONLY,
}

enum class GeneratorAnalysisProvider {
    LOCAL,
    CLOUD,
}

data class GeneratorAnalysisAvailability(
    val localReady: Boolean,
    val cloudReady: Boolean,
    /** Cloud use is permitted by the user's explicit privacy/fallback choice. */
    val cloudPermitted: Boolean,
)

data class GeneratorAnalysisPlan(
    val primary: List<GeneratorAnalysisProvider>,
    val verification: List<GeneratorAnalysisProvider>,
    val blockedReason: String? = null,
    /** Providers invoked only if the primary provider fails. */
    val fallback: List<GeneratorAnalysisProvider> = emptyList(),
) {
    val canStart: Boolean get() = blockedReason == null && primary.isNotEmpty()
}

/**
 * Makes privacy and fallback rules deterministic and testable.
 * In particular, LOCAL_ONLY can never return a cloud provider, even as fallback.
 */
object GeneratorAnalysisProviderPolicy {
    fun plan(
        mode: GeneratorAnalysisMode,
        availability: GeneratorAnalysisAvailability,
        allowCloudFallback: Boolean = false,
    ): GeneratorAnalysisPlan = when (mode) {
        GeneratorAnalysisMode.LOCAL_ONLY -> if (availability.localReady) {
            GeneratorAnalysisPlan(listOf(GeneratorAnalysisProvider.LOCAL), emptyList())
        } else GeneratorAnalysisPlan(emptyList(), emptyList(), "Install and verify a local analysis model. Local-only mode never uploads book text.")
        GeneratorAnalysisMode.CLOUD_ONLY -> if (availability.cloudReady && availability.cloudPermitted) {
            GeneratorAnalysisPlan(listOf(GeneratorAnalysisProvider.CLOUD), emptyList())
        } else GeneratorAnalysisPlan(emptyList(), emptyList(), "Cloud analysis is unavailable or cloud use has not been permitted.")
        GeneratorAnalysisMode.CLOUD_FIRST -> when {
            availability.cloudReady && availability.cloudPermitted -> GeneratorAnalysisPlan(
                listOf(GeneratorAnalysisProvider.CLOUD),
                if (availability.localReady) listOf(GeneratorAnalysisProvider.LOCAL) else emptyList(),
            )
            availability.localReady -> GeneratorAnalysisPlan(listOf(GeneratorAnalysisProvider.LOCAL), emptyList())
            else -> GeneratorAnalysisPlan(emptyList(), emptyList(), "No permitted analysis provider is ready.")
        }
        GeneratorAnalysisMode.LOCAL_FIRST -> when {
            availability.localReady -> GeneratorAnalysisPlan(
                listOf(GeneratorAnalysisProvider.LOCAL),
                emptyList(),
                fallback = if (availability.cloudReady && availability.cloudPermitted && allowCloudFallback) listOf(GeneratorAnalysisProvider.CLOUD) else emptyList(),
            )
            availability.cloudReady && availability.cloudPermitted && allowCloudFallback ->
                GeneratorAnalysisPlan(listOf(GeneratorAnalysisProvider.CLOUD), emptyList())
            else -> GeneratorAnalysisPlan(emptyList(), emptyList(), "Local analysis is unavailable. Cloud fallback is disabled or not permitted.")
        }
        GeneratorAnalysisMode.HYBRID -> {
            val providers = buildList {
                if (availability.cloudReady && availability.cloudPermitted) add(GeneratorAnalysisProvider.CLOUD)
                if (availability.localReady) add(GeneratorAnalysisProvider.LOCAL)
            }
            if (providers.size == 2) GeneratorAnalysisPlan(providers, emptyList())
            else if (providers.size == 1) GeneratorAnalysisPlan(providers, emptyList(), "Hybrid mode requires both providers; the available provider may be run only after changing the mode.")
            else GeneratorAnalysisPlan(emptyList(), emptyList(), "Neither analysis provider is ready and permitted.")
        }
    }
}
