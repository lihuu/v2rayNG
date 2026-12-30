package com.v2ray.ang.core

/** App-owned compile-time boundary. Only the legacy build implements this with gomobile. */
internal interface LegacyCoreController {
    val isRunning: Boolean
    fun startLoop(config: String, tunFd: Int)
    fun stopLoop()
    fun measureDelay(url: String): Long
    fun queryAllOutboundTrafficStats(): String
    fun registerProcessFinder(finder: LegacyProcessFinder)
}

internal interface LegacyCoreCallback {
    fun startup(): Long
    fun shutdown(): Long
    fun onEmitStatus(status: Long, message: String?): Long
}

internal fun interface LegacyProcessFinder {
    fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long
}

/** Do not mark nodes invalid when a build has no full-protocol delay tester. */
internal fun supportsNodeDelayTest(legacyAvailable: Boolean, onlyTcp: Boolean): Boolean = legacyAvailable || onlyTcp
