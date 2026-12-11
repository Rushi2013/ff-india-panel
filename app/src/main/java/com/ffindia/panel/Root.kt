package com.ffindia.panel

import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tiny root-memory bridge.
 *
 * We do not ship a native .so. Everything goes through `su -c` + toybox `dd`, which works on
 * Magisk / KernelSU / APatch rooted Android 8-15 devices. Reads and writes are page based.
 */
object Root {
    private const val TAG = "FFPanel"

    val GAME_PACKAGES = listOf(
        "com.garena.game.ffi",
        "com.dts.freefireth",
        "com.dts.freefiremax"
    )

    private val rootCache = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { isRooted() }

    fun hasRoot(): Boolean = try {
        rootCache.value
    } catch (_: Throwable) {
        false
    }

    data class Result(val code: Int, val out: ByteArray, val err: String) {
        val text: String get() = out.toString(Charsets.UTF_8)
    }

    data class MapRegion(
        val start: Long,
        val end: Long,
        val perms: String,
        val path: String
    ) {
        val size: Long get() = end - start
        val readable: Boolean get() = perms.length >= 1 && perms[0] == 'r'
        val writable: Boolean get() = perms.length >= 2 && perms[1] == 'w'
        val executable: Boolean get() = perms.length >= 3 && perms[2] == 'x'

        fun contains(address: Long, length: Int = 4): Boolean =
            address >= start && address + length <= end
    }

    fun exec(command: String, timeoutSeconds: Long = 45): Result {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(false)
                .start()

            val errorBuffer = ByteArrayOutputStream()
            val errorThread = thread(name = "ff-su-err", isDaemon = true) {
                try {
                    process.errorStream.copyTo(errorBuffer)
                } catch (_: Throwable) {
                }
            }
            val output = process.inputStream.use { it.readBytes() }
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) process.destroy()
            try {
                errorThread.join(800)
            } catch (_: Throwable) {
            }
            Result(
                code = if (finished) process.exitValue() else -1,
                out = output,
                err = errorBuffer.toString(Charsets.UTF_8.name())
            )
        } catch (t: Throwable) {
            Log.w(TAG, "su command failed: ${t.message}")
            Result(-2, ByteArray(0), t.message ?: "su not found")
        }
    }

    fun isRooted(): Boolean {
        val r = exec("id -u", 8)
        return r.text.trim().lines().firstOrNull()?.trim() == "0"
    }

    fun findGamePid(): Int? {
        for (pkg in GAME_PACKAGES) {
            val r = exec("pidof $pkg 2>/dev/null", 8)
            val pid = r.text.trim().split(Regex("\\s+"))
                .firstOrNull()?.toIntOrNull()
            if (pid != null && pid > 0) return pid
        }

        // pidof is missing on a few ROMs.
        val ps = exec("ps -A 2>/dev/null", 10).text
        for (line in ps.lineSequence()) {
            if (GAME_PACKAGES.none { line.contains(it) }) continue
            val fields = line.trim().split(Regex("\\s+"))
            val pid = fields.getOrNull(1)?.toIntOrNull()
            if (pid != null && pid > 0) return pid
        }
        return null
    }

    fun readMaps(pid: Int): List<MapRegion> {
        val text = exec("cat /proc/$pid/maps 2>/dev/null", 15).text
        val result = ArrayList<MapRegion>(256)
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.trim().split(Regex("\\s+"), limit = 6)
            if (parts.size < 5) continue
            val range = parts[0].split('-')
            if (range.size != 2) continue
            val start = range[0].toLongOrNull(16) ?: continue
            val end = range[1].toLongOrNull(16) ?: continue
            val path = if (parts.size >= 6) parts[5] else ""
            result.add(MapRegion(start, end, parts[1], path))
        }
        result.sortBy { it.start }
        return result
    }

    /** Reads exactly [size] bytes, or returns null/short data if a page is not present. */
    fun readMemory(pid: Int, address: Long, size: Int): ByteArray? {
        if (size <= 0 || address < 0) return null

        // Small reads (4/8 bytes) are addressed directly.
        if (size <= 64) {
            val cmd = "dd if=/proc/$pid/mem bs=1 skip=$address count=$size 2>/dev/null"
            val out = exec(cmd, 15).out
            return if (out.isEmpty()) null else out.copyOf(minOf(out.size, size))
        }

        val block = 4096L
        val skip = address / block
        val offset = (address % block).toInt()
        val count = (offset + size + block - 1) / block
        val cmd = "dd if=/proc/$pid/mem bs=$block skip=$skip count=$count 2>/dev/null"
        val out = exec(cmd, 90).out
        if (out.size <= offset) return null
        val end = minOf(out.size, offset + size)
        return out.copyOfRange(offset, end)
    }

    fun readU32(pid: Int, address: Long): Long? {
        val b = readMemory(pid, address, 4) ?: return null
        if (b.size != 4) return null
        return (b[0].toLong() and 0xFF) or
            ((b[1].toLong() and 0xFF) shl 8) or
            ((b[2].toLong() and 0xFF) shl 16) or
            ((b[3].toLong() and 0xFF) shl 24)
    }

    fun u32Bytes(value: Long): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte()
    )

    fun writeMemory(pid: Int, address: Long, data: ByteArray): Boolean {
        if (data.isEmpty() || address < 0) return false
        val escaped = buildString(data.size * 4) {
            for (byte in data) {
                append('\\')
                append('0')
                append(Integer.toOctalString(byte.toInt() and 0xFF).padStart(3, '0'))
            }
        }
        val cmd = "printf '%b' '$escaped' | dd of=/proc/$pid/mem bs=1 seek=$address count=${data.size} conv=notrunc 2>/dev/null"
        val r = exec(cmd, 15)
        if (r.code != 0) return false
        val check = readMemory(pid, address, data.size) ?: return false
        return check.size == data.size && check.contentEquals(data)
    }

    fun writeU32(pid: Int, address: Long, value: Long): Boolean =
        writeMemory(pid, address, u32Bytes(value))

    fun isMapped(regions: List<MapRegion>, address: Long, length: Int = 4): Boolean =
        regions.any { it.contains(address, length) }

    fun isWritable(regions: List<MapRegion>, address: Long, length: Int = 4): Boolean =
        regions.any { it.writable && it.contains(address, length) }
}
