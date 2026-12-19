package build.amphora.sdk.internal.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The server answered, but not with the file. Not retried. */
internal class HttpStatusException(val status: Int) : IOException("HTTP $status")

/**
 * Resumable HTTP download into a `.part` file. Enforces strict written-byte
 * ceilings and HTTP 206 `Content-Range` validation so a misbehaving server can
 * never corrupt a resumed file or fill storage past the pinned [size].
 */
internal class Downloader(
    private val userAgent: String,
    private val io: CoroutineContext,
    private val attempts: Int = 5,
) {
    /**
     * Downloads [url] to [dest] (which must not be read until this returns),
     * reporting cumulative bytes. Returns when [dest] has exactly [size] bytes.
     */
    suspend fun download(url: String, dest: File, size: Long, onProgress: (done: Long) -> Unit) {
        require(size >= 0L) { "expected non-negative size, got $size" }
        dest.parentFile?.mkdirs()
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (dest.length() > size) dest.delete()
            if (dest.length() == size) return
            try {
                withContext(io) { fetch(url, dest, size, onProgress) }
                if (dest.length() == size) return
                throw IOException("connection closed at ${dest.length()} of $size bytes")
            } catch (e: HttpStatusException) {
                val retryable = e.status == 408 || e.status == 429 || e.status in 500..599
                if (!retryable) throw e
                currentCoroutineContext().ensureActive()
                attempt++
                if (attempt >= attempts) throw e
                delay(1000L shl (attempt - 1))
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                attempt++
                if (attempt >= attempts) throw e
                delay(1000L shl (attempt - 1))
            }
        }
    }

    private suspend fun fetch(url: String, dest: File, size: Long, onProgress: (Long) -> Unit) {
        val offset = dest.length()
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            CoreRuntimeBridge.withImmediateCancelHook(onCancel = { runCatching { conn.disconnect() } }) {
                conn.connectTimeout = 20_000
                conn.readTimeout = 30_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", userAgent)
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
                val status = conn.responseCode
                val contentLength = conn.contentLengthLong
                val append =
                    when (status) {
                        HttpURLConnection.HTTP_PARTIAL -> {
                            if (offset <= 0L) {
                                dest.delete()
                                throw IOException("unexpected HTTP 206 without Range request")
                            }
                            val cr = conn.getHeaderField("Content-Range")
                            if (!isValidContentRange(cr, offset, size)) {
                                dest.delete()
                                throw IOException("invalid HTTP 206 Content-Range: ${cr ?: "<missing>"}")
                            }
                            if (contentLength >= 0L && contentLength > size - offset) {
                                dest.delete()
                                throw IOException(
                                    "HTTP 206 Content-Length $contentLength exceeds remaining ${size - offset}",
                                )
                            }
                            true
                        }
                        HttpURLConnection.HTTP_OK -> {
                            if (contentLength >= 0L && contentLength != size) {
                                dest.delete()
                                throw IOException(
                                    "HTTP 200 Content-Length $contentLength does not match expected $size",
                                )
                            }
                            false
                        }
                        416 -> {
                            if (size > 0 && offset != size) dest.delete()
                            return@withImmediateCancelHook
                        }
                        else -> throw HttpStatusException(status)
                    }
                if (!append) dest.delete()
                conn.inputStream.use { input -> copy(input, dest, append, size, onProgress) }
            }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun copy(input: InputStream, dest: File, append: Boolean, size: Long, onProgress: (Long) -> Unit) {
        val context = currentCoroutineContext()
        var exceeded = false
        try {
            FileOutputStream(dest, append).use { out ->
                var done = if (append) dest.length() else 0L
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    context.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (done + n > size) {
                        exceeded = true
                        throw IOException("server sent more than $size bytes")
                    }
                    out.write(buffer, 0, n)
                    done += n
                    onProgress(done)
                }
                out.fd.sync()
            }
        } finally {
            if (exceeded) dest.delete()
        }
    }

    internal companion object {
        private val CONTENT_RANGE_REGEX = Regex("""^bytes (\d+)-(\d+)/(\d+|\*)$""")

        internal fun isValidContentRange(header: String?, expectedStart: Long, expectedTotal: Long): Boolean {
            if (header.isNullOrBlank()) return false
            val match = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return false
            val start = match.groupValues[1].toLongOrNull() ?: return false
            val end = match.groupValues[2].toLongOrNull() ?: return false
            val totalStr = match.groupValues[3]
            if (start != expectedStart || end < start || end >= expectedTotal) return false
            if (totalStr != "*") {
                val total = totalStr.toLongOrNull() ?: return false
                if (total != expectedTotal) return false
            }
            return true
        }
    }
}
