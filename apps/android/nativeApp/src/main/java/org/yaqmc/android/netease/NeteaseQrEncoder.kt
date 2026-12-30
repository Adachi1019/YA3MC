package org.yaqmc.android.netease

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Dependency-free local QR code encoder producing a crisp PNG data URI
 * (`data:image/png;base64,...`) compatible with Coil and Android's BitmapFactory.
 * Inspired by Folia-Android's `qrImage.js` (no third-party qrserver network calls).
 * Supports byte mode, ECC Level M, Versions 1..10 (up to 213 UTF-8 bytes — plenty for
 * NetEase's ~72-byte QR login URL `https://music.163.com/login?codekey=<uuid>`).
 */
internal object NeteaseQrEncoder {
    private const val QUIET_ZONE = 4
    private const val MODULE_PX = 8

    fun toSvgDataUri(text: String): String = toPngDataUri(text)

    fun toPngDataUri(text: String): String {
        val matrix = encodeMatrix(text)
        val png = renderPng(matrix)
        return "data:image/png;base64,${Base64.getEncoder().encodeToString(png)}"
    }

    internal fun encodeMatrix(text: String): Array<BooleanArray> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val spec = VERSIONS_M.firstOrNull { bytes.size <= it.dataCapacityBytes }
            ?: throw IllegalArgumentException("QR payload too long: ${bytes.size} bytes")

        val bits = BitBuffer()
        bits.append(0b0100, 4) // Byte mode indicator
        val countBits = if (spec.version <= 9) 8 else 16
        bits.append(bytes.size, countBits)
        for (b in bytes) bits.append(b.toInt() and 0xFF, 8)

        val totalDataBits = spec.totalDataCodewords * 8
        val terminatorLen = minOf(4, totalDataBits - bits.length)
        bits.append(0, terminatorLen)
        while (bits.length % 8 != 0) bits.append(0, 1)

        var padToggle = true
        while (bits.length < totalDataBits) {
            bits.append(if (padToggle) 0xEC else 0x11, 8)
            padToggle = !padToggle
        }

        val dataCodewords = bits.toBytes()
        val interleaved = addEccAndInterleave(dataCodewords, spec)

        val size = spec.version * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }

        drawFunctionPatterns(modules, isFunction, spec.version)
        drawCodewords(modules, isFunction, interleaved)

        // Pick the mask with the lowest penalty score (ISO/IEC 18004).
        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0 until 8) {
            val candidate = Array(size) { r -> modules[r].clone() }
            applyMask(candidate, isFunction, mask)
            drawFormatBits(candidate, mask)
            val penalty = computePenalty(candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
            }
        }
        applyMask(modules, isFunction, bestMask)
        drawFormatBits(modules, bestMask)
        return modules
    }

    private fun renderPng(matrix: Array<BooleanArray>): ByteArray {
        val qrSize = matrix.size
        val sideModules = qrSize + QUIET_ZONE * 2
        val sidePx = sideModules * MODULE_PX
        val raw = ByteArray((sidePx + 1) * sidePx)
        var offset = 0
        for (py in 0 until sidePx) {
            raw[offset++] = 0 // PNG filter type: None
            val mr = py / MODULE_PX - QUIET_ZONE
            for (px in 0 until sidePx) {
                val mc = px / MODULE_PX - QUIET_ZONE
                val dark = mr in 0 until qrSize && mc in 0 until qrSize && matrix[mr][mc]
                raw[offset++] = if (dark) 0x00 else 0xFF.toByte()
            }
        }
        val deflater = Deflater(Deflater.BEST_SPEED)
        deflater.setInput(raw)
        deflater.finish()
        val idatStream = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            idatStream.write(buf, 0, n)
        }
        deflater.end()

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            writeInt(sidePx)
            writeInt(sidePx)
            write(8) // bit depth
            write(0) // grayscale
            write(0) // compression
            write(0) // filter
            write(0) // interlace
        }.toByteArray()
        out.writeChunk("IHDR", ihdr)
        out.writeChunk("IDAT", idatStream.toByteArray())
        out.writeChunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeInt(v: Int) {
        write((v ushr 24) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.writeChunk(type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        writeInt(data.size)
        write(typeBytes)
        write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        writeInt(crc)
    }

    private data class VersionSpec(
        val version: Int,
        val totalDataCodewords: Int,
        val ecCodewordsPerBlock: Int,
        val blockCounts: List<Pair<Int, Int>>, // (numBlocks, dataCodewordsPerBlock)
    ) {
        val dataCapacityBytes: Int get() = totalDataCodewords - if (version <= 9) 2 else 3
    }

    // ECC Level M specifications for QR Versions 1..10 (ISO/IEC 18004 Table 9).
    private val VERSIONS_M = listOf(
        VersionSpec(1, 16, 10, listOf(1 to 16)),
        VersionSpec(2, 28, 16, listOf(1 to 28)),
        VersionSpec(3, 44, 26, listOf(1 to 44)),
        VersionSpec(4, 64, 18, listOf(2 to 32)),
        VersionSpec(5, 86, 24, listOf(2 to 43)),
        VersionSpec(6, 108, 16, listOf(4 to 27)),
        VersionSpec(7, 124, 18, listOf(4 to 31)),
        VersionSpec(8, 154, 22, listOf(2 to 38, 2 to 39)),
        VersionSpec(9, 182, 22, listOf(3 to 36, 2 to 37)),
        VersionSpec(10, 216, 26, listOf(4 to 43, 1 to 44)),
    )

    private val ALIGNMENT_POSITIONS = mapOf(
        1 to intArrayOf(),
        2 to intArrayOf(6, 18),
        3 to intArrayOf(6, 22),
        4 to intArrayOf(6, 26),
        5 to intArrayOf(6, 30),
        6 to intArrayOf(6, 34),
        7 to intArrayOf(6, 22, 38),
        8 to intArrayOf(6, 24, 42),
        9 to intArrayOf(6, 26, 46),
        10 to intArrayOf(6, 28, 50),
    )

    private fun drawFunctionPatterns(modules: Array<BooleanArray>, isFunc: Array<BooleanArray>, version: Int) {
        val size = modules.size
        // Timing patterns
        for (i in 0 until size) {
            setFunc(modules, isFunc, 6, i, i % 2 == 0)
            setFunc(modules, isFunc, i, 6, i % 2 == 0)
        }
        // Finder patterns
        drawFinder(modules, isFunc, 3, 3)
        drawFinder(modules, isFunc, size - 4, 3)
        drawFinder(modules, isFunc, 3, size - 4)
        // Alignment patterns
        val align = ALIGNMENT_POSITIONS.getValue(version)
        val n = align.size
        for (i in 0 until n) {
            for (j in 0 until n) {
                if ((i == 0 && j == 0) || (i == 0 && j == n - 1) || (i == n - 1 && j == 0)) continue
                drawAlignment(modules, isFunc, align[j], align[i])
            }
        }
        // Reserve format info bits (drawn later)
        for (i in 0..8) {
            if (i != 6) {
                setFunc(modules, isFunc, 8, i, false)
                setFunc(modules, isFunc, i, 8, false)
            }
        }
        for (i in 0 until 8) {
            setFunc(modules, isFunc, size - 1 - i, 8, false)
            setFunc(modules, isFunc, 8, size - 1 - i, false)
        }
        // Dark module
        setFunc(modules, isFunc, 8, size - 8, true)
        // Version info for versions >= 7
        if (version >= 7) {
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val bits = (version shl 12) or rem
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                val a = size - 11 + i % 3
                val b = i / 3
                setFunc(modules, isFunc, a, b, dark)
                setFunc(modules, isFunc, b, a, dark)
            }
        }
    }

    private fun setFunc(modules: Array<BooleanArray>, isFunc: Array<BooleanArray>, x: Int, y: Int, dark: Boolean) {
        modules[y][x] = dark
        isFunc[y][x] = true
    }

    private fun drawFinder(modules: Array<BooleanArray>, isFunc: Array<BooleanArray>, cx: Int, cy: Int) {
        val size = modules.size
        for (dy in -4..4) {
            for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x !in 0 until size || y !in 0 until size) continue
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunc(modules, isFunc, x, y, dist != 2 && dist != 4)
            }
        }
    }

    private fun drawAlignment(modules: Array<BooleanArray>, isFunc: Array<BooleanArray>, cx: Int, cy: Int) {
        for (dy in -2..2) {
            for (dx in -2..2) {
                setFunc(modules, isFunc, cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
            }
        }
    }

    private fun drawFormatBits(modules: Array<BooleanArray>, mask: Int) {
        val size = modules.size
        val eccBitsM = 0b00 // ECC Level M
        val data = (eccBitsM shl 3) or mask
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412

        for (i in 0..5) modules[i][8] = getBit(bits, i)
        modules[7][8] = getBit(bits, 6)
        modules[8][8] = getBit(bits, 7)
        modules[8][7] = getBit(bits, 8)
        for (i in 9 until 15) modules[8][14 - i] = getBit(bits, i)

        for (i in 0 until 8) modules[8][size - 1 - i] = getBit(bits, i)
        for (i in 8 until 15) modules[size - 15 + i][8] = getBit(bits, i)
        modules[size - 8][8] = true
    }

    private fun drawCodewords(modules: Array<BooleanArray>, isFunc: Array<BooleanArray>, data: ByteArray) {
        val size = modules.size
        var bitIndex = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!isFunc[y][x] && bitIndex < data.size * 8) {
                        val b = data[bitIndex ushr 3].toInt() and 0xFF
                        modules[y][x] = ((b ushr (7 - (bitIndex and 7))) and 1) != 0
                        bitIndex++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyMask(modules: Array<BooleanArray>, isFunc: Array<BooleanArray>, mask: Int) {
        val size = modules.size
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (isFunc[y][x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> ((x / 3) + (y / 2)) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    7 -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                    else -> false
                }
                if (invert) modules[y][x] = !modules[y][x]
            }
        }
    }

    private fun computePenalty(modules: Array<BooleanArray>): Int {
        val size = modules.size
        var score = 0
        // Horizontal and vertical runs
        for (y in 0 until size) {
            var runLen = 1
            var color = modules[y][0]
            for (x in 1 until size) {
                if (modules[y][x] == color) {
                    runLen++
                    if (runLen == 5) score += 3 else if (runLen > 5) score += 1
                } else {
                    color = modules[y][x]
                    runLen = 1
                }
            }
        }
        for (x in 0 until size) {
            var runLen = 1
            var color = modules[0][x]
            for (y in 1 until size) {
                if (modules[y][x] == color) {
                    runLen++
                    if (runLen == 5) score += 3 else if (runLen > 5) score += 1
                } else {
                    color = modules[y][x]
                    runLen = 1
                }
            }
        }
        // 2x2 blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y][x]
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) {
                    score += 3
                }
            }
        }
        return score
    }

    private fun addEccAndInterleave(data: ByteArray, spec: VersionSpec): ByteArray {
        val blocks = mutableListOf<ByteArray>()
        val eccBlocks = mutableListOf<ByteArray>()
        val divisor = rsComputeDivisor(spec.ecCodewordsPerBlock)
        var offset = 0
        var maxDataLen = 0
        spec.blockCounts.forEach { (count, len) ->
            maxDataLen = maxOf(maxDataLen, len)
            repeat(count) {
                val block = data.copyOfRange(offset, offset + len)
                offset += len
                blocks.add(block)
                eccBlocks.add(rsComputeRemainder(block, divisor))
            }
        }
        val out = ByteArrayOutputStream()
        for (i in 0 until maxDataLen) {
            for (block in blocks) {
                if (i < block.size) out.write(block[i].toInt() and 0xFF)
            }
        }
        for (i in 0 until spec.ecCodewordsPerBlock) {
            for (ecc in eccBlocks) out.write(ecc[i].toInt() and 0xFF)
        }
        return out.toByteArray()
    }

    private fun rsComputeDivisor(degree: Int): ByteArray {
        val result = ByteArray(degree)
        result[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (j in result.indices) {
                result[j] = rsMultiply(result[j].toInt() and 0xFF, root).toByte()
                if (j + 1 < result.size) result[j] = (result[j].toInt() xor result[j + 1].toInt()).toByte()
            }
            root = rsMultiply(root, 0x02)
        }
        return result
    }

    private fun rsComputeRemainder(data: ByteArray, divisor: ByteArray): ByteArray {
        val result = ByteArray(divisor.size)
        for (b in data) {
            val factor = (b.toInt() xor result[0].toInt()) and 0xFF
            System.arraycopy(result, 1, result, 0, result.size - 1)
            result[result.size - 1] = 0
            for (i in divisor.indices) {
                result[i] = (result[i].toInt() xor rsMultiply(divisor[i].toInt() and 0xFF, factor)).toByte()
            }
        }
        return result
    }

    private fun rsMultiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z and 0xFF
    }

    private fun getBit(value: Int, index: Int): Boolean = ((value ushr index) and 1) != 0

    private class BitBuffer {
        private val out = ByteArrayOutputStream()
        private var current = 0
        private var bitCount = 0
        var length = 0
            private set

        fun append(value: Int, numBits: Int) {
            for (i in numBits - 1 downTo 0) {
                current = (current shl 1) or ((value ushr i) and 1)
                bitCount++
                length++
                if (bitCount == 8) {
                    out.write(current)
                    current = 0
                    bitCount = 0
                }
            }
        }

        fun toBytes(): ByteArray {
            if (bitCount > 0) {
                out.write(current shl (8 - bitCount))
                current = 0
                bitCount = 0
            }
            return out.toByteArray()
        }
    }
}
