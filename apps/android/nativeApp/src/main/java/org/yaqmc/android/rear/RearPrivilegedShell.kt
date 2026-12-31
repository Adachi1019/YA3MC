package org.yaqmc.android.rear

import android.content.pm.PackageManager
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import rikka.shizuku.Shizuku

/**
 * Privileged shell runner for Xiaomi HyperOS rear-display (`displayId = 1`) projection:
 * prefers Root (`su -c`, e.g. KernelSU / Magisk) and falls back automatically to Shizuku
 * on non-rooted devices.
 */
internal object RearPrivilegedShell {
    private const val TAG = "Ya3mcRearShell"
    private const val DEFAULT_TIMEOUT_SEC = 8L
    private const val ROOT_PROBE_TTL_MS = 30_000L
    const val SHIZUKU_PERMISSION_REQUEST_CODE = 0x5245

    @Volatile private var rootCached: Boolean = false
    @Volatile private var rootCheckedAtMs: Long = 0L

    fun invalidateRootCache() {
        rootCheckedAtMs = 0L
    }

    fun isShizukuBinderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isShizukuAuthorized(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestShizukuPermission(): Boolean = runCatching {
        if (!Shizuku.pingBinder()) return false
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
        if (Shizuku.shouldShowRequestPermissionRationale()) return false
        Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        true
    }.getOrDefault(false)

    fun isRootAvailable(forceRefresh: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!forceRefresh && now - rootCheckedAtMs < ROOT_PROBE_TTL_MS) {
            return rootCached
        }
        val ok = runCatching {
            val proc = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val finished = proc.waitFor(3, TimeUnit.SECONDS) && proc.exitValue() == 0
            if (!finished) proc.destroyForcibly()
            finished
        }.getOrDefault(false)
        rootCached = ok
        rootCheckedAtMs = now
        return ok
    }

    fun activeChannel(forceRefresh: Boolean = false): String = when {
        isRootAvailable(forceRefresh) -> "root"
        isShizukuAuthorized() -> "shizuku"
        else -> "none"
    }

    fun run(command: String, timeoutSec: Long = DEFAULT_TIMEOUT_SEC): Boolean {
        var proc: Process? = null
        val watchdog = Thread({
            try {
                Thread.sleep(timeoutSec * 1_000L)
                closeQuietly(proc)
            } catch (_: InterruptedException) {
                // Normal completion.
            }
        }, "ya3mc-rear-watchdog").apply { isDaemon = true }
        return try {
            proc = start(command)
            watchdog.start()
            drainAsync(proc.errorStream)
            readToEnd(proc.inputStream, timeoutSec, command) != null
        } catch (err: Throwable) {
            Log.w(TAG, "run failed: $command -> ${err.message}")
            false
        } finally {
            watchdog.interrupt()
            closeQuietly(proc)
        }
    }

    fun capture(command: String, timeoutSec: Long = DEFAULT_TIMEOUT_SEC): String? {
        var proc: Process? = null
        val watchdog = Thread({
            try {
                Thread.sleep(timeoutSec * 1_000L)
                closeQuietly(proc)
            } catch (_: InterruptedException) {
                // Normal completion.
            }
        }, "ya3mc-rear-watchdog").apply { isDaemon = true }
        return try {
            proc = start(command)
            watchdog.start()
            drainAsync(proc.errorStream)
            readToEnd(proc.inputStream, timeoutSec, command)
        } catch (err: Throwable) {
            Log.w(TAG, "capture failed: $command -> ${err.message}")
            null
        } finally {
            watchdog.interrupt()
            closeQuietly(proc)
        }
    }

    private fun start(command: String): Process {
        var rootErr: Throwable? = null
        if (isRootAvailable()) {
            try {
                return ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            } catch (err: Throwable) {
                rootErr = err
            }
        }
        if (isShizukuAuthorized()) {
            return shizukuNewProcess(command)
        }
        // Last chance direct su attempt if cache was stale.
        try {
            return ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (err: Throwable) {
            if (rootErr != null) err.addSuppressed(rootErr)
            throw err
        }
    }

    private fun shizukuNewProcess(command: String): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        )
        method.isAccessible = true
        val res = method.invoke(null, arrayOf("sh", "-c", command), null, null)
        return res as? Process ?: throw IllegalStateException("Shizuku.newProcess returned $res")
    }

    private fun readToEnd(input: InputStream, timeoutSec: Long, command: String): String? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        val deadline = System.currentTimeMillis() + timeoutSec * 1_000L
        while (true) {
            val read = input.read(chunk)
            if (read <= 0) break
            buffer.write(chunk, 0, read)
            if (System.currentTimeMillis() > deadline) {
                Log.w(TAG, "timeout: $command")
                return null
            }
        }
        return buffer.toString(StandardCharsets.UTF_8.name())
    }

    private fun drainAsync(stream: InputStream?) {
        if (stream == null) return
        Thread({
            runCatching {
                val buf = ByteArray(2048)
                while (stream.read(buf) > 0) {
                    // Drain stderr so remote process cannot deadlock.
                }
            }
        }, "ya3mc-rear-drain").apply { isDaemon = true }.start()
    }

    private fun closeQuietly(proc: Process?) {
        if (proc == null) return
        runCatching { proc.destroyForcibly() }
    }
}
