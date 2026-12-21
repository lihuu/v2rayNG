package com.v2ray.ang.core

import com.v2ray.ang.AngApplication
import com.v2ray.ang.directcore.GeoSiteCatalog
import java.io.File
import java.util.Locale

internal data class DirectCoreGeoSiteRef(
    val token: String,
    val category: String,
    val version: String,
    val rawSha256: String,
    val bodySha256: String,
    val rules: Int,
)

internal data class DirectCoreRuleSetFile(
    val id: String,
    val path: String,
    val sha256: String,
)

internal sealed interface DirectCoreGeoSiteResolveResult {
    data class Success(
        val refs: List<DirectCoreGeoSiteRef>,
        val files: List<DirectCoreRuleSetFile>,
    ) : DirectCoreGeoSiteResolveResult

    data class Failure(val message: String) : DirectCoreGeoSiteResolveResult
}

internal interface DirectCoreGeoSiteProvider {
    fun resolve(
        references: List<String>,
        pinned: List<DirectCoreGeoSiteRef>,
    ): DirectCoreGeoSiteResolveResult
}

internal data class DirectCoreGeoSiteStatus(
    val currentVersion: String? = null,
    val currentSha256: String? = null,
    val currentSavedAtMillis: Long? = null,
    val previousVersion: String? = null,
    val previousSha256: String? = null,
    val error: String? = null,
)

internal sealed interface DirectCoreGeoSiteUpdateResult {
    data class Success(val status: DirectCoreGeoSiteStatus) : DirectCoreGeoSiteUpdateResult
    data class Failure(val message: String, val status: DirectCoreGeoSiteStatus) : DirectCoreGeoSiteUpdateResult
}

/**
 * Extracts GEOSITE rule references from independent rule text without acting as a
 * second route parser. Malformed lines are left for Go preflight to reject.
 */
internal object DirectCoreGeoSiteReferenceExtractor {
    private val tokenPattern = Regex(
        "[A-Za-z0-9][A-Za-z0-9!_-]{0,127}(@[A-Za-z0-9!_-]{1,64})*"
    )

    fun extract(ruleText: String): List<String> {
        val refs = linkedSetOf<String>()
        for (raw in ruleText.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";") ||
                line.startsWith("//") || (line.startsWith("[") && line.endsWith("]"))
            ) {
                continue
            }
            val fields = line.split(',')
            if (fields.size < 3 || !fields[0].trim().equals("GEOSITE", ignoreCase = true)) {
                continue
            }
            val token = fields[1].trim()
            if (token.isEmpty() || !tokenPattern.matches(token)) continue
            refs.add(token.lowercase(Locale.ROOT))
        }
        return refs.toList()
    }
}

/**
 * Independent file-backed GeoSite cache/materialization service. It uses the
 * official Loyalsoldier/v2ray-rules-dat geosite.dat + .sha256sum source through
 * GeoSiteCatalog and stores only referenced categories as immutable rule files.
 */
internal class DirectCoreGeoSiteService(
    private val baseDir: File,
    private val bundledData: (() -> ByteArray)? = null,
) : DirectCoreGeoSiteProvider {
    private val datStore: GeoSiteCatalog.DatFileStore
        get() = GeoSiteCatalog.DatFileStore(baseDir.toPath().resolve("dat"))
    private val materializedDir: File
        get() = baseDir.resolve("materialized")

    fun status(): DirectCoreGeoSiteStatus {
        return try {
            statusOf(GeoSiteCatalog.loadDatState(datStore))
        } catch (_: Exception) {
            DirectCoreGeoSiteStatus(error = "geosite data cache corrupt")
        }
    }

    override fun resolve(
        references: List<String>,
        pinned: List<DirectCoreGeoSiteRef>,
    ): DirectCoreGeoSiteResolveResult {
        if (references.isEmpty()) {
            return DirectCoreGeoSiteResolveResult.Success(emptyList(), emptyList())
        }
        val pinnedByToken = pinned.associateBy { it.token.lowercase(Locale.ROOT) }
        var cachedState: GeoSiteCatalog.DatState? = null
        var cachedDat: GeoSiteCatalog.GeoSiteDat? = null
        var bundledSha: String? = null
        val refs = mutableListOf<DirectCoreGeoSiteRef>()
        val files = mutableListOf<DirectCoreRuleSetFile>()
        for (rawToken in references) {
            val token = rawToken.lowercase(Locale.ROOT)
            val pinnedRef = pinnedByToken[token]
            if (pinnedRef != null) {
                val path = try {
                    GeoSiteCatalog.verifyMaterializedRuleSet(
                        materializedDir.toPath(), pinnedRef.bodySha256
                    )
                } catch (_: Exception) {
                    return DirectCoreGeoSiteResolveResult.Failure(
                        "direct-core: materialized geosite rule set missing or corrupt"
                    )
                }
                refs.add(pinnedRef.copy(token = token))
                files.add(
                    DirectCoreRuleSetFile(
                        id = "geosite:$token",
                        path = path.toString(),
                        sha256 = pinnedRef.bodySha256,
                    )
                )
                continue
            }
            if (cachedDat == null) {
                cachedState = try {
                    GeoSiteCatalog.loadDatState(datStore)
                } catch (_: Exception) {
                    return DirectCoreGeoSiteResolveResult.Failure(
                        "direct-core: geosite data cache corrupt"
                    )
                }
                cachedDat = try {
                    GeoSiteCatalog.loadCurrentDat(cachedState, datStore)
                } catch (e: Exception) {
                    if (cachedState?.current() != null || bundledData == null) {
                        return DirectCoreGeoSiteResolveResult.Failure(
                            if (cachedState?.current() == null) "direct-core: geosite data not downloaded; update in the rule screen first"
                            else "direct-core: geosite data cache corrupt"
                        )
                    }
                    try {
                        val bytes = bundledData.invoke()
                        bundledSha = GeoSiteCatalog.sha256Hex(bytes)
                        GeoSiteCatalog.GeoSiteDat.parse(bytes)
                    } catch (_: Exception) {
                        return DirectCoreGeoSiteResolveResult.Failure("direct-core: embedded geosite data invalid")
                    }
                }
            }
            val extracted = try {
                cachedDat!!.extract(token)
            } catch (e: Exception) {
                val detail = e.message ?: "reference failed"
                return DirectCoreGeoSiteResolveResult.Failure("direct-core: $detail")
            }
            val bodyDigest = try {
                GeoSiteCatalog.sha256Hex(extracted.body)
            } catch (_: Exception) {
                return DirectCoreGeoSiteResolveResult.Failure(
                    "direct-core: geosite rule set digest failed"
                )
            }
            val path = try {
                GeoSiteCatalog.materializeRuleSet(materializedDir.toPath(), extracted.body)
            } catch (_: Exception) {
                return DirectCoreGeoSiteResolveResult.Failure(
                    "direct-core: geosite rule set materialization failed"
                )
            }
            val entry = cachedState?.current()
            val digest = entry?.rawSha256 ?: bundledSha
                ?: return DirectCoreGeoSiteResolveResult.Failure("direct-core: geosite data cache missing")
            val ref = DirectCoreGeoSiteRef(
                token = token,
                category = extracted.originalCategory,
                version = entry?.version ?: "bundled-${digest.take(12)}",
                rawSha256 = digest,
                bodySha256 = bodyDigest,
                rules = extracted.rules,
            )
            refs.add(ref)
            files.add(
                DirectCoreRuleSetFile(
                    id = "geosite:$token",
                    path = path.toString(),
                    sha256 = bodyDigest,
                )
            )
        }
        return DirectCoreGeoSiteResolveResult.Success(refs.toList(), files.toList())
    }

    fun update(currentRuleText: String): DirectCoreGeoSiteUpdateResult {
        return try {
            val store = datStore
            val state = GeoSiteCatalog.loadDatState(store)
            val refs = DirectCoreGeoSiteReferenceExtractor.extract(currentRuleText)
            val next = GeoSiteCatalog.refreshDat(
                GeoSiteCatalog.officialDatSource(),
                state,
                store,
                GeoSiteCatalog.DatValidator { dat ->
                    for (token in refs) {
                        dat.extract(token)
                    }
                },
                System.currentTimeMillis(),
            )
            DirectCoreGeoSiteUpdateResult.Success(statusOf(next))
        } catch (e: Exception) {
            val detail = e.message ?: "geosite update failed"
            DirectCoreGeoSiteUpdateResult.Failure(
                "geosite update failed: $detail",
                status(),
            )
        }
    }

    fun rollback(): DirectCoreGeoSiteUpdateResult {
        return try {
            val store = datStore
            val state = GeoSiteCatalog.loadDatState(store)
            val next = GeoSiteCatalog.rollbackDat(state, store)
            DirectCoreGeoSiteUpdateResult.Success(statusOf(next))
        } catch (e: Exception) {
            val detail = e.message ?: "geosite rollback unavailable"
            DirectCoreGeoSiteUpdateResult.Failure(
                "geosite rollback failed: $detail",
                status(),
            )
        }
    }

    private fun statusOf(state: GeoSiteCatalog.DatState): DirectCoreGeoSiteStatus {
        val current = state.current()
        val previous = state.previous()
        return DirectCoreGeoSiteStatus(
            currentVersion = current?.version,
            currentSha256 = current?.rawSha256,
            currentSavedAtMillis = current?.savedAtMillis,
            previousVersion = previous?.version,
            previousSha256 = previous?.rawSha256,
            error = null,
        )
    }
}

internal object AndroidDirectCoreGeoSiteProvider : DirectCoreGeoSiteProvider {
    private fun service(): DirectCoreGeoSiteService =
        DirectCoreGeoSiteService(AngApplication.application.filesDir.resolve("direct-core/geosite")) {
            AngApplication.application.assets.open("geosite.dat").use { it.readBytes() }
        }

    override fun resolve(
        references: List<String>,
        pinned: List<DirectCoreGeoSiteRef>,
    ): DirectCoreGeoSiteResolveResult = service().resolve(references, pinned)

    fun status(): DirectCoreGeoSiteStatus = service().status()

    fun update(currentRuleText: String): DirectCoreGeoSiteUpdateResult =
        service().update(currentRuleText)

    fun rollback(): DirectCoreGeoSiteUpdateResult = service().rollback()
}
