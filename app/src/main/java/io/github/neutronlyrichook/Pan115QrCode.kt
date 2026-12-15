package io.github.neutronlyrichook

/** Byte-mode QR for device URLs, error correction L with mask 0. */
internal object Pan115QrCode {
    fun encode(text: String): Array<BooleanArray>? {
        val bytes = text.toByteArray()
        val version: Int
        val blocks: IntArray
        val alignment: IntArray
        if (bytes.size <= 134) {
            version = 6
            blocks = intArrayOf(68, 68)
            alignment = intArrayOf(6, 34)
        } else if (bytes.size <= 271) {
            version = 10
            blocks = intArrayOf(68, 68, 69, 69)
            alignment = intArrayOf(6, 28, 50)
        } else {
            return null
        }
        val data = ByteArray(blocks.sum())
        var bit = 0
        fun append(value: Int, width: Int) {
            for (i in width - 1 downTo 0) {
                if ((value ushr i) and 1 != 0) {
                    val index = bit ushr 3
                    data[index] = (data[index].toInt() or (128 ushr (bit and 7))).toByte()
                }
                bit++
            }
        }
        append(4, 4)
        append(bytes.size, if (version < 10) 8 else 16)
        for (b in bytes) append(b.toInt() and 255, 8)
        append(0, minOf(4, data.size * 8 - bit))
        bit = (bit + 7) and -8
        var pad = 0xec
        while (bit < data.size * 8) {
            append(pad, 8)
            pad = pad xor (0xec xor 0x11)
        }
        val parts = ArrayList<ByteArray>()
        var offset = 0
        for (length in blocks) {
            parts.add(data.copyOfRange(offset, offset + length))
            offset += length
        }
        val ecc = parts.map { correction(it, 18) }
        val codewords = ArrayList<Byte>()
        for (i in 0 until blocks.max()) for (part in parts) if (i < part.size) codewords.add(part[i])
        for (i in 0 until 18) for (part in ecc) codewords.add(part[i].toByte())

        val size = version * 4 + 17
        val image = Array(size) { BooleanArray(size) }
        val reserved = Array(size) { BooleanArray(size) }
        fun set(x: Int, y: Int, black: Boolean) {
            if (x !in 0 until size || y !in 0 until size) return
            image[y][x] = black
            reserved[y][x] = true
        }
        for (i in 0 until size) {
            set(6, i, i % 2 == 0)
            set(i, 6, i % 2 == 0)
        }
        for ((x, y) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
            for (dy in -4..4) for (dx in -4..4) {
                val distance = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                set(x + dx, y + dy, distance != 2 && distance != 4)
            }
        }
        for (x in alignment) for (y in alignment) {
            if (x == 6 && (y == 6 || y == size - 7) || y == 6 && x == size - 7) continue
            for (dy in -2..2) for (dx in -2..2) {
                set(x + dx, y + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
            }
        }
        val format = 0x77c4
        fun formatBit(i: Int) = (format ushr i) and 1 != 0
        for (i in 0..5) set(8, i, formatBit(i))
        set(8, 7, formatBit(6))
        set(8, 8, formatBit(7))
        set(7, 8, formatBit(8))
        for (i in 9..14) set(14 - i, 8, formatBit(i))
        for (i in 0..7) set(size - 1 - i, 8, formatBit(i))
        for (i in 8..14) set(8, size - 15 + i, formatBit(i))
        set(8, size - 8, true)
        if (version >= 7) {
            var remainder = version
            repeat(12) { remainder = (remainder shl 1) xor ((remainder ushr 11) * 0x1f25) }
            val info = (version shl 12) or remainder
            for (i in 0 until 18) {
                val x = size - 11 + i % 3
                val y = i / 3
                val color = (info ushr i) and 1 != 0
                set(x, y, color)
                set(y, x, color)
            }
        }

        var right = size - 1
        var up = true
        bit = 0
        while (right > 0) {
            if (right == 6) right = 5
            for (v in 0 until size) {
                val y = if (up) size - 1 - v else v
                for (x in right downTo right - 1) {
                    if (reserved[y][x]) continue
                    val payload = bit < codewords.size * 8 &&
                        ((codewords[bit ushr 3].toInt() ushr (7 - (bit and 7))) and 1 != 0)
                    image[y][x] = payload xor ((x + y) % 2 == 0)
                    bit++
                }
            }
            up = !up
            right -= 2
        }
        return image
    }

    private fun correction(data: ByteArray, degree: Int): IntArray {
        val divisor = IntArray(degree)
        divisor[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (i in divisor.indices) {
                divisor[i] = multiply(divisor[i], root)
                if (i < degree - 1) divisor[i] = divisor[i] xor divisor[i + 1]
            }
            root = multiply(root, 2)
        }
        val output = IntArray(degree)
        for (byte in data) {
            val leading = (byte.toInt() and 255) xor output[0]
            for (i in output.indices) {
                output[i] = (if (i < degree - 1) output[i + 1] else 0) xor multiply(divisor[i], leading)
            }
        }
        return output
    }

    private fun multiply(x: Int, y: Int): Int {
        var value = 0
        for (i in 7 downTo 0) {
            value = (value shl 1) xor ((value ushr 7) * 0x11d) xor (((y ushr i) and 1) * x)
        }
        return value
    }
}
