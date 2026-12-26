package de.axelcypher.asmr.server.library

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** [output] ist null, wenn das Programm nicht startet, scheitert oder [timedOut] ist. */
internal class ProcessResult(val output: ByteArray?, val timedOut: Boolean)

/** Führt ffmpeg oder ffprobe aus. Der Wächter beendet einen hängenden Prozess und damit auch das Lesen der Ausgabe. */
internal fun runMedia(command: List<String>, timeoutSeconds: Long): ProcessResult {
    val process = runCatching { ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start() }.getOrNull()
        ?: return ProcessResult(null, timedOut = false)
    val watchdog = CompletableFuture.supplyAsync(
        { process.destroyForcibly() },
        CompletableFuture.delayedExecutor(timeoutSeconds, TimeUnit.SECONDS),
    )
    try {
        val output = process.inputStream.use { it.readBytes() }
        val exit = process.waitFor()
        return ProcessResult(output.takeIf { exit == 0 && !watchdog.isDone }, watchdog.isDone)
    } finally {
        watchdog.cancel(false)
        process.destroyForcibly()
    }
}
