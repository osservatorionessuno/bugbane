package org.osservatorionessuno.cadb

import android.util.Log
import java.io.*
import java.nio.charset.StandardCharsets
import java.util.*
import java.util.concurrent.*
import org.osservatorionessuno.qf.AcquisitionLog
import org.osservatorionessuno.qf.AcquisitionCancelledException
import org.osservatorionessuno.qf.operation

class ShellTimeoutException(message: String) : IOException(message)

class ShellInactivityException(message: String, cause: Throwable? = null) : IOException(message, cause)

class AdbShell(
    private val manager: AdbConnectionManager,
    private val tag: String = "AdbShell",
    // Called with the bytes of each output chunk, and with 0 while the command is
    // silent; it may throw to abort the command (user cancel).
    private val progress: ((Long) -> Unit)? = null,
    // Generous defaults: full dumpsys/logcat dumps run for minutes, and a busy target can
    // stay quiet for a while (find over /proc, pm dump: 30-45 s seen over Wi-Fi).
    private val timeoutMs: Long = 5 * 60_000L,
    private val inactivityMs: Long = 90_000L
) : ShellExec {
    companion object {
        private const val RETRIES = 1
        private const val READ_BUFFER_SIZE = 1 shl 20
        // How long a silent read waits before probing the progress callback for a cancel.
        private val PROBE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1)

        /** The script actually sent to adbd for [command]; [marker] flags its end. */
        fun wrap(command: String, marker: String): String {
            // Always run inside a shell and print marker via printf (more reliable than echo).
            val script = "LC_ALL=C; exec 2>&1; { $command ; }; /system/bin/printf \"%s\\n\" \"$marker\""
            return "/system/bin/sh -c " + shSingleQuote(script)
        }

        /** Safely single-quote a script for sh -c. */
        private fun shSingleQuote(s: String): String {
            // ' -> '"'"'  (classic POSIX-safe quoting)
            val escaped = s.replace("'", "'\"'\"'")
            return "'$escaped'"
        }
    }

    @Deprecated("This method buffers and could use a lot of memory. Use execToStream or execForEachLine whenever possible")
    fun exec(command: String): String {
        val output = ByteArrayOutputStream()
        execInternal(command, output)
        return output.toString(StandardCharsets.UTF_8.name())
    }

    @Deprecated("This method write files on disk and should not be used. Use execToStream instead")
    fun execToFile(command: String, file: File) {
        val temp = File(file.parentFile, file.name + ".part").apply {
            parentFile?.mkdirs()
            delete()
        }
        FileOutputStream(temp).use { out -> execInternal(command, out) }
        if (file.exists()) file.delete()
        if (!temp.renameTo(file)) temp.copyTo(file, overwrite = true)
        temp.delete()
    }

    override fun execToStream(command: String, output: OutputStream) {
        execInternal(command, output)
    }

    override fun execForEachLine(command: String, onLine: (String) -> Unit) {
        LineDispatchOutputStream(onLine).use { output ->
            execInternal(command, output)
        }
    }

    /** Returns the first non-blank output line, trimmed ("" if none). Memory-bounded. */
    fun execFirstLine(command: String): String {
        var first: String? = null
        execForEachLine(command) { line ->
            if (first == null) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) first = trimmed
            }
        }
        return first ?: ""
    }

    private fun execInternal(command: String, sink: OutputStream) {
        val log = manager.commandLog
        val counted = CountingOutputStream(sink)
        log.operation("shell: $command", { "${counted.count} bytes of output" }) {
            execAttempts(command, counted, log)
        }
    }

    private fun execAttempts(command: String, sink: CountingOutputStream, log: AcquisitionLog?) {
        var lastErr: Throwable? = null
        repeat(RETRIES + 1) { attempt ->
            try {
                // Report the output of the attempt that succeeded.
                sink.count = 0
                val marker = "__QF__${UUID.randomUUID()}__EOX__"
                val wrapped = wrap(command, marker)
                Log.d(tag, "[exec] Running: $wrapped")

                val found = runWithStream("shell:$wrapped", sink, marker)
                if (!found) {
                    Log.w(tag, "[exec] Marker not seen; stream ended/idle before marker (accepting output)")
                    log?.warning("Output ended before the end marker of: $command; it may be incomplete")
                }
                return
            } catch (t: ShellTimeoutException) {
                // Timeouts are deterministic-slow, not flaky: retrying just doubles the stall.
                throw IOException("All attempts failed", t)
            } catch (t: ShellInactivityException) {
                throw IOException("All attempts failed", t)
            } catch (c: AcquisitionCancelledException) {
                // Thrown by the progress callback on user cancel: never retry.
                throw c
            } catch (t: Throwable) {
                Log.w(tag, "[exec] Attempt $attempt failed: ${t.message}")
                if (attempt < RETRIES) log?.warning("Attempt ${attempt + 1} of: $command failed (${t.message}), retrying; output is restreamed")
                lastErr = t
            }
        }
        throw IOException("All attempts failed", lastErr)
    }

    /**
     * Reads the stream, writes to [sink], returns true if marker matched.
     * Throws on hard timeout, inactivity, or unexpected IO.
     */
    private fun runWithStream(command: String, sink: OutputStream, marker: String): Boolean {
        val stream = manager.openStream(command)
        val input = stream.openInputStream()
        val executor = Executors.newSingleThreadExecutor { Thread(it, "ShellReader").apply { isDaemon = true } }

        val markerBytes = marker.toByteArray(StandardCharsets.UTF_8)
        // Hold back the last markerBytes.size - 1 bytes across reads so a marker
        // split between chunks is neither missed nor leaked into the sink.
        val keep = markerBytes.size - 1
        val work = ByteArray(READ_BUFFER_SIZE + keep)
        var carry = 0
        var markerMatched = false
        val startTime = System.nanoTime()

        try {
            while (true) {
                // Hard timeout always enforced
                if (System.nanoTime() - startTime > TimeUnit.MILLISECONDS.toNanos(timeoutMs)) {
                    throw ShellTimeoutException("Shell command timed out after ${timeoutMs}ms: $command")
                }

                val bytesRead = try {
                    readOnceWithTimeout(executor, input, work, carry, work.size - carry, inactivityMs)
                } catch (e: TimeoutException) {
                    throw ShellInactivityException(
                        "Shell command inactive for ${inactivityMs}ms: $command",
                        e,
                    )
                } catch (e: IOException) {
                    // Some devices close the stream abruptly when the process exits.
                    if (e.message?.contains("stream closed", ignoreCase = true) == true) {
                        Log.d(tag, "[exec] Stream closed by remote")
                        break
                    }
                    throw e
                }

                if (bytesRead == -1) {
                    Log.d(tag, "[exec] EOF")
                    break
                }

                val length = carry + bytesRead
                val markerAt = indexOf(work, length, markerBytes)
                if (markerAt >= 0) {
                    if (markerAt > 0) {
                        sink.write(work, 0, markerAt)
                        progress?.invoke(markerAt.toLong())
                    }
                    markerMatched = true
                    Log.d(tag, "[exec] Marker matched; command complete")
                    break
                }

                val flush = length - keep
                if (flush > 0) {
                    sink.write(work, 0, flush)
                    progress?.invoke(flush.toLong())
                    System.arraycopy(work, flush, work, 0, keep)
                    carry = keep
                } else {
                    carry = length
                }
            }

            // Stream ended without marker: the held-back tail is real output.
            if (!markerMatched && carry > 0) {
                sink.write(work, 0, carry)
                progress?.invoke(carry.toLong())
            }

            sink.flush()
            return markerMatched
        } finally {
            executor.shutdownNow()
            stream.close()
        }
    }

    private fun indexOf(haystack: ByteArray, length: Int, needle: ByteArray): Int {
        val first = needle[0]
        val max = length - needle.size
        var i = 0
        while (i <= max) {
            if (haystack[i] == first) {
                var j = 1
                while (j < needle.size && haystack[i + j] == needle[j]) j++
                if (j == needle.size) return i
            }
            i++
        }
        return -1
    }

    private fun readOnceWithTimeout(
        executor: ExecutorService,
        input: InputStream,
        buf: ByteArray,
        off: Int,
        len: Int,
        timeoutMs: Long
    ): Int {
        val f = executor.submit<Int> { input.read(buf, off, len) }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw TimeoutException()
                try {
                    return f.get(minOf(remaining, PROBE_INTERVAL_NANOS), TimeUnit.NANOSECONDS)
                } catch (e: TimeoutException) {
                    // Quiet command: give the callback a chance to abort on user cancel.
                    progress?.invoke(0L)
                }
            }
        } catch (e: TimeoutException) {
            f.cancel(true)
            throw e
        } catch (e: Exception) {
            f.cancel(true)
            val cause = e.cause
            if (cause is IOException) throw cause
            throw e
        }
    }

    private class CountingOutputStream(private val out: OutputStream) : OutputStream() {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
        override fun flush() = out.flush()
    }

    /** Buffers shell output and invokes [onLine] once per newline-delimited line. */
    private class LineDispatchOutputStream(
        private val onLine: (String) -> Unit,
    ) : OutputStream() {
        private val pending = ByteArrayOutputStream()

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(bytes: ByteArray, off: Int, len: Int) {
            var start = off
            val end = off + len
            while (start < end) {
                var newlineAt = start
                while (newlineAt < end && bytes[newlineAt] != '\n'.code.toByte()) {
                    newlineAt++
                }
                if (newlineAt == end) {
                    pending.write(bytes, start, end - start)
                    return
                }
                pending.write(bytes, start, newlineAt - start)
                dispatchLine()
                start = newlineAt + 1
            }
        }

        override fun close() {
            dispatchLine()
        }

        private fun dispatchLine() {
            if (pending.size() == 0) return
            // toString(Charset) requires API 33; minSdk is 30
            onLine(String(pending.toByteArray(), StandardCharsets.UTF_8))
            pending.reset()
        }
    }
}
