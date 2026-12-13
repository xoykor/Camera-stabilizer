package br.com.a50os.procam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

class StabilizerAndDngTest {

    @Test
    fun stabilizerMesh_staysWithinBoundsUnderExtremeShakeAndHorizonLock() {
        val core = StabilizerCore()
        val verts = FloatArray(StabilizerCore.VERTEX_COUNT * 4)

        // Simula 500 Hz de IMU com tremor forte (±45°/s)
        var ts = 1_000_000_000L
        core.onAccelerometer(ts, 0f, 9.81f, 0f)
        for (i in 0 until 250) {
            ts += 2_000_000L
            val tSec = i * 0.002f
            val wx = 0.8f * sin(2f * Math.PI.toFloat() * 6f * tSec)
            val wy = 0.7f * sin(2f * Math.PI.toFloat() * 4f * tSec)
            val wz = 1.2f * sin(2f * Math.PI.toFloat() * 3f * tSec)
            core.onGyroscope(ts, wx, wy, wz)
        }

        core.computeStabilizedMesh(
            outVertices = verts,
            frameTimestampNs = ts - 10_000_000L,
            focalLengthMm = 3.93f,
            sensorWidthMm = 5.184f,
            sensorHeightMm = 3.888f,
            sensorOrientationDeg = 90,
            isFront = false,
            mirrorFront = true,
            zoomRatio = 1.0f,
            bufferWidth = 1920,
            bufferHeight = 1080,
            outputAspectPortrait = 1080f / 1920f,
            mode = StabilizationMode.HORIZON_LOCK,
            rollingShutterEnabled = true
        )

        for (i in 0 until StabilizerCore.VERTEX_COUNT) {
            val s = verts[i * 4 + 2]
            val t = verts[i * 4 + 3]
            assertTrue("s out of bounds: $s", s in 0.0f..1.0f)
            assertTrue("t out of bounds: $t", t in 0.0f..1.0f)
        }
    }

    @Test
    fun dngPatcher_fixesPurpleAsShotNeutralColorMatrixAndOpcodeList2() {
        // Monta um DNG sintético mínimo little-endian com as tags do A50
        val buf = ByteArray(2048)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        buf[0] = 'I'.code.toByte()
        buf[1] = 'I'.code.toByte()
        bb.putShort(2, 42)
        val ifdOff = 8
        bb.putInt(4, ifdOff)

        val numEntries = 10
        bb.putShort(ifdOff, numEntries.toShort())
        var dataCursor = ifdOff + 2 + numEntries * 12 + 4

        fun writeEntry(idx: Int, tag: Int, type: Int, count: Int, valOrOff: Int) {
            val e = ifdOff + 2 + idx * 12
            bb.putShort(e, tag.toShort())
            bb.putShort(e + 2, type.toShort())
            bb.putInt(e + 4, count)
            bb.putInt(e + 8, valOrOff)
        }

        writeEntry(0, 256, 4, 1, 5760) // ImageWidth
        writeEntry(1, 257, 4, 1, 4312) // ImageLength
        writeEntry(2, 273, 4, 1, 1024) // StripOffsets
        writeEntry(3, 274, 3, 1, 1)    // Orientation
        writeEntry(4, 278, 4, 1, 4312) // RowsPerStrip
        writeEntry(5, 279, 4, 1, 5760 * 4312 * 2) // StripByteCounts

        // BlackLevel = [0, 0, 0, 0]
        val blOff = dataCursor
        writeEntry(6, 50714, 5, 4, blOff)
        for (k in 0 until 4) {
            bb.putInt(blOff + k * 8, 0)
            bb.putInt(blOff + k * 8 + 4, 1)
        }
        dataCursor += 32

        // AsShotNeutral = [510/1024, 1024/1024, 600/1024]
        val asnOff = dataCursor
        writeEntry(7, 50728, 5, 3, asnOff)
        val asnNums = intArrayOf(510, 1024, 600)
        for (k in 0 until 3) {
            bb.putInt(asnOff + k * 8, asnNums[k])
            bb.putInt(asnOff + k * 8 + 4, 1024)
        }
        dataCursor += 24

        // ColorMatrix1 (D65)
        val cm1Off = dataCursor
        writeEntry(8, 50721, 10, 9, cm1Off)
        val cm1 = intArrayOf(661, -62, -110, -564, 1477, 77, -184, 445, 495)
        for (k in 0 until 9) {
            bb.putInt(cm1Off + k * 8, cm1[k])
            bb.putInt(cm1Off + k * 8 + 4, 1024)
        }
        dataCursor += 72

        // OpcodeList2 (big-endian) com (4312, 5760)
        val opOff = dataCursor
        writeEntry(9, 51009, 7, 24, opOff)
        val be = ByteBuffer.wrap(buf, opOff, 24).slice().order(ByteOrder.BIG_ENDIAN)
        be.putInt(0, 1)
        be.putInt(8, 4312)
        be.putInt(12, 5760)

        DngPatcher.patchSamsungTetraCellDng(
            buf = buf,
            validLen = buf.size,
            isBinned2x2 = true,
            isFront = false,
            extraBaselineEv = 0f,
            effectiveIso = 200,
            pixelsAlreadyWhiteBalanced = true
        )

        // Verifica AsShotNeutral = [1024, 1024, 1024]
        for (k in 0 until 3) {
            assertEquals(1024, bb.getInt(asnOff + k * 8))
        }
        // Verifica BlackLevel = 64
        assertEquals(64, bb.getInt(blOff))
        // Verifica OpcodeList2 GainMap = (2156, 2880)
        assertEquals(2156, be.getInt(8))
        assertEquals(2880, be.getInt(12))
    }
}
