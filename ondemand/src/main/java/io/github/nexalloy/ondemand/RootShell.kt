package io.github.nexalloy.ondemand

import java.io.File
import java.util.concurrent.TimeUnit

internal data class RootResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false,
)

/** Runs root shell commands without touching the root stack or creating any persistent state. */
internal object RootShell {
    fun hasRoot(cacheDir: File): Boolean {
        val result = run("id", cacheDir, timeoutSeconds = 120)
        return result.exitCode == 0 && result.output.contains("uid=0")
    }

    fun run(script: String, cacheDir: File, timeoutSeconds: Long = 300): RootResult {
        var outputFile: File? = null
        return try {
            cacheDir.mkdirs()
            outputFile = File.createTempFile("ondemand-root-", ".log", cacheDir)
            val process = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .redirectOutput(outputFile)
                .start()
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(10, TimeUnit.SECONDS)
                RootResult(
                    exitCode = -1,
                    output = "Root command timed out after ${timeoutSeconds}s",
                    timedOut = true,
                )
            } else {
                RootResult(
                    exitCode = process.exitValue(),
                    output = outputFile.takeIf { it.isFile }
                        ?.readText()
                        ?.takeLast(8000)
                        .orEmpty(),
                )
            }
        } catch (error: Exception) {
            RootResult(-1, error.message ?: error.javaClass.simpleName)
        } finally {
            outputFile?.delete()
        }
    }

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
