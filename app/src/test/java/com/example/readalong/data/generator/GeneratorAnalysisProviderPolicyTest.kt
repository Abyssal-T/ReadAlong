package com.example.readalong.data.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneratorAnalysisProviderPolicyTest {
    @Test fun localOnlyNeverFallsBackToCloud() {
        val plan = GeneratorAnalysisProviderPolicy.plan(
            GeneratorAnalysisMode.LOCAL_ONLY,
            GeneratorAnalysisAvailability(localReady = false, cloudReady = true, cloudPermitted = true),
            allowCloudFallback = true,
        )
        assertFalse(plan.canStart)
        assertTrue(plan.primary.isEmpty())
        assertTrue(plan.verification.isEmpty())
    }

    @Test fun localFirstRequiresExplicitCloudFallbackPermission() {
        val availability = GeneratorAnalysisAvailability(localReady = false, cloudReady = true, cloudPermitted = true)
        val blocked = GeneratorAnalysisProviderPolicy.plan(GeneratorAnalysisMode.LOCAL_FIRST, availability)
        assertFalse(blocked.canStart)
        val allowed = GeneratorAnalysisProviderPolicy.plan(
            GeneratorAnalysisMode.LOCAL_FIRST,
            GeneratorAnalysisAvailability(localReady = true, cloudReady = true, cloudPermitted = true),
            allowCloudFallback = true,
        )
        assertEquals(listOf(GeneratorAnalysisProvider.LOCAL), allowed.primary)
        assertTrue(allowed.verification.isEmpty())
        assertEquals(listOf(GeneratorAnalysisProvider.CLOUD), allowed.fallback)
        val unavailableLocal = GeneratorAnalysisProviderPolicy.plan(
            GeneratorAnalysisMode.LOCAL_FIRST,
            availability,
            allowCloudFallback = true,
        )
        assertEquals(listOf(GeneratorAnalysisProvider.CLOUD), unavailableLocal.primary)
    }

    @Test fun cloudFirstCanRequestLocalVerification() {
        val plan = GeneratorAnalysisProviderPolicy.plan(
            GeneratorAnalysisMode.CLOUD_FIRST,
            GeneratorAnalysisAvailability(localReady = true, cloudReady = true, cloudPermitted = true),
        )
        assertEquals(listOf(GeneratorAnalysisProvider.CLOUD), plan.primary)
        assertEquals(listOf(GeneratorAnalysisProvider.LOCAL), plan.verification)
    }

    @Test fun cloudFirstUsesLocalWhenCloudIsNotPermitted() {
        val plan = GeneratorAnalysisProviderPolicy.plan(
            GeneratorAnalysisMode.CLOUD_FIRST,
            GeneratorAnalysisAvailability(localReady = true, cloudReady = true, cloudPermitted = false),
        )
        assertEquals(listOf(GeneratorAnalysisProvider.LOCAL), plan.primary)
    }

    @Test fun hybridRequiresBothProviders() {
        val plan = GeneratorAnalysisProviderPolicy.plan(
            GeneratorAnalysisMode.HYBRID,
            GeneratorAnalysisAvailability(localReady = true, cloudReady = false, cloudPermitted = false),
        )
        assertFalse(plan.canStart)
        assertTrue(plan.blockedReason!!.contains("both providers"))
    }
}
