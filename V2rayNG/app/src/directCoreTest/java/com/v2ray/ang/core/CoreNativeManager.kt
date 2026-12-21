package com.v2ray.ang.core

import android.content.Context

/** Standalone direct-core build: no Xray JNI or Java binding is on the classpath. */
object CoreNativeManager {
    const val supportsLegacyRuntime = false

    // Subscription fetching and TCP socket checks are Android features, not legacy JNI.
    fun initCoreEnv(context: Context?) = Unit
    fun reconcileBrowserDialer(dialerAddr: String) = Unit
    fun getLibVersion(): String = "Direct Core (Go)"
    fun measureOutboundDelay(config: String, testUrl: String): Long = -1L
    fun fetchTlsCertSha256(request: String): String? = null
    fun fetchQuicCertSha256(request: String): String? = null

    // If a legacy lifecycle path ever escapes the independent-mode gate, fail closed.
    internal fun newCoreController(handler: LegacyCoreCallback): LegacyCoreController =
        error("Legacy Xray runtime is not included in this build")
}
