package br.com.a50os.procam.camera

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Corrige o cabeçalho TIFF/DNG gerado pelo DngCreator para o sensor Samsung TetraCell 2x2 binned
 * e corrige o bug de RAW roxo/magenta do libexynoscamera3.so (que entrega pixels já balanceados
 * mas grava AsShotNeutral não-balanceado).
 */
object DngPatcher {

    fun patchSamsungTetraCellDng(
        buf: ByteArray,
        validLen: Int,
        isBinned2x2: Boolean,
        isFront: Boolean,
        extraBaselineEv: Float,
        effectiveIso: Int,
        pixelsAlreadyWhiteBalanced: Boolean
    ): Int {
        if (validLen < 64) return validLen
        if (buf[0] != 'I'.code.toByte() || buf[1] != 'I'.code.toByte()) return validLen

        val bb = ByteBuffer.wrap(buf, 0, validLen).order(ByteOrder.LITTLE_ENDIAN)
        if ((bb.getShort(2).toInt() and 0xFFFF) != 42) return validLen

        val ifd0Off = bb.getInt(4)
        if (ifd0Off <= 0 || ifd0Off + 2 >= validLen) return validLen
        val numEntries = bb.getShort(ifd0Off).toInt() and 0xFFFF
        if (ifd0Off + 2 + numEntries * 12 > validLen) return validLen

        var origW = 0
        var origH = 0
        var firstStripOff = 0

        for (i in 0 until numEntries) {
            val eOff = ifd0Off + 2 + i * 12
            val tag = bb.getShort(eOff).toInt() and 0xFFFF
            val count = bb.getInt(eOff + 4)
            val valOff = bb.getInt(eOff + 8)
            when (tag) {
                256 -> origW = valOff
                257 -> origH = valOff
                273 -> {
                    firstStripOff = if (count == 1) {
                        valOff
                    } else if (valOff > 0 && valOff + 4 <= validLen) {
                        bb.getInt(valOff)
                    } else {
                        0
                    }
                }
            }
        }

        if (origW <= 0 || origH <= 0 || firstStripOff <= 0) return validLen

        val wNew = if (isBinned2x2) origW / 2 else origW
        val hNew = if (isBinned2x2) origH / 2 else origH
        val rawByteSize = wNew * hNew * 2
        val orientShort = (if (isFront) 8 else 6).toShort()

        for (i in 0 until numEntries) {
            val eOff = ifd0Off + 2 + i * 12
            val tag = bb.getShort(eOff).toInt() and 0xFFFF
            val type = bb.getShort(eOff + 2).toInt() and 0xFFFF
            val count = bb.getInt(eOff + 4)
            val valOff = bb.getInt(eOff + 8)

            when (tag) {
                256 -> bb.putInt(eOff + 8, wNew) // ImageWidth
                257 -> bb.putInt(eOff + 8, hNew) // ImageLength
                273 -> { // StripOffsets -> 1 único strip contíguo
                    bb.putInt(eOff + 4, 1)
                    bb.putInt(eOff + 8, firstStripOff)
                }
                274 -> { // Orientation
                    bb.putShort(eOff + 8, orientShort)
                }
                278 -> { // RowsPerStrip
                    bb.putInt(eOff + 4, 1)
                    bb.putInt(eOff + 8, hNew)
                }
                279 -> { // StripByteCounts
                    bb.putInt(eOff + 4, 1)
                    bb.putInt(eOff + 8, rawByteSize)
                }
                34855 -> { // ISOSpeedRatings
                    if (effectiveIso > 0 && type == 3 && count == 1) {
                        bb.putShort(eOff + 8, effectiveIso.coerceIn(40, 65535).toShort())
                    }
                }
                50714 -> { // BlackLevel (4 RATIONALs) -> corrige 0 para pedestal óptico 64 do ADC 10-bit
                    if (type == 5 && count >= 4 && valOff > 0 && valOff + 32 <= validLen) {
                        if (bb.getInt(valOff) == 0) {
                            for (k in 0 until 4) {
                                bb.putInt(valOff + k * 8, 64)
                                bb.putInt(valOff + k * 8 + 4, 1)
                            }
                        }
                    }
                }
                50719 -> { // DefaultCropOrigin
                    if (type == 4 && count == 2 && valOff > 0 && valOff + 8 <= validLen) {
                        bb.putInt(valOff, 4)
                        bb.putInt(valOff + 4, 4)
                    }
                }
                50720 -> { // DefaultCropSize
                    if (type == 4 && count == 2 && valOff > 0 && valOff + 8 <= validLen) {
                        bb.putInt(valOff, (wNew - 8).coerceAtLeast(1))
                        bb.putInt(valOff + 4, (hNew - 8).coerceAtLeast(1))
                    }
                }
                50721 -> { // ColorMatrix1 (D65) -> normaliza linhas quando pixels já vêm balanceados
                    if (pixelsAlreadyWhiteBalanced && type == 10 && count == 9 && valOff > 0 && valOff + 72 <= validLen) {
                        normalizeColorMatrixForBalancedRaw(bb, valOff, 0.95047, 1.0, 1.08883)
                    }
                }
                50722 -> { // ColorMatrix2 (StdA) -> normaliza linhas quando pixels já vêm balanceados
                    if (pixelsAlreadyWhiteBalanced && type == 10 && count == 9 && valOff > 0 && valOff + 72 <= validLen) {
                        normalizeColorMatrixForBalancedRaw(bb, valOff, 1.09850, 1.0, 0.35585)
                    }
                }
                50728 -> { // AsShotNeutral -> [1, 1, 1] quando pixels já vêm balanceados pelo ISP/HAL
                    if (pixelsAlreadyWhiteBalanced && type == 5 && count == 3 && valOff > 0 && valOff + 24 <= validLen) {
                        for (k in 0 until 3) {
                            bb.putInt(valOff + k * 8, 1024)
                            bb.putInt(valOff + k * 8 + 4, 1024)
                        }
                    }
                }
                50730 -> { // BaselineExposure (SRATIONAL)
                    if (type == 10 && count == 1 && valOff > 0 && valOff + 8 <= validLen && extraBaselineEv > 0.04f) {
                        val curNum = bb.getInt(valOff)
                        val curDen = bb.getInt(valOff + 4).let { if (it == 0) 100 else it }
                        val curEv = curNum.toFloat() / curDen.toFloat()
                        val newEv = (curEv + extraBaselineEv).coerceIn(-4.0f, 6.0f)
                        bb.putInt(valOff, (newEv * 100f).roundToInt())
                        bb.putInt(valOff + 4, 100)
                    }
                }
                50829 -> { // ActiveArea (top, left, bottom, right)
                    if (type == 4 && count == 4 && valOff > 0 && valOff + 16 <= validLen) {
                        bb.putInt(valOff, 0)
                        bb.putInt(valOff + 4, 0)
                        bb.putInt(valOff + 8, hNew)
                        bb.putInt(valOff + 12, wNew)
                    }
                }
                51009 -> { // OpcodeList2 (Big-Endian) -> corrige limites (origH, origW) do GainMap para (hNew, wNew)
                    if (isBinned2x2 && count >= 16 && valOff > 0 && valOff + count <= validLen) {
                        val be = ByteBuffer.wrap(buf, valOff, count).slice().order(ByteOrder.BIG_ENDIAN)
                        for (pos in 0..(count - 8)) {
                            if (be.getInt(pos) == origH && be.getInt(pos + 4) == origW) {
                                be.putInt(pos, hNew)
                                be.putInt(pos + 4, wNew)
                            }
                        }
                    }
                }
            }
        }

        return minOf(validLen, firstStripOff + rawByteSize)
    }

    private fun normalizeColorMatrixForBalancedRaw(
        bb: ByteBuffer,
        valOff: Int,
        xyzX: Double,
        xyzY: Double,
        xyzZ: Double
    ) {
        val m = DoubleArray(9)
        for (k in 0 until 9) {
            val num = bb.getInt(valOff + k * 8).toDouble()
            val den = bb.getInt(valOff + k * 8 + 4).let { if (it == 0) 1024 else it }.toDouble()
            m[k] = num / den
        }
        for (row in 0 until 3) {
            val r0 = m[row * 3]
            val r1 = m[row * 3 + 1]
            val r2 = m[row * 3 + 2]
            val rowDot = r0 * xyzX + r1 * xyzY + r2 * xyzZ
            if (kotlin.math.abs(rowDot) > 0.05) {
                val scale = 1.0 / rowDot
                for (col in 0 until 3) {
                    val idx = row * 3 + col
                    bb.putInt(valOff + idx * 8, (m[idx] * scale * 1024.0).roundToInt())
                    bb.putInt(valOff + idx * 8 + 4, 1024)
                }
            }
        }
    }
}
