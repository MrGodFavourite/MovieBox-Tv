package com.moviebox.tv.backend.torrent

import java.io.ByteArrayOutputStream

/**
 * Pure-Kotlin BEP-3 Bencode encoder/decoder with exact byte-range tracking for dictionaries
 * so raw `info` dictionaries can be hashed with SHA-1 without re-encoding drift.
 */
sealed class BValue {
    data class BInt(val value: Long) : BValue()

    class BBytes(val bytes: ByteArray) : BValue() {
        fun asUtf8(): String = String(bytes, Charsets.UTF_8)
        override fun equals(other: Any?): Boolean = other is BBytes && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
        override fun toString(): String = "BBytes(${bytes.size})"
    }

    data class BList(val items: List<BValue>) : BValue()

    data class BDict(
        val map: LinkedHashMap<String, BValue>,
        val rawStart: Int = -1,
        val rawEnd: Int = -1
    ) : BValue() {
        operator fun get(key: String): BValue? = map[key]
        fun getInt(key: String): Long? = (map[key] as? BInt)?.value
        fun getBytes(key: String): ByteArray? = (map[key] as? BBytes)?.bytes
        fun getString(key: String): String? = (map[key] as? BBytes)?.asUtf8()
        fun getList(key: String): List<BValue>? = (map[key] as? BList)?.items
        fun getDict(key: String): BDict? = map[key] as? BDict
    }
}

object Bencode {
    private const val MAX_DEPTH = 32

    fun decode(data: ByteArray, startOffset: Int = 0): Pair<BValue, Int> {
        return decodeAt(data, startOffset, 0)
    }

    fun decodeOrNull(data: ByteArray, startOffset: Int = 0): BValue? =
        runCatching { decode(data, startOffset).first }.getOrNull()

    private fun decodeAt(data: ByteArray, offset: Int, depth: Int): Pair<BValue, Int> {
        if (depth > MAX_DEPTH) throw IllegalArgumentException("Bencode nesting too deep")
        if (offset >= data.size) throw IllegalArgumentException("Unexpected end of bencode data")
        return when (val ch = data[offset].toInt().toChar()) {
            'i' -> decodeInt(data, offset)
            'l' -> decodeList(data, offset, depth + 1)
            'd' -> decodeDict(data, offset, depth + 1)
            in '0'..'9' -> decodeBytes(data, offset)
            else -> throw IllegalArgumentException("Invalid bencode token '$ch' at $offset")
        }
    }

    private fun decodeInt(data: ByteArray, offset: Int): Pair<BValue.BInt, Int> {
        var pos = offset + 1
        while (pos < data.size && data[pos].toInt().toChar() != 'e') pos++
        if (pos >= data.size) throw IllegalArgumentException("Unterminated bencode integer")
        val text = String(data, offset + 1, pos - offset - 1, Charsets.US_ASCII)
        val value = text.toLongOrNull() ?: throw IllegalArgumentException("Invalid bencode integer: $text")
        return BValue.BInt(value) to (pos + 1)
    }

    private fun decodeBytes(data: ByteArray, offset: Int): Pair<BValue.BBytes, Int> {
        var colon = offset
        while (colon < data.size && data[colon].toInt().toChar() != ':') colon++
        if (colon >= data.size) throw IllegalArgumentException("Unterminated bencode byte string length")
        val lenText = String(data, offset, colon - offset, Charsets.US_ASCII)
        val len = lenText.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid bencode byte length: $lenText")
        if (len < 0 || colon + 1 + len > data.size) {
            throw IllegalArgumentException("Bencode byte string out of bounds: $len")
        }
        val slice = data.copyOfRange(colon + 1, colon + 1 + len)
        return BValue.BBytes(slice) to (colon + 1 + len)
    }

    private fun decodeList(data: ByteArray, offset: Int, depth: Int): Pair<BValue.BList, Int> {
        var pos = offset + 1
        val items = mutableListOf<BValue>()
        while (pos < data.size && data[pos].toInt().toChar() != 'e') {
            val (item, next) = decodeAt(data, pos, depth)
            items.add(item)
            pos = next
        }
        if (pos >= data.size) throw IllegalArgumentException("Unterminated bencode list")
        return BValue.BList(items) to (pos + 1)
    }

    private fun decodeDict(data: ByteArray, offset: Int, depth: Int): Pair<BValue.BDict, Int> {
        var pos = offset + 1
        val map = LinkedHashMap<String, BValue>()
        while (pos < data.size && data[pos].toInt().toChar() != 'e') {
            val (keyVal, afterKey) = decodeBytes(data, pos)
            val (value, afterVal) = decodeAt(data, afterKey, depth)
            map[keyVal.asUtf8()] = value
            pos = afterVal
        }
        if (pos >= data.size) throw IllegalArgumentException("Unterminated bencode dictionary")
        return BValue.BDict(map, rawStart = offset, rawEnd = pos + 1) to (pos + 1)
    }

    fun encode(value: BValue): ByteArray {
        val out = ByteArrayOutputStream()
        writeValue(out, value)
        return out.toByteArray()
    }

    fun dictOf(vararg entries: Pair<String, Any>): BValue.BDict {
        val map = LinkedHashMap<String, BValue>()
        for ((k, v) in entries) {
            map[k] = wrap(v)
        }
        return BValue.BDict(map)
    }

    private fun wrap(v: Any): BValue = when (v) {
        is BValue -> v
        is Int -> BValue.BInt(v.toLong())
        is Long -> BValue.BInt(v)
        is String -> BValue.BBytes(v.toByteArray(Charsets.UTF_8))
        is ByteArray -> BValue.BBytes(v)
        is List<*> -> BValue.BList(v.filterNotNull().map { wrap(it) })
        else -> throw IllegalArgumentException("Unsupported bencode value: ${v.javaClass.name}")
    }

    private fun writeValue(out: ByteArrayOutputStream, value: BValue) {
        when (value) {
            is BValue.BInt -> {
                out.write('i'.code)
                out.write(value.value.toString().toByteArray(Charsets.US_ASCII))
                out.write('e'.code)
            }
            is BValue.BBytes -> {
                out.write(value.bytes.size.toString().toByteArray(Charsets.US_ASCII))
                out.write(':'.code)
                out.write(value.bytes)
            }
            is BValue.BList -> {
                out.write('l'.code)
                for (item in value.items) writeValue(out, item)
                out.write('e'.code)
            }
            is BValue.BDict -> {
                out.write('d'.code)
                // BEP-3 requires dictionary keys to be sorted lexicographically by raw UTF-8 bytes.
                val sortedKeys = value.map.keys.sortedWith(Comparator { a, b ->
                    val ab = a.toByteArray(Charsets.UTF_8)
                    val bb = b.toByteArray(Charsets.UTF_8)
                    val minLen = minOf(ab.size, bb.size)
                    for (i in 0 until minLen) {
                        val cmp = (ab[i].toInt() and 0xFF) - (bb[i].toInt() and 0xFF)
                        if (cmp != 0) return@Comparator cmp
                    }
                    ab.size - bb.size
                })
                for (k in sortedKeys) {
                    val kb = k.toByteArray(Charsets.UTF_8)
                    out.write(kb.size.toString().toByteArray(Charsets.US_ASCII))
                    out.write(':'.code)
                    out.write(kb)
                    writeValue(out, value.map.getValue(k))
                }
                out.write('e'.code)
            }
        }
    }
}
