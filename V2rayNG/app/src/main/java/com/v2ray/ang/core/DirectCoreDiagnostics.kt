package com.v2ray.ang.core

/**
 * Formats privacy-safe aggregate direct-core diagnostics for the standalone debug package.
 *
 * The native snapshot is expected to contain only lowercase key=decimal tokens. Anything else
 * is rejected so addresses, domains, profile names, credentials, or payloads can never be logged
 * even if a future native change violates the contract.
 */
internal object DirectCoreDiagnostics {
    const val TAG = "DirectCoreDiag"
    const val MAX_SNAPSHOT_LENGTH = 4096

    private val TOKEN = Regex("^[a-z][a-z0-9_]*=[0-9]{1,20}$")
    private val PHASES = setOf("start", "periodic", "stop")

    fun sanitizeSnapshot(raw: String): String? {
        if (raw.isEmpty() || raw.length > MAX_SNAPSHOT_LENGTH) return null
        val tokens = raw.trim().split(Regex("\\s+"))
        if (tokens.isEmpty()) return null
        val seen = HashSet<String>(tokens.size)
        val output = ArrayList<String>(tokens.size)
        for (token in tokens) {
            if (!TOKEN.matches(token)) return null
            val key = token.substringBefore('=')
            if (!seen.add(key)) return null
            output.add(token)
        }
        return output.joinToString(" ")
    }

    fun formatLogLine(phase: String, raw: String): String? {
        if (phase !in PHASES) return null
        val snapshot = sanitizeSnapshot(raw) ?: return null
        return "phase=$phase $snapshot"
    }
}
