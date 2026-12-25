package com.example.readalong.data.generator

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GeneratorLocalAnalysisNativeSmokeTest {
    @Test
    fun llamaJniLibraryLoadsAndReportsRuntimeInformation() {
        assumeTrue(Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" })
        NativeLlamaRuntime.ensureLoaded()
        val info = NativeLlamaRuntime.nativeRuntimeInfo()
        assertTrue("llama.cpp should report its compiled CPU backend", info.isNotBlank())
    }
}
