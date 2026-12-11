package com.ffindia.panel

import android.content.Context
import org.json.JSONObject

data class AobPattern(
    val name: String,
    val bytes: ByteArray,
    val mask: BooleanArray
) {
    val size: Int get() = bytes.size

    /**
     * Simple, fast wildcard search. The patterns start with a fixed 0xFF so the first-byte
     * check rejects almost everything before the full comparison.
     */
    fun find(data: ByteArray, base: Long, limit: Int, out: MutableSet<Long>) {
        if (out.size >= limit) return
        val max = data.size - size
        if (max < 0) return

        val quick = minOf(8, size)
        var i = 0
        while (i <= max) {
            if (bytes[0] != data[i]) {
                i++
                continue
            }

            var ok = true
            var k = 1
            while (k < quick) {
                if (mask[k] && bytes[k] != data[i + k]) {
                    ok = false
                    break
                }
                k++
            }
            if (ok) {
                k = quick
                while (k < size) {
                    if (mask[k] && bytes[k] != data[i + k]) {
                        ok = false
                        break
                    }
                    k++
                }
            }

            if (ok) {
                out.add(base + i)
                if (out.size >= limit) return
            }
            i++
        }
    }

    companion object {
        fun parse(name: String, raw: String): AobPattern {
            val tokens = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val bytes = ByteArray(tokens.size)
            val mask = BooleanArray(tokens.size)
            tokens.forEachIndexed { index, token ->
                if (token == "??" || token == "?") {
                    mask[index] = false
                } else {
                    val value = token.removePrefix("0x").toInt(16)
                    bytes[index] = value.toByte()
                    mask[index] = true
                }
            }
            return AobPattern(name, bytes, mask)
        }
    }
}

data class HeadPattern(
    val name: String,
    val head: Long,
    val hip: Long,
    val note: String,
    val aob: AobPattern
)

data class CodePattern(
    val name: String,
    val note: String,
    val aob: AobPattern,
    val replacement: ByteArray
)

object Config {
    private var loaded = false

    var headshots: List<HeadPattern> = emptyList()
        private set
    var antiBan: List<CodePattern> = emptyList()
        private set

    fun load(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return

            val json = context.assets.open("patterns.json").bufferedReader().use { it.readText() }
            val root = JSONObject(json)

            val hs = ArrayList<HeadPattern>()
            val hsArray = root.getJSONArray("headshot")
            for (i in 0 until hsArray.length()) {
                val o = hsArray.getJSONObject(i)
                hs.add(
                    HeadPattern(
                        name = o.getString("name"),
                        head = parseHex(o.getString("head")),
                        hip = parseHex(o.getString("hip")),
                        note = o.optString("note", ""),
                        aob = AobPattern.parse(o.getString("name"), o.getString("aob"))
                    )
                )
            }
            headshots = hs

            val ab = ArrayList<CodePattern>()
            val abArray = root.getJSONArray("anti_ban")
            for (i in 0 until abArray.length()) {
                val o = abArray.getJSONObject(i)
                ab.add(
                    CodePattern(
                        name = o.getString("name"),
                        note = o.optString("note", ""),
                        aob = AobPattern.parse(o.getString("name"), o.getString("aob")),
                        replacement = parseHexBytes(o.getString("replace"))
                    )
                )
            }
            antiBan = ab
            loaded = true
        }
    }

    fun parseHex(raw: String): Long =
        raw.trim().removePrefix("0x").removePrefix("0X").toLong(16)

    fun parseHexBytes(raw: String): ByteArray {
        val tokens = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return ByteArray(tokens.size) { i -> tokens[i].toInt(16).toByte() }
    }
}
