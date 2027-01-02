package dev.remotegpt.app.data

import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Separate from FileProvider shares/camera captures. All disk operations run on IO. */
internal class RemoteImageCache(
    private val directory: File,
    private val maxBytes: Long = 100L * 1024 * 1024,
    private val maxFiles: Int = 64,
) {
    private val mutex = Mutex()
    private val inFlight = mutableMapOf<String, CompletableDeferred<File>>()
    private val clearGeneration = AtomicLong(0)
    private val hostGenerations = ConcurrentHashMap<String, AtomicLong>()

    private fun hostGeneration(host: String): Long = hostGenerations[host]?.get() ?: 0L

    data class Entry(val file: File, val retained: Set<String>)

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun hostDirectory(host: String): File = File(directory, "h-${sha256(host).take(24)}")

    private fun entryFile(key: String, host: String?): File {
        val parent = if (host.isNullOrBlank()) directory else hostDirectory(host)
        return File(parent, sha256(key))
    }

    suspend fun get(
        key: String,
        protected: () -> String?,
        host: String? = null,
        download: suspend (OutputStream) -> Unit,
    ): Entry = withContext(Dispatchers.IO) {
        val generation = clearGeneration.get()
        val hostGen = host?.takeIf { it.isNotBlank() }?.let(::hostGeneration) ?: 0L
        val file = entryFile(key, host)
        // Fast path + in-flight deduplication under a short-lived lock; never hold mutex during SFTP I/O.
        var owner = false
        var waiter: CompletableDeferred<File>? = null
        val cached: Entry? = mutex.withLock {
            val parent = file.parentFile ?: directory
            if (!parent.isDirectory && !parent.mkdirs()) throw java.io.IOException("Cannot create image cache")
            if (file.exists()) {
                file.setLastModified(System.currentTimeMillis())
                Entry(file, prune(setOfNotNull(protected(), file.absolutePath)))
            } else {
                val existing = inFlight[key]
                if (existing != null) {
                    waiter = existing
                } else {
                    val created = CompletableDeferred<File>()
                    inFlight[key] = created
                    waiter = created
                    owner = true
                }
                null
            }
        }
        if (cached != null) return@withContext cached

        if (!owner) {
            val completed = waiter!!.await()
            return@withContext mutex.withLock {
                if (completed.exists()) completed.setLastModified(System.currentTimeMillis())
                Entry(completed, prune(setOfNotNull(protected(), completed.absolutePath)))
            }
        }

        val temporary = File(file.parentFile ?: directory, "${file.name}.${UUID.randomUUID()}.part")
        try {
            temporary.outputStream().use { download(it) }
            ensureActive()
            val entry = mutex.withLock {
                if (clearGeneration.get() != generation ||
                    (host != null && host.isNotBlank() && hostGeneration(host) != hostGen)) {
                    throw java.io.IOException("Image cache was cleared while downloading")
                }
                val parent = file.parentFile ?: directory
                if (!parent.isDirectory && !parent.mkdirs()) throw java.io.IOException("Cannot create image cache")
                if (!temporary.renameTo(file)) {
                    if (!file.exists()) throw java.io.IOException("Cannot store image preview")
                }
                file.setLastModified(System.currentTimeMillis())
                Entry(file, prune(setOfNotNull(protected(), file.absolutePath)))
            }
            waiter!!.complete(entry.file)
            entry
        } catch (e: Throwable) {
            waiter!!.completeExceptionally(e)
            throw e
        } finally {
            temporary.delete()
            withContext(NonCancellable) {
                mutex.withLock {
                    if (inFlight[key] === waiter) inFlight.remove(key)
                }
            }
        }
    }

    suspend fun clearHost(host: String) = withContext(Dispatchers.IO) {
        if (host.isNotBlank()) {
            hostGenerations.computeIfAbsent(host) { AtomicLong(0) }.incrementAndGet()
        }
        mutex.withLock {
            val dir = hostDirectory(host)
            if (dir.isDirectory) {
                dir.walkBottomUp().forEach { it.delete() }
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        clearGeneration.incrementAndGet()
        mutex.withLock {
            if (directory.isDirectory) {
                directory.walkBottomUp().forEach { entry ->
                    if (entry != directory && !entry.delete() && entry.exists()) {
                        throw java.io.IOException("Cannot clear image cache")
                    }
                }
            }
            Unit
        }
    }

    private fun prune(protected: Set<String>): Set<String> {
        if (!directory.isDirectory) return emptySet()
        val files = directory.walkTopDown().filter { it.isFile }.sortedBy { it.lastModified() }.toMutableList()
        var bytes = files.sumOf { it.length() }
        var remainingCached = files.count { !it.name.endsWith(".part") }
        val iterator = files.iterator()
        while (iterator.hasNext()) {
            val file = iterator.next()
            if (file.absolutePath in protected) continue
            if (file.name.endsWith(".part")) {
                // Only prune stale .part files (>5 min old) so concurrent downloads outside the lock are never deleted.
                if (System.currentTimeMillis() - file.lastModified() > 5 * 60_000L) {
                    val length = file.length()
                    if (file.delete()) { iterator.remove(); bytes -= length }
                }
                continue
            }
            if (remainingCached > maxFiles || bytes > maxBytes) {
                val length = file.length()
                if (file.delete()) { iterator.remove(); bytes -= length; remainingCached-- }
            }
        }
        return files.filterNot { it.name.endsWith(".part") }.mapTo(mutableSetOf()) { it.absolutePath }
    }
}
