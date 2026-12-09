package org.lolicode.moemusic.bilibili

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal object BilibiliWbiSigner {

    private val mixinKeyIndices = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
        33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40,
        61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11,
        36, 20, 34, 44, 52,
    )

    fun mixinKey(imgKey: String, subKey: String): String {
        val raw = imgKey + subKey
        return buildString(32) {
            for (i in 0 until 32) {
                append(raw[mixinKeyIndices[i]])
            }
        }
    }

    fun sign(
        params: Map<String, String>,
        imgKey: String,
        subKey: String,
        timestampSeconds: Long = System.currentTimeMillis() / 1000L,
    ): Map<String, String> {
        val mixin = mixinKey(imgKey, subKey)
        val filtered = LinkedHashMap<String, String>(params.size + 2)
        params.forEach { (key, value) ->
            if (key != "w_rid") {
                filtered[key] = value.filterNot { it in "!'()*" }
            }
        }
        filtered["wts"] = timestampSeconds.toString()

        val sortedQuery = filtered.toSortedMap().entries.joinToString("&") { (k, v) ->
            "${encodeWbiComponent(k)}=${encodeWbiComponent(v)}"
        }
        filtered["w_rid"] = md5Hex(sortedQuery + mixin)
        return filtered
    }

    private fun encodeWbiComponent(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8)
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(StandardCharsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                append(HEX_CHARS[value ushr 4])
                append(HEX_CHARS[value and 0x0F])
            }
        }
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
