@file:Suppress("UnsafeOptInUsageError", "SyntheticAccessor")

package local.oss.chronicle.data.sources.plex

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Properties
import local.oss.chronicle.features.player.ChronicleMediaStructureProbe

private val MP4_CONTAINERS = setOf("mp4", "m4a", "m4b")

/** Stable, non-secret identity and revision information for one remote media resource. */
internal data class FrontRegionCacheIdentity(
    val accountId: String,
    val serverId: String,
    val libraryId: String,
    val trackId: String,
    val mediaItemId: String,
    val resourceKey: String,
    val resourceSize: Long,
    val resourceUpdatedAt: Long,
    val durationMs: Long,
    val container: String,
) {
    fun isSufficientlyStrong(): Boolean =
        accountId.isNotBlank() &&
            serverId.isNotBlank() &&
            libraryId.isNotBlank() &&
            trackId.isNotBlank() &&
            mediaItemId.isNotBlank() &&
            resourceKey.isNotBlank() &&
            resourceSize > 0L &&
            durationMs > 0L

    fun isMp4Candidate(): Boolean = container.lowercase() in MP4_CONTAINERS

    fun fingerprint(): String = sha256(canonicalRevision())

    fun logicalFingerprint(): String =
        sha256(
            listOf(accountId, serverId, libraryId, trackId, mediaItemId, resourceKey)
                .joinToString("\u001f"),
        )

    private fun canonicalRevision(): String =
        listOf(
            accountId,
            serverId,
            libraryId,
            trackId,
            mediaItemId,
            resourceKey,
            resourceSize,
            resourceUpdatedAt,
            durationMs,
            container.lowercase(),
        ).joinToString("\u001f")
}

internal data class FrontRegionCacheEntry(
    val file: File,
    val fingerprint: String,
    val logicalFingerprint: String,
    val boundaryBytes: Long,
    val resourceSize: Long,
    val resourceUpdatedAt: Long,
    val durationMs: Long,
    val container: String,
    val lastAccessEpochMs: Long,
)

internal enum class FrontRegionCacheLookupResult {
    HIT,
    MISS,
    STALE,
    CORRUPT,
    BYPASS,
}

internal data class FrontRegionCacheLookup(
    val result: FrontRegionCacheLookupResult,
    val entry: FrontRegionCacheEntry? = null,
)

/**
 * Disposable app-private store for bounded MP4 front regions.
 *
 * The store has no Room table and never shares a path with downloaded media. Metadata contains
 * only hashes and numeric revision fields; authenticated URLs and credentials are never written.
 */
internal class FrontRegionCacheStore(
    private val root: File,
    private val maxEntryBytes: Long = MAX_ENTRY_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    internal val entryLimitBytes: Long get() = maxEntryBytes

    private val lock = Any()
    private val activeWriters = mutableSetOf<String>()

    init {
        synchronized(lock) {
            root.mkdirs()
            root.listFiles { file -> file.name.endsWith(TEMP_SUFFIX) }?.forEach(File::delete)
            evictLocked()
        }
    }

    fun lookup(identity: FrontRegionCacheIdentity): FrontRegionCacheLookup {
        if (!identity.isSufficientlyStrong()) {
            return FrontRegionCacheLookup(FrontRegionCacheLookupResult.BYPASS)
        }
        synchronized(lock) {
            val fingerprint = identity.fingerprint()
            val metadataFile = metadataFile(fingerprint)
            if (metadataFile.exists()) {
                val entry = readEntryLocked(metadataFile, identity)
                if (entry != null) {
                    touchLocked(entry)
                    return FrontRegionCacheLookup(FrontRegionCacheLookupResult.HIT, entry)
                }
                deleteEntryFilesLocked(fingerprint)
                return FrontRegionCacheLookup(FrontRegionCacheLookupResult.CORRUPT)
            }

            val stale = findEntriesLocked(identity.logicalFingerprint())
            stale.forEach { deleteEntryFilesLocked(it.fingerprint) }
            return FrontRegionCacheLookup(
                if (stale.isNotEmpty()) FrontRegionCacheLookupResult.STALE
                else FrontRegionCacheLookupResult.MISS,
            )
        }
    }

    /**
     * Reads a validated entry without touching LRU state or invalidating anything. This is only
     * used to explain a non-zero Media3 request that is outside the cache's byte-zero eligibility.
     */
    fun peek(identity: FrontRegionCacheIdentity): FrontRegionCacheEntry? {
        if (!identity.isSufficientlyStrong()) return null
        synchronized(lock) {
            return readEntryLocked(metadataFile(identity.fingerprint()), identity)
        }
    }

    fun beginPopulation(identity: FrontRegionCacheIdentity): Population? {
        if (!identity.isSufficientlyStrong()) return null
        synchronized(lock) {
            val key = identity.fingerprint()
            if (!activeWriters.add(key)) return null
            root.mkdirs()
            return Population(this, identity, tempFile(key))
        }
    }

    internal class Population internal constructor(
        private val store: FrontRegionCacheStore,
        val identity: FrontRegionCacheIdentity,
        val tempFile: File,
    ) {
        private var output: FileOutputStream? = null
        private var bytesWritten = 0L
        private var finished = false

        fun write(data: ByteArray, offset: Int, length: Int) {
            if (finished || length <= 0) return
            val remaining = (store.maxEntryBytes - bytesWritten).coerceAtLeast(0L)
            val count = minOf(length.toLong(), remaining).toInt()
            if (count <= 0) return
            if (output == null) {
                tempFile.parentFile?.mkdirs()
                output = FileOutputStream(tempFile)
            }
            output!!.write(data, offset, count)
            bytesWritten += count
        }

        fun truncate(length: Long) {
            if (finished || length < 0L || length > bytesWritten) return
            output?.flush()
            output?.close()
            output = null
            RandomAccessFile(tempFile, "rw").use { file -> file.setLength(length) }
            bytesWritten = length
        }

        fun commit(boundaryBytes: Long): Boolean {
            if (finished || boundaryBytes <= 0L || boundaryBytes > bytesWritten ||
                boundaryBytes > store.maxEntryBytes
            ) {
                return false
            }
            finished = true
            output?.flush()
            output?.fd?.sync()
            output?.close()
            output = null
            return store.commit(this, boundaryBytes)
        }

        fun abort() {
            if (finished) return
            finished = true
            runCatching { output?.close() }
            output = null
            store.abort(this)
        }
    }

    private fun commit(population: Population, boundaryBytes: Long): Boolean = synchronized(lock) {
        val key = population.identity.fingerprint()
        try {
            if (population.tempFile.length() != boundaryBytes) {
                RandomAccessFile(population.tempFile, "rw").use { file -> file.setLength(boundaryBytes) }
            }
            atomicReplace(population.tempFile, dataFile(key))
            val properties = Properties().apply {
                setProperty("version", VERSION.toString())
                setProperty("fingerprint", key)
                setProperty("logicalFingerprint", population.identity.logicalFingerprint())
                setProperty("boundaryBytes", boundaryBytes.toString())
                setProperty("resourceSize", population.identity.resourceSize.toString())
                setProperty("resourceUpdatedAt", population.identity.resourceUpdatedAt.toString())
                setProperty("durationMs", population.identity.durationMs.toString())
                setProperty("container", population.identity.container.lowercase())
                setProperty("lastAccessEpochMs", System.currentTimeMillis().toString())
            }
            val metadataTemp = metadataTempFile(key)
            FileOutputStream(metadataTemp).use { stream ->
                properties.store(stream, null)
                stream.fd.sync()
            }
            atomicReplace(metadataTemp, metadataFile(key))
            activeWriters.remove(key)
            evictLocked()
            true
        } catch (_: IOException) {
            deleteEntryFilesLocked(key)
            activeWriters.remove(key)
            false
        }
    }

    private fun abort(population: Population) = synchronized(lock) {
        population.tempFile.delete()
        activeWriters.remove(population.identity.fingerprint())
    }

    private fun readEntryLocked(
        metadataFile: File,
        identity: FrontRegionCacheIdentity,
    ): FrontRegionCacheEntry? = runCatching {
        val properties = Properties()
        FileInputStream(metadataFile).use(properties::load)
        val fingerprint = properties.getProperty("fingerprint") ?: return null
        val logicalFingerprint = properties.getProperty("logicalFingerprint") ?: return null
        val boundary = properties.getProperty("boundaryBytes")?.toLongOrNull() ?: return null
        val resourceSize = properties.getProperty("resourceSize")?.toLongOrNull() ?: return null
        val resourceUpdatedAt = properties.getProperty("resourceUpdatedAt")?.toLongOrNull() ?: return null
        val durationMs = properties.getProperty("durationMs")?.toLongOrNull() ?: return null
        val lastAccess = properties.getProperty("lastAccessEpochMs")?.toLongOrNull() ?: return null
        val container = properties.getProperty("container") ?: return null
        val file = dataFile(fingerprint)
        if (properties.getProperty("version")?.toIntOrNull() != VERSION ||
            fingerprint != identity.fingerprint() ||
            logicalFingerprint != identity.logicalFingerprint() ||
            resourceSize != identity.resourceSize ||
            (identity.resourceUpdatedAt > 0L && resourceUpdatedAt != identity.resourceUpdatedAt) ||
            durationMs != identity.durationMs ||
            container != identity.container.lowercase() ||
            boundary <= 0L || boundary > maxEntryBytes || boundary > resourceSize ||
            !file.isFile || file.length() != boundary
        ) {
            return null
        }
        FrontRegionCacheEntry(
            file = file,
            fingerprint = fingerprint,
            logicalFingerprint = logicalFingerprint,
            boundaryBytes = boundary,
            resourceSize = resourceSize,
            resourceUpdatedAt = resourceUpdatedAt,
            durationMs = durationMs,
            container = container,
            lastAccessEpochMs = lastAccess,
        )
    }.getOrNull()

    private fun findEntriesLocked(logicalFingerprint: String): List<FrontRegionCacheEntry> =
        root.listFiles { file -> file.name.endsWith(METADATA_SUFFIX) }
            ?.mapNotNull { readEntryWithoutIdentityLocked(it, logicalFingerprint) }
            ?: emptyList()

    private fun readEntryWithoutIdentityLocked(
        metadataFile: File,
        logicalFingerprint: String,
    ): FrontRegionCacheEntry? = runCatching {
        val properties = Properties()
        FileInputStream(metadataFile).use(properties::load)
        if (properties.getProperty("logicalFingerprint") != logicalFingerprint) return null
        val fingerprint = properties.getProperty("fingerprint") ?: return null
        val boundary = properties.getProperty("boundaryBytes")?.toLongOrNull() ?: return null
        val file = dataFile(fingerprint)
        if (!file.isFile || file.length() != boundary) return null
        FrontRegionCacheEntry(
            file = file,
            fingerprint = fingerprint,
            logicalFingerprint = logicalFingerprint,
            boundaryBytes = boundary,
            resourceSize = properties.getProperty("resourceSize")?.toLongOrNull() ?: return null,
            resourceUpdatedAt = properties.getProperty("resourceUpdatedAt")?.toLongOrNull() ?: return null,
            durationMs = properties.getProperty("durationMs")?.toLongOrNull() ?: return null,
            container = properties.getProperty("container") ?: return null,
            lastAccessEpochMs = properties.getProperty("lastAccessEpochMs")?.toLongOrNull() ?: 0L,
        )
    }.getOrNull()

    private fun touchLocked(entry: FrontRegionCacheEntry) {
        val metadata = metadataFile(entry.fingerprint)
        if (!metadata.isFile) return
        val properties = Properties()
        runCatching {
            FileInputStream(metadata).use(properties::load)
            properties.setProperty("lastAccessEpochMs", System.currentTimeMillis().toString())
            val temp = metadataTempFile(entry.fingerprint)
            FileOutputStream(temp).use { stream ->
                properties.store(stream, null)
                stream.fd.sync()
            }
            atomicReplace(temp, metadata)
        }
    }

    private fun evictLocked() {
        val allEntries =
            root.listFiles { file -> file.name.endsWith(METADATA_SUFFIX) }
                ?.mapNotNull { metadata -> readAnyEntryLocked(metadata) }
                ?.sortedBy { it.lastAccessEpochMs }
                ?.toMutableList()
                ?: mutableListOf()
        var total = allEntries.sumOf { it.file.length() }
        while (allEntries.size > maxEntries || total > maxTotalBytes) {
            val oldest = allEntries.removeFirstOrNull() ?: break
            total -= oldest.file.length()
            deleteEntryFilesLocked(oldest.fingerprint)
        }
    }

    private fun readAnyEntryLocked(metadataFile: File): FrontRegionCacheEntry? = runCatching {
        val properties = Properties()
        FileInputStream(metadataFile).use(properties::load)
        val fingerprint = properties.getProperty("fingerprint") ?: return null
        val boundary = properties.getProperty("boundaryBytes")?.toLongOrNull() ?: return null
        val file = dataFile(fingerprint)
        if (!file.isFile || file.length() != boundary) return null
        FrontRegionCacheEntry(
            file = file,
            fingerprint = fingerprint,
            logicalFingerprint = properties.getProperty("logicalFingerprint") ?: return null,
            boundaryBytes = boundary,
            resourceSize = properties.getProperty("resourceSize")?.toLongOrNull() ?: return null,
            resourceUpdatedAt = properties.getProperty("resourceUpdatedAt")?.toLongOrNull() ?: return null,
            durationMs = properties.getProperty("durationMs")?.toLongOrNull() ?: return null,
            container = properties.getProperty("container") ?: return null,
            lastAccessEpochMs = properties.getProperty("lastAccessEpochMs")?.toLongOrNull() ?: 0L,
        )
    }.getOrNull()

    private fun deleteEntryFilesLocked(fingerprint: String) {
        dataFile(fingerprint).delete()
        metadataFile(fingerprint).delete()
        metadataTempFile(fingerprint).delete()
        tempFile(fingerprint).delete()
    }

    private fun dataFile(fingerprint: String) = File(root, "$fingerprint$DATA_SUFFIX")

    private fun metadataFile(fingerprint: String) = File(root, "$fingerprint$METADATA_SUFFIX")

    private fun metadataTempFile(fingerprint: String) = File(root, "$fingerprint$METADATA_TEMP_SUFFIX")

    private fun tempFile(fingerprint: String) = File(root, "$fingerprint$TEMP_SUFFIX")

    private fun atomicReplace(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    companion object {
        const val MAX_ENTRY_BYTES = 8L * 1024L * 1024L
        const val MAX_TOTAL_BYTES = 32L * 1024L * 1024L
        const val MAX_ENTRIES = 8
        private const val VERSION = 1
        private const val DATA_SUFFIX = ".front"
        private const val METADATA_SUFFIX = ".meta"
        private const val METADATA_TEMP_SUFFIX = ".meta.tmp"
        private const val TEMP_SUFFIX = ".tmp"

        fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
    }
}

/**
 * DataSource wrapper that serves only the validated byte-zero front region from app-private cache.
 * Requests that begin inside a validated prefix read the overlapping cached bytes first, then
 * continue from upstream at the structural boundary. Finite requests remain bounded by their
 * original logical end; unbounded requests remain open until the actual upstream EOF.
 */
internal class FrontRegionCacheDataSource(
    private val upstream: HttpDataSource,
    private val cacheStore: FrontRegionCacheStore,
    private val identityProvider: (DataSpec) -> FrontRegionCacheIdentity?,
    private val diagnostics: (String, String?) -> Unit = { _, _ -> },
) : HttpDataSource {
    private var dataSpec: DataSpec? = null
    private var identity: FrontRegionCacheIdentity? = null
    private var cachedEntry: FrontRegionCacheEntry? = null
    private var cachedFile: RandomAccessFile? = null
    private var population: FrontRegionCacheStore.Population? = null
    private var probe: ChronicleMediaStructureProbe? = null
    private var probeFailureReported = false
    private var populationBoundary: Long? = null
    private var populationSawMoov = false
    private var populationBytes = 0L
    private var currentPosition = 0L
    private var remaining = C.LENGTH_UNSET.toLong()
    private var requestEndPosition: Long? = null
    private var cacheBoundaryTransitionReported = false
    private var upstreamOpened = false
    private var openResponseCode = 200
    private var openHeaders: Map<String, List<String>> = emptyMap()
    private val transferListeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners += transferListener
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        identity = identityProvider(dataSpec)
        currentPosition = dataSpec.position
        remaining = dataSpec.length
        cacheBoundaryTransitionReported = false
        requestEndPosition =
            dataSpec.length
                .takeIf { it != C.LENGTH_UNSET.toLong() && it >= 0L }
                ?.let { safeAdd(dataSpec.position, it) ?: Long.MAX_VALUE }

        val identityIsCacheCandidate =
            identity?.isSufficientlyStrong() == true && identity?.isMp4Candidate() == true
        val peekedEntry =
            identity
                ?.takeIf { identityIsCacheCandidate }
                ?.let(cacheStore::peek)
        val cacheEligible =
            identityIsCacheCandidate &&
                (dataSpec.position == 0L || peekedEntry?.let { dataSpec.position < it.boundaryBytes } == true)
        if (!cacheEligible) {
            val insideCachedPrefix =
                peekedEntry?.let { dataSpec.position >= 0L && dataSpec.position < it.boundaryBytes }
            diagnostics(
                "FRONT_CACHE_LOOKUP",
                "result=BYPASS reason=" +
                    when {
                        !identityIsCacheCandidate && identity?.isSufficientlyStrong() != true -> "ambiguous_identity"
                        !identityIsCacheCandidate -> "non_iso_bmff_candidate"
                        peekedEntry == null -> "no_valid_cache"
                        else -> "at_or_beyond_cached_prefix"
                    } +
                    if (dataSpec.position != 0L) {
                        " position=${dataSpec.position} " +
                            "insideCachedPrefix=${insideCachedPrefix ?: "unknown"} " +
                            "cachedLength=${peekedEntry?.boundaryBytes ?: "unknown"}"
                    } else {
                        ""
                    },
            )
            diagnostics("REMOTE_FRONT_REGION_SOURCE", "source=NETWORK")
            return openUpstream(dataSpec)
        }

        val cacheIdentity = requireNotNull(identity)
        val lookup = cacheStore.lookup(cacheIdentity)
        diagnostics("FRONT_CACHE_LOOKUP", "result=${lookup.result}")
        if (lookup.result == FrontRegionCacheLookupResult.STALE ||
            lookup.result == FrontRegionCacheLookupResult.CORRUPT
        ) {
            diagnostics("FRONT_CACHE_INVALIDATED", "reason=${lookup.result}")
        }
        val entry = lookup.entry
        if (lookup.result == FrontRegionCacheLookupResult.HIT && entry != null) {
            cachedEntry = entry
            cachedFile = RandomAccessFile(entry.file, "r")
            openResponseCode = 200
            openHeaders = emptyMap()
            diagnostics("REMOTE_FRONT_REGION_SOURCE", "source=CACHE")
            val available = (entry.resourceSize - dataSpec.position).coerceAtLeast(0L)
            val availableCachedBytes = (entry.boundaryBytes - dataSpec.position).coerceAtLeast(0L)
            if (dataSpec.position > 0L) {
                diagnostics(
                    "FRONT_CACHE_NONZERO_HIT",
                    "position=${dataSpec.position} cachedLength=${entry.boundaryBytes} " +
                        "availableCachedBytes=$availableCachedBytes " +
                        "servedLength=${if (dataSpec.length == C.LENGTH_UNSET.toLong()) availableCachedBytes else dataSpec.length.coerceAtMost(available)} " +
                        "requestedLength=${dataSpec.length}",
                )
            }
            return if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length.coerceAtMost(available)
        }

        diagnostics("REMOTE_FRONT_REGION_SOURCE", "source=NETWORK")
        // Only a byte-zero request can safely populate the prefix. A non-zero
        // request that loses its cache entry between peek() and lookup() must
        // fail open to the exact upstream range, never capture it as offset 0.
        if (dataSpec.position != 0L) return openUpstream(dataSpec)
        population = cacheStore.beginPopulation(cacheIdentity)
        if (population != null) {
            diagnostics("FRONT_CACHE_POPULATION_START", null)
            probeFailureReported = false
            probe = ChronicleMediaStructureProbe(
                diagnostics = { _, _ -> },
                onAtom = { atom ->
                    if (atom.depth != 0) return@ChronicleMediaStructureProbe
                    when (atom.type) {
                        "moov" -> populationSawMoov = true
                        "mdat" -> {
                            if (!populationSawMoov) {
                                abortPopulation("moov_not_before_mdat")
                            } else {
                                populationBoundary = atom.startOffset + atom.headerSize
                                if (populationBoundary!! > cacheStore.entryLimitBytes) {
                                    abortPopulation("front_region_exceeds_bound")
                                }
                            }
                        }
                    }
                },
            )
        }
        return openUpstream(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val entry = cachedEntry
        if (entry != null && currentPosition < entry.boundaryBytes) {
            val requestLimit = requestEndPosition ?: Long.MAX_VALUE
            val count = minOf(
                length.toLong(),
                entry.boundaryBytes - currentPosition,
                requestLimit - currentPosition,
            ).coerceAtLeast(0L).toInt()
            if (count > 0) {
                cachedFile!!.seek(currentPosition)
                val read = cachedFile!!.read(buffer, offset, count)
                if (read > 0) {
                    currentPosition = safeAdd(currentPosition, read.toLong()) ?: Long.MAX_VALUE
                    if (remaining != C.LENGTH_UNSET.toLong()) remaining = (remaining - read).coerceAtLeast(0L)
                    diagnostics("FRONT_CACHE_READ", "position=${currentPosition - read} bytes=$read")
                    return read
                }
            }
        }

        if (requestEndPosition != null && currentPosition >= requestEndPosition!!) {
            return C.RESULT_END_OF_INPUT
        }

        if (!upstreamOpened) {
            val spec = requireNotNull(dataSpec)
            val upstreamSpec =
                if (entry != null && currentPosition >= entry.boundaryBytes) {
                    spec.buildUpon()
                        .setPosition(currentPosition)
                        .setLength(
                            remaining.takeIf { it != C.LENGTH_UNSET.toLong() }
                                ?: C.LENGTH_UNSET.toLong(),
                        ).build()
                } else {
                    spec
                }
            if (entry != null && currentPosition >= entry.boundaryBytes && !cacheBoundaryTransitionReported) {
                cacheBoundaryTransitionReported = true
                diagnostics(
                    "FRONT_CACHE_TO_REMOTE",
                    "position=${entry.boundaryBytes} remaining=" +
                        if (remaining == C.LENGTH_UNSET.toLong()) "UNBOUNDED" else remaining,
                )
            }
            openUpstream(upstreamSpec)
        }
        return try {
            val read = upstream.read(buffer, offset, length)
            if (read == C.RESULT_END_OF_INPUT) {
                diagnostics(
                    "FRONT_CACHE_UPSTREAM_EOF",
                    "position=$currentPosition remaining=" +
                        if (remaining == C.LENGTH_UNSET.toLong()) "UNBOUNDED" else remaining,
                )
            } else if (read > 0) {
                currentPosition = safeAdd(currentPosition, read.toLong()) ?: Long.MAX_VALUE
                if (remaining != C.LENGTH_UNSET.toLong()) remaining = (remaining - read).coerceAtLeast(0L)
                capture(buffer, offset, read)
            }
            read
        } catch (error: IOException) {
            abortPopulation("upstream_read_failed")
            throw error
        }
    }

    override fun getUri(): Uri? = if (upstreamOpened) upstream.uri else dataSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (upstreamOpened) upstream.responseHeaders else openHeaders

    override fun getResponseCode(): Int = if (upstreamOpened) upstream.responseCode else openResponseCode

    override fun setRequestProperty(name: String, value: String) = upstream.setRequestProperty(name, value)

    override fun clearRequestProperty(name: String) = upstream.clearRequestProperty(name)

    override fun clearAllRequestProperties() = upstream.clearAllRequestProperties()

    override fun close() {
        cachedFile?.close()
        cachedFile = null
        if (population != null) {
            if (populationBoundary != null && populationBytes >= populationBoundary!!) {
                val boundary = populationBoundary!!
                population!!.truncate(boundary)
                if (population!!.commit(boundary)) {
                    diagnostics(
                        "FRONT_CACHE_POPULATION_COMPLETE",
                        "bytes=$boundary boundaryReason=first_mdat_after_moov",
                    )
                } else {
                    diagnostics("FRONT_CACHE_POPULATION_ABORTED", "reason=commit_failed")
                }
            } else {
                abortPopulation("closed_before_boundary")
            }
            population = null
        }
        if (upstreamOpened) upstream.close()
        upstreamOpened = false
        cachedEntry = null
        cacheBoundaryTransitionReported = false
        probe = null
    }

    private fun openUpstream(spec: DataSpec): Long {
        if (!upstreamOpened) {
            val length = upstream.open(spec)
            upstreamOpened = true
            openResponseCode = upstream.responseCode
            openHeaders = upstream.responseHeaders
            diagnostics(
                "FRONT_CACHE_UPSTREAM",
                "position=${spec.position} reason=${if (cachedEntry != null) "cache_boundary" else "cache_miss"}",
            )
            return length
        }
        return C.LENGTH_UNSET.toLong()
    }

    private fun capture(buffer: ByteArray, offset: Int, length: Int) {
        val activePopulation = population ?: return
        if (populationBoundary == null && populationBytes + length > cacheStore.entryLimitBytes) {
            activePopulation.write(buffer, offset, length)
            populationBytes += length
            abortPopulation("front_region_exceeds_bound")
            return
        }
        val bufferPosition = populationBytes
        activePopulation.write(buffer, offset, length)
        populationBytes += length
        try {
            probe?.accept(buffer, offset, length, bufferPosition = bufferPosition)
        } catch (error: Throwable) {
            // Cache population is speculative. A diagnostic failure must discard only that
            // population and leave the bytes already read from upstream untouched.
            if (!probeFailureReported) {
                probeFailureReported = true
                runCatching {
                    diagnostics(
                        "MEDIA_STRUCTURE_DIAGNOSTIC_FAILED",
                        "error=${error.javaClass.simpleName.take(80)} disabled=true",
                    )
                }
            }
            runCatching { abortPopulation("structure_probe_failed") }
        }
        val boundary = populationBoundary
        if (boundary != null && populationBytes >= boundary) {
            activePopulation.truncate(boundary)
            if (activePopulation.commit(boundary)) {
                diagnostics(
                    "FRONT_CACHE_POPULATION_COMPLETE",
                    "bytes=$boundary boundaryReason=first_mdat_after_moov",
                )
                population = null
                probe = null
            } else {
                abortPopulation("commit_failed")
            }
        }
    }

    private fun abortPopulation(reason: String) {
        population?.abort()
        population = null
        probe = null
        diagnostics("FRONT_CACHE_POPULATION_ABORTED", "reason=$reason")
    }

    private fun safeAdd(left: Long, right: Long): Long? =
        if (left < 0L || right < 0L || left > Long.MAX_VALUE - right) null else left + right
}

private fun sha256(value: String): String = FrontRegionCacheStore.sha256(value)
