package br.com.a50os.procam.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Quat(val w: Float, val x: Float, val y: Float, val z: Float) {
    fun normalized(): Quat {
        val n = sqrt(w * w + x * x + y * y + z * z)
        return if (n > 1e-6f) Quat(w / n, x / n, y / n, z / n) else IDENTITY
    }

    fun conjugate(): Quat = Quat(w, -x, -y, -z)

    operator fun times(o: Quat): Quat = Quat(
        w * o.w - x * o.x - y * o.y - z * o.z,
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w
    )

    fun rotateVec(vx: Float, vy: Float, vz: Float): FloatArray {
        val qx = x; val qy = y; val qz = z; val qw = w
        val tx = 2f * (qy * vz - qz * vy)
        val ty = 2f * (qz * vx - qx * vz)
        val tz = 2f * (qx * vy - qy * vx)
        return floatArrayOf(
            vx + qw * tx + (qy * tz - qz * ty),
            vy + qw * ty + (qz * tx - qx * tz),
            vz + qw * tz + (qx * ty - qy * tx)
        )
    }

    fun rotateVecInv(vx: Float, vy: Float, vz: Float): FloatArray {
        return conjugate().rotateVec(vx, vy, vz)
    }

    companion object {
        val IDENTITY = Quat(1f, 0f, 0f, 0f)

        fun slerp(a: Quat, bRaw: Quat, tRaw: Float): Quat {
            val t = tRaw.coerceIn(0f, 1f)
            var b = bRaw
            var dot = a.w * b.w + a.x * b.x + a.y * b.y + a.z * b.z
            if (dot < 0f) {
                b = Quat(-b.w, -b.x, -b.y, -b.z)
                dot = -dot
            }
            if (dot > 0.9995f) {
                return Quat(
                    a.w + t * (b.w - a.w),
                    a.x + t * (b.x - a.x),
                    a.y + t * (b.y - a.y),
                    a.z + t * (b.z - a.z)
                ).normalized()
            }
            val theta0 = acos(dot.coerceIn(-1f, 1f))
            val theta = theta0 * t
            val sinTheta = sin(theta)
            val sinTheta0 = sin(theta0)
            val s0 = cos(theta) - dot * sinTheta / sinTheta0
            val s1 = sinTheta / sinTheta0
            return Quat(
                s0 * a.w + s1 * b.w,
                s0 * a.x + s1 * b.x,
                s0 * a.y + s1 * b.y,
                s0 * a.z + s1 * b.z
            ).normalized()
        }
    }
}

/**
 * Núcleo matemático puro de estabilização SO(3) + One-Euro + Trava de Horizonte + Rolling Shutter.
 * Sem dependências Android para permitir testes unitários diretos na JVM.
 */
class StabilizerCore {

    companion object {
        const val GRID_COLS = 8
        const val GRID_ROWS = 8
        const val VERTEX_COUNT = (GRID_COLS + 1) * (GRID_ROWS + 1)
        const val RING_CAPACITY = 512
        const val ROLLING_SHUTTER_READOUT_NS = 14_000_000L
    }

    private val lock = Any()

    // Estado AHRS (device -> world)
    private var qWorld = Quat.IDENTITY
    private var lastGyroTsNs = 0L
    private var accX = 0f
    private var accY = 9.81f
    private var accZ = 0f
    private var hasAcc = false
    private var ahrsInitialized = false

    // Ring buffer de orientações
    private val ringTs = LongArray(RING_CAPACITY)
    private val ringQw = FloatArray(RING_CAPACITY)
    private val ringQx = FloatArray(RING_CAPACITY)
    private val ringQy = FloatArray(RING_CAPACITY)
    private val ringQz = FloatArray(RING_CAPACITY)
    private val ringOmega = FloatArray(RING_CAPACITY)
    private var ringHead = 0
    private var ringCount = 0

    // Estado do filtro One-Euro na câmera virtual
    private var qSmooth = Quat.IDENTITY
    private var hasSmooth = false
    private var lastFrameTsNs = 0L
    private var lastMode: StabilizationMode? = null
    private var filteredOmega = 0f

    // Métricas ao vivo
    @Volatile var horizonRollDeg: Float = 0f
        private set
    @Volatile var currentOmegaRadS: Float = 0f
        private set
    @Volatile var imuRateHz: Int = 0
        private set

    private var rateWindowStartNs = 0L
    private var rateSampleCount = 0

    var imuLatencyOffsetNs: Long = 0L

    fun reset() {
        synchronized(lock) {
            qWorld = Quat.IDENTITY
            lastGyroTsNs = 0L
            hasAcc = false
            ahrsInitialized = false
            ringHead = 0
            ringCount = 0
            qSmooth = Quat.IDENTITY
            hasSmooth = false
            lastFrameTsNs = 0L
            lastMode = null
            filteredOmega = 0f
            horizonRollDeg = 0f
            currentOmegaRadS = 0f
            imuRateHz = 0
            rateWindowStartNs = 0L
            rateSampleCount = 0
        }
    }

    fun onAccelerometer(timestampNs: Long, ax: Float, ay: Float, az: Float) {
        synchronized(lock) {
            accX = ax
            accY = ay
            accZ = az
            hasAcc = true

            if (!ahrsInitialized) {
                val norm = sqrt(ax * ax + ay * ay + az * az)
                if (norm > 1f) {
                    val gx = ax / norm
                    val gy = ay / norm
                    val gz = az / norm
                    // Alinha vetor gravidade do dispositivo com (0, 0, 1) do mundo
                    qWorld = quatFromTwoVectors(gx, gy, gz, 0f, 0f, 1f)
                    ahrsInitialized = true
                    pushRing(timestampNs, qWorld, 0f)
                }
            }
        }
    }

    fun onGyroscope(timestampNs: Long, wx: Float, wy: Float, wz: Float) {
        synchronized(lock) {
            if (rateWindowStartNs == 0L) rateWindowStartNs = timestampNs
            rateSampleCount++
            val elapsedNs = timestampNs - rateWindowStartNs
            if (elapsedNs >= 500_000_000L) {
                imuRateHz = ((rateSampleCount * 1_000_000_000L) / elapsedNs).toInt()
                rateSampleCount = 0
                rateWindowStartNs = timestampNs
            }

            if (lastGyroTsNs == 0L || timestampNs <= lastGyroTsNs) {
                lastGyroTsNs = timestampNs
                if (!ahrsInitialized) {
                    ahrsInitialized = true
                }
                pushRing(timestampNs, qWorld, 0f)
                return
            }

            val dt = ((timestampNs - lastGyroTsNs) * 1e-9f).coerceIn(0.0001f, 0.05f)
            lastGyroTsNs = timestampNs

            var cx = wx
            var cy = wy
            var cz = wz

            // Fusão complementar com acelerômetro para eliminar drift de pitch/roll
            if (hasAcc) {
                val accNorm = sqrt(accX * accX + accY * accY + accZ * accZ)
                if (abs(accNorm - 9.81f) < 2.5f && accNorm > 1e-3f) {
                    val ax = accX / accNorm
                    val ay = accY / accNorm
                    val az = accZ / accNorm
                    // Gravidade esperada no frame do dispositivo: R(qWorld)^T * (0, 0, 1)
                    val expG = qWorld.rotateVecInv(0f, 0f, 1f)
                    // Erro = expG x acc_meas (em frame do dispositivo)
                    val ex = expG[1] * az - expG[2] * ay
                    val ey = expG[2] * ax - expG[0] * az
                    val ez = expG[0] * ay - expG[1] * ax
                    val kp = 1.5f
                    cx -= kp * ex
                    cy -= kp * ey
                    cz -= kp * ez
                }
            }

            // Integração exata do quatérnio: q_new = q * exp(0.5 * omega * dt)
            val omegaMag = sqrt(wx * wx + wy * wy + wz * wz)
            val corrMag = sqrt(cx * cx + cy * cy + cz * cz)
            if (corrMag > 1e-7f) {
                val halfAngle = 0.5f * corrMag * dt
                val s = sin(halfAngle) / corrMag
                val dq = Quat(cos(halfAngle), cx * s, cy * s, cz * s)
                qWorld = (qWorld * dq).normalized()
            }

            // Extrai roll do horizonte a partir da gravidade no frame do dispositivo
            val gDev = qWorld.rotateVecInv(0f, 0f, 1f)
            horizonRollDeg = Math.toDegrees(atan2(gDev[0].toDouble(), gDev[1].toDouble())).toFloat()
            currentOmegaRadS = currentOmegaRadS * 0.85f + omegaMag * 0.15f

            pushRing(timestampNs, qWorld, omegaMag)
        }
    }

    private fun pushRing(ts: Long, q: Quat, omega: Float) {
        val idx = ringHead
        ringTs[idx] = ts
        ringQw[idx] = q.w
        ringQx[idx] = q.x
        ringQy[idx] = q.y
        ringQz[idx] = q.z
        ringOmega[idx] = omega
        ringHead = (ringHead + 1) % RING_CAPACITY
        if (ringCount < RING_CAPACITY) ringCount++
    }

    fun sampleOrientationAt(timestampNs: Long): Quat {
        synchronized(lock) {
            if (ringCount == 0) return qWorld
            val oldestIdx = if (ringCount < RING_CAPACITY) 0 else ringHead
            val newestIdx = (ringHead - 1 + RING_CAPACITY) % RING_CAPACITY

            if (timestampNs <= ringTs[oldestIdx]) {
                return Quat(ringQw[oldestIdx], ringQx[oldestIdx], ringQy[oldestIdx], ringQz[oldestIdx])
            }
            if (timestampNs >= ringTs[newestIdx]) {
                return Quat(ringQw[newestIdx], ringQx[newestIdx], ringQy[newestIdx], ringQz[newestIdx])
            }

            var lo = 0
            var hi = ringCount - 1
            while (lo + 1 < hi) {
                val mid = (lo + hi) ushr 1
                val realMid = (oldestIdx + mid) % RING_CAPACITY
                if (ringTs[realMid] <= timestampNs) lo = mid else hi = mid
            }
            val i0 = (oldestIdx + lo) % RING_CAPACITY
            val i1 = (oldestIdx + hi) % RING_CAPACITY
            val t0 = ringTs[i0]
            val t1 = ringTs[i1]
            val frac = if (t1 > t0) ((timestampNs - t0).toFloat() / (t1 - t0).toFloat()).coerceIn(0f, 1f) else 0f
            val q0 = Quat(ringQw[i0], ringQx[i0], ringQy[i0], ringQz[i0])
            val q1 = Quat(ringQw[i1], ringQx[i1], ringQy[i1], ringQz[i1])
            return Quat.slerp(q0, q1, frac)
        }
    }

    fun getPeakAngularSpeedBetween(startNs: Long, endNs: Long): Float {
        synchronized(lock) {
            if (ringCount == 0) return currentOmegaRadS
            var peak = 0f
            var found = false
            val oldestIdx = if (ringCount < RING_CAPACITY) 0 else ringHead
            for (k in 0 until ringCount) {
                val idx = (oldestIdx + k) % RING_CAPACITY
                val ts = ringTs[idx]
                if (ts in startNs..endNs) {
                    if (ringOmega[idx] > peak) peak = ringOmega[idx]
                    found = true
                }
            }
            return if (found) peak else currentOmegaRadS
        }
    }

    /**
     * Gera a malha 8x8 (81 vértices: x, y, s, t) já compensada para estabilização 3D,
     * trava de horizonte (se ativo), zoom e rolling shutter, garantindo zero bordas pretas.
     */
    fun computeStabilizedMesh(
        outVertices: FloatArray,
        frameTimestampNs: Long,
        focalLengthMm: Float,
        sensorWidthMm: Float,
        sensorHeightMm: Float,
        sensorOrientationDeg: Int,
        isFront: Boolean,
        mirrorFront: Boolean,
        zoomRatio: Float,
        bufferWidth: Int,
        bufferHeight: Int,
        outputAspectPortrait: Float, // width / height em retrato (ex: 1080/1920 = 0.5625)
        mode: StabilizationMode,
        rollingShutterEnabled: Boolean,
        stMatrixHasRotation: Boolean = true
    ) {
        val zSign = if (isFront) 1f else -1f
        val safeZoom = zoomRatio.coerceAtLeast(1f)
        val sensorAspect = (sensorWidthMm / sensorHeightMm.coerceAtLeast(0.1f)).coerceAtLeast(0.1f)
        val bufAspect = if (bufferWidth > 0 && bufferHeight > 0) {
            bufferWidth.toFloat() / bufferHeight.toFloat()
        } else {
            sensorAspect
        }
        val effSensorW = if (bufAspect >= sensorAspect) sensorWidthMm else sensorHeightMm * bufAspect
        val effSensorH = if (bufAspect >= sensorAspect) sensorWidthMm / bufAspect else sensorHeightMm
        // Sensor físico tem width > height (landscape). Em retrato, eixo X = height, eixo Y = width.
        val tanHalfFovX = ((effSensorH * 0.5f) / focalLengthMm.coerceAtLeast(0.5f)) / safeZoom
        val tanHalfFovY = ((effSensorW * 0.5f) / focalLengthMm.coerceAtLeast(0.5f)) / safeZoom

        // Ajusta escala caso o aspect ratio de saída difira do buffer retrato
        val bufPortraitAspect = if (bufferWidth > 0 && bufferHeight > 0) {
            bufferHeight.toFloat() / bufferWidth.toFloat()
        } else {
            outputAspectPortrait
        }
        val aspectScaleX = (outputAspectPortrait / bufPortraitAspect).coerceAtMost(1f)
        val aspectScaleY = (bufPortraitAspect / outputAspectPortrait).coerceAtMost(1f)

        val effCropX = mode.cropScale * aspectScaleX
        val effCropY = mode.cropScale * aspectScaleY

        val targetTs = frameTimestampNs + imuLatencyOffsetNs
        val qActual = sampleOrientationAt(targetTs)

        val qSmoothClamped: Quat
        if (mode == StabilizationMode.OFF) {
            qSmooth = qActual
            hasSmooth = false
            lastMode = mode
            lastFrameTsNs = frameTimestampNs
            qSmoothClamped = qActual
        } else {
            val dt = if (lastFrameTsNs > 0L && frameTimestampNs > lastFrameTsNs) {
                ((frameTimestampNs - lastFrameTsNs) * 1e-9f).coerceIn(0.004f, 0.25f)
            } else {
                0.033f
            }
            val resetNeeded = !hasSmooth || lastMode != mode || lastFrameTsNs == 0L ||
                (frameTimestampNs - lastFrameTsNs) > 250_000_000L
            lastFrameTsNs = frameTimestampNs
            lastMode = mode

            val qTarget = if (mode.lockHorizon) computeHorizonLockedTarget(qActual, isFront) else qActual
            if (resetNeeded) {
                qSmooth = qTarget
                hasSmooth = true
                filteredOmega = 0f
            } else {
                val omega = currentOmegaRadS
                filteredOmega = filteredOmega * 0.7f + omega * 0.3f
                val fc = mode.fcMinHz + mode.beta * filteredOmega
                val alpha = 1f / (1f + 1f / (2f * PI.toFloat() * fc * dt))
                qSmooth = Quat.slerp(qSmooth, qTarget, alpha)
            }

            // Clamp de segurança para garantir ZERO bordas pretas
            val qRel = (qActual.conjugate() * qSmooth).normalized()
            val tSafe = findSafeSlerpFactor(qRel, tanHalfFovX, tanHalfFovY, effCropX, effCropY, zSign)
            if (tSafe < 0.999f) {
                val qRelSafe = Quat.slerp(Quat.IDENTITY, qRel, tSafe)
                qSmoothClamped = (qActual * qRelSafe).normalized()
                qSmooth = Quat.slerp(qSmooth, qSmoothClamped, 0.45f)
            } else {
                qSmoothClamped = qSmooth
            }
        }

        val qRelCenter = (qActual.conjugate() * qSmoothClamped).normalized()

        var vIdx = 0
        for (row in 0..GRID_ROWS) {
            val vOut = 1f - 2f * (row.toFloat() / GRID_ROWS.toFloat()) // +1 (topo) .. -1 (base)
            for (col in 0..GRID_COLS) {
                val uOut = -1f + 2f * (col.toFloat() / GRID_COLS.toFloat()) // -1 (esq) .. +1 (dir)

                val qRelVertex = if (mode != StabilizationMode.OFF && rollingShutterEnabled) {
                    val rowFrac = if (sensorOrientationDeg == 90) {
                        (1f - uOut) * 0.5f
                    } else {
                        (1f + uOut) * 0.5f
                    }
                    val colTs = targetTs + ((rowFrac - 0.5f) * ROLLING_SHUTTER_READOUT_NS).toLong()
                    val qRow = sampleOrientationAt(colTs)
                    (qRow.conjugate() * qSmoothClamped).normalized()
                } else {
                    qRelCenter
                }

                val uIn: Float
                val vIn: Float
                if (mode == StabilizationMode.OFF) {
                    uIn = uOut * aspectScaleX
                    vIn = vOut * aspectScaleY
                } else {
                    val dx = uOut * tanHalfFovX * effCropX
                    val dy = vOut * tanHalfFovY * effCropY
                    val dActual = qRelVertex.rotateVec(dx, dy, zSign)
                    val denom = (zSign * dActual[2]).coerceAtLeast(0.1f)
                    uIn = ((dActual[0] / denom) / tanHalfFovX).coerceIn(-0.998f, 0.998f)
                    vIn = ((dActual[1] / denom) / tanHalfFovY).coerceIn(-0.998f, 0.998f)
                }

                // Converte (uIn, vIn) em retrato para UV antes da stMatrix
                val s: Float
                val t: Float
                if (stMatrixHasRotation) {
                    s = 0.5f + 0.5f * uIn
                    t = 0.5f + 0.5f * vIn
                } else if (isFront) {
                    s = 0.5f + 0.5f * vIn
                    t = if (mirrorFront) 0.5f + 0.5f * uIn else 0.5f - 0.5f * uIn
                } else {
                    s = 0.5f - 0.5f * vIn
                    t = 0.5f + 0.5f * uIn
                }

                outVertices[vIdx++] = uOut
                outVertices[vIdx++] = vOut
                outVertices[vIdx++] = s.coerceIn(0f, 1f)
                outVertices[vIdx++] = t.coerceIn(0f, 1f)
            }
        }
    }

    private fun findSafeSlerpFactor(
        qRel: Quat,
        tanX: Float,
        tanY: Float,
        cropX: Float,
        cropY: Float,
        zSign: Float
    ): Float {
        if (isWithinBounds(qRel, tanX, tanY, cropX, cropY, zSign)) return 1f
        var lo = 0f
        var hi = 1f
        repeat(10) {
            val mid = 0.5f * (lo + hi)
            val qTest = Quat.slerp(Quat.IDENTITY, qRel, mid)
            if (isWithinBounds(qTest, tanX, tanY, cropX, cropY, zSign)) lo = mid else hi = mid
        }
        return lo
    }

    private fun isWithinBounds(
        qRel: Quat,
        tanX: Float,
        tanY: Float,
        cropX: Float,
        cropY: Float,
        zSign: Float
    ): Boolean {
        val pts = floatArrayOf(
            -1f, -1f, 0f, -1f, 1f, -1f,
            -1f,  0f,          1f,  0f,
            -1f,  1f, 0f,  1f, 1f,  1f
        )
        for (i in 0 until 8) {
            val u = pts[i * 2]
            val v = pts[i * 2 + 1]
            val d = qRel.rotateVec(u * tanX * cropX, v * tanY * cropY, zSign)
            val z = zSign * d[2]
            if (z <= 0.1f) return false
            val uIn = (d[0] / z) / tanX
            val vIn = (d[1] / z) / tanY
            if (abs(uIn) > 0.992f || abs(vIn) > 0.992f) return false
        }
        return true
    }

    private fun computeHorizonLockedTarget(qActual: Quat, isFront: Boolean): Quat {
        val zLocal = if (isFront) 1f else -1f
        val fwd = qActual.rotateVec(0f, 0f, zLocal)
        // Se apontando quase verticalmente para cima/baixo, evita singularidade de gimbal
        val absZ = abs(fwd[2])
        if (absZ > 0.92f) {
            val blend = ((1f - absZ) / 0.08f).coerceIn(0f, 1f)
            val leveled = buildCameraQuatFromForwardAndUp(fwd, floatArrayOf(0f, 0f, 1f), isFront)
            return Quat.slerp(qActual, leveled, blend)
        }
        return buildCameraQuatFromForwardAndUp(fwd, floatArrayOf(0f, 0f, 1f), isFront)
    }

    private fun buildCameraQuatFromForwardAndUp(fwd: FloatArray, worldUp: FloatArray, isFront: Boolean): Quat {
        // Eixo Z local aponta para -fwd (traseira) ou +fwd (frontal)
        val zx = if (isFront) fwd[0] else -fwd[0]
        val zy = if (isFront) fwd[1] else -fwd[1]
        val zz = if (isFront) fwd[2] else -fwd[2]

        // Eixo X local = normalize(worldUp x Z) se traseira? Não: direita da câmera = fwd x worldUp
        var rx = fwd[1] * worldUp[2] - fwd[2] * worldUp[1]
        var ry = fwd[2] * worldUp[0] - fwd[0] * worldUp[2]
        var rz = fwd[0] * worldUp[1] - fwd[1] * worldUp[0]
        val rLen = sqrt(rx * rx + ry * ry + rz * rz)
        if (rLen < 1e-5f) return qWorld
        rx /= rLen; ry /= rLen; rz /= rLen

        // Eixo Y local (topo do aparelho) = Z x X
        val ux = zy * rz - zz * ry
        val uy = zz * rx - zx * rz
        val uz = zx * ry - zy * rx

        // Matriz de rotação [R | U | Z] -> quatérnio
        return quatFromRotationMatrix(
            rx, ux, zx,
            ry, uy, zy,
            rz, uz, zz
        )
    }

    private fun quatFromRotationMatrix(
        m00: Float, m01: Float, m02: Float,
        m10: Float, m11: Float, m12: Float,
        m20: Float, m21: Float, m22: Float
    ): Quat {
        val trace = m00 + m11 + m22
        return if (trace > 0f) {
            val s = sqrt(trace + 1f) * 2f
            Quat(0.25f * s, (m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s)
        } else if (m00 > m11 && m00 > m22) {
            val s = sqrt(1f + m00 - m11 - m22) * 2f
            Quat((m21 - m12) / s, 0.25f * s, (m01 + m10) / s, (m02 + m20) / s)
        } else if (m11 > m22) {
            val s = sqrt(1f + m11 - m00 - m22) * 2f
            Quat((m02 - m20) / s, (m01 + m10) / s, 0.25f * s, (m12 + m21) / s)
        } else {
            val s = sqrt(1f + m22 - m00 - m11) * 2f
            Quat((m10 - m01) / s, (m02 + m20) / s, (m12 + m21) / s, 0.25f * s)
        }.normalized()
    }

    private fun quatFromTwoVectors(ux: Float, uy: Float, uz: Float, vx: Float, vy: Float, vz: Float): Quat {
        val dot = (ux * vx + uy * vy + uz * vz).coerceIn(-1f, 1f)
        if (dot > 0.9999f) return Quat.IDENTITY
        if (dot < -0.9999f) {
            var ax = 1f; var ay = 0f; var az = 0f
            if (abs(ux) > 0.9f) { ax = 0f; ay = 1f }
            val cx = uy * az - uz * ay
            val cy = uz * ax - ux * az
            val cz = ux * ay - uy * ax
            val len = sqrt(cx * cx + cy * cy + cz * cz).coerceAtLeast(1e-6f)
            return Quat(0f, cx / len, cy / len, cz / len)
        }
        val cx = uy * vz - uz * vy
        val cy = uz * vx - ux * vz
        val cz = ux * vy - uy * vx
        return Quat(1f + dot, cx, cy, cz).normalized()
    }
}

class ImuStabilizerEngine(
    context: Context,
    private val onTelemetry: (horizonDeg: Float, omegaRadS: Float, rateHz: Int) -> Unit
) : SensorEventListener {

    val core = StabilizerCore()

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroUncal = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
    private val gyroCal = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var imuThread: HandlerThread? = null
    private var imuHandler: Handler? = null
    private var lastTelemetryMs = 0L

    fun start() {
        if (imuThread != null) return
        val thread = HandlerThread("ImuStabilizerThread", Process.THREAD_PRIORITY_URGENT_AUDIO).apply { start() }
        val handler = Handler(thread.looper)
        imuThread = thread
        imuHandler = handler

        val gyro = gyroUncal ?: gyroCal
        gyro?.let { registerSensorSafe(it, handler) }
        accel?.let { registerSensorSafe(it, handler) }
    }

    private fun registerSensorSafe(sensor: Sensor, handler: Handler) {
        try {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST, handler)
        } catch (_: SecurityException) {
            sensorManager.registerListener(this, sensor, 5_000, handler)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        imuThread?.quitSafely()
        imuThread = null
        imuHandler = null
        core.reset()
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                core.onAccelerometer(event.timestamp, event.values[0], event.values[1], event.values[2])
            }
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> {
                val wx = event.values[0] - event.values[3]
                val wy = event.values[1] - event.values[4]
                val wz = event.values[2] - event.values[5]
                core.onGyroscope(event.timestamp, wx, wy, wz)
                maybeEmitTelemetry()
            }
            Sensor.TYPE_GYROSCOPE -> {
                core.onGyroscope(event.timestamp, event.values[0], event.values[1], event.values[2])
                maybeEmitTelemetry()
            }
        }
    }

    private fun maybeEmitTelemetry() {
        val now = System.currentTimeMillis()
        if (now - lastTelemetryMs >= 50L) {
            lastTelemetryMs = now
            onTelemetry(core.horizonRollDeg, core.currentOmegaRadS, core.imuRateHz)
        }
    }

    /**
     * Aguarda até o tremor cair abaixo de [thresholdRadS] (ou até [maxWaitMs]) antes de disparar foto.
     */
    fun waitForLowShake(
        handler: Handler,
        maxWaitMs: Long = 350L,
        thresholdRadS: Float = 0.14f,
        onReady: () -> Unit
    ) {
        val startMs = System.currentTimeMillis()
        val checker = object : Runnable {
            override fun run() {
                val elapsed = System.currentTimeMillis() - startMs
                if (core.currentOmegaRadS <= thresholdRadS || elapsed >= maxWaitMs) {
                    onReady()
                } else {
                    handler.postDelayed(this, 16L)
                }
            }
        }
        handler.post(checker)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
