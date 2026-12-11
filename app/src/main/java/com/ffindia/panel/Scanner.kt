package com.ffindia.panel

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object MemoryScanner {

    data class Match(val address: Long, val region: Root.MapRegion)

    private const val CHUNK = 8 * 1024 * 1024

    /**
     * Scans [regions] once for every pattern. A single memory read is checked against all
     * patterns, which matters when a 900 MB heap is being searched on a phone.
     */
    suspend fun scan(
        pid: Int,
        patterns: List<AobPattern>,
        regions: List<Root.MapRegion>,
        maxMatchesPerPattern: Int,
        budgetBytes: Long,
        onProgress: (scanned: Long, total: Long) -> Unit
    ): Map<String, List<Match>> {
        val found = patterns.associate { it.name to LinkedHashSet<Long>() }
        val maxPattern = patterns.maxOfOrNull { it.size } ?: return emptyMap()
        var total = 0L
        for (r in regions) {
            if (r.readable && r.size > 0) total += r.size
        }
        total = minOf(total, budgetBytes)

        var scanned = 0L
        var lastTick = 0L

        outer@ for (region in regions) {
            if (!region.readable || region.size <= 0) continue
            if (scanned >= budgetBytes) break

            var offset = 0L
            while (offset < region.size) {
                currentCoroutineContext().ensureActive()
                if (scanned >= budgetBytes) break@outer

                val start = region.start + offset
                val remaining = region.size - offset
                val want = minOf(CHUNK.toLong() + maxPattern - 1, remaining).toInt()
                if (want < maxPattern) break

                val data = Root.readMemory(pid, start, want)
                if (data == null || data.size < maxPattern) break

                for (pattern in patterns) {
                    val set = found[pattern.name] ?: continue
                    if (set.size >= maxMatchesPerPattern) continue
                    pattern.find(data, start, maxMatchesPerPattern, set)
                }

                val advanced = minOf(CHUNK.toLong(), remaining)
                offset += advanced
                scanned += advanced

                val now = System.currentTimeMillis()
                if (now - lastTick > 250 || scanned >= budgetBytes) {
                    lastTick = now
                    onProgress(scanned, total)
                }

                if (found.values.all { it.size >= maxMatchesPerPattern }) break@outer
            }
        }

        val matches = HashMap<String, List<Match>>(patterns.size)
        for (pattern in patterns) {
            val addresses = found[pattern.name].orEmpty()
            if (addresses.isEmpty()) continue
            matches[pattern.name] = addresses.mapNotNull { addr ->
                regionFor(regions, addr, pattern.size)?.let { Match(addr, it) }
            }
        }
        return matches
    }

    private fun regionFor(regions: List<Root.MapRegion>, address: Long, length: Int): Root.MapRegion? =
        regions.firstOrNull { it.contains(address, length) }
}
