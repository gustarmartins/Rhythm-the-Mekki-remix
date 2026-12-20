/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class RootCommandResult(
    val granted: Boolean,
    val exitCode: Int,
    val stdout: String,
    val error: String? = null
)

/**
 * Minimal, zero-dependency, timeout-bounded `su` runner for strictly allowlisted
 * read-only audio ecosystem diagnostics. Never interpolates untrusted inputs.
 */
object RootShell {
    private const val DEFAULT_TIMEOUT_MS = 4_000L
    private const val MAX_STDOUT_BYTES = 131_072
    private const val MAX_STDERR_BYTES = 8_192

    fun runAllowlisted(
        script: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): RootCommandResult {
        var process: Process? = null
        return try {
            process = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(false)
                .start()

            val stdoutBytes = ByteArrayOutputStream()
            val stderrBytes = ByteArrayOutputStream()
            val stdoutThread = thread(start = true, isDaemon = true, name = "rhythm-su-out") {
                readBounded(process.inputStream, stdoutBytes, MAX_STDOUT_BYTES)
            }
            val stderrThread = thread(start = true, isDaemon = true, name = "rhythm-su-err") {
                readBounded(process.errorStream, stderrBytes, MAX_STDERR_BYTES)
            }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                stdoutThread.join(200)
                stderrThread.join(200)
                return RootCommandResult(
                    granted = false,
                    exitCode = -1,
                    stdout = "",
                    error = "Root command timed out"
                )
            }

            stdoutThread.join(250)
            stderrThread.join(250)
            val exitCode = process.exitValue()
            val stdout = stdoutBytes.toString(StandardCharsets.UTF_8.name())
            val stderr = stderrBytes.toString(StandardCharsets.UTF_8.name()).trim()
            val denied = exitCode != 0 && (
                stderr.contains("denied", ignoreCase = true) ||
                    stderr.contains("permission", ignoreCase = true) ||
                    stderr.contains("not allowed", ignoreCase = true)
                )
            RootCommandResult(
                granted = exitCode == 0 && !denied,
                exitCode = exitCode,
                stdout = stdout,
                error = stderr.ifBlank { if (exitCode != 0) "exit $exitCode" else null }
            )
        } catch (t: Throwable) {
            process?.destroyForcibly()
            RootCommandResult(
                granted = false,
                exitCode = -1,
                stdout = "",
                error = t.message ?: t.javaClass.simpleName
            )
        }
    }

    private fun readBounded(stream: InputStream, sink: ByteArrayOutputStream, maxBytes: Int) {
        val buf = ByteArray(4096)
        var total = 0
        try {
            while (true) {
                val read = stream.read(buf)
                if (read <= 0) break
                val remaining = maxBytes - total
                if (remaining > 0) {
                    val toWrite = minOf(read, remaining)
                    sink.write(buf, 0, toWrite)
                    total += toWrite
                }
            }
        } catch (_: Throwable) {
        }
    }
}
