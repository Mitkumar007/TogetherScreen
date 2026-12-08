package com.togetherscreen.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class RelayVideoHelper(
    private val queuedBytesProvider: () -> Long,
    private val sendBinary: (ByteArray) -> Unit
) : VideoSink {

    private val encoderExecutor = Executors.newSingleThreadExecutor()
    private val encodingBusy = AtomicBoolean(false)
    @Volatile
    private var lastSentAtMs = 0L
    @Volatile
    var enabled: Boolean = false

    override fun onFrame(frame: VideoFrame) {
        if (!enabled) return
        val now = SystemClock.uptimeMillis()
        if (now - lastSentAtMs < 180L) return
        if (queuedBytesProvider() > 220_000L) return
        if (!encodingBusy.compareAndSet(false, true)) return

        val i420 = frame.buffer.toI420()
        if (i420 == null) {
            encodingBusy.set(false)
            return
        }
        val rotationSteps = ((frame.rotation / 90) and 0x03).toByte()
        lastSentAtMs = now

        encoderExecutor.execute {
            try {
                val width = i420.width
                val height = i420.height
                val nv21 = i420ToNv21(i420)
                val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
                val out = ByteArrayOutputStream(65_536)
                out.write(FRAME_TYPE_VIDEO.toInt())
                out.write(rotationSteps.toInt())
                yuv.compressToJpeg(Rect(0, 0, width, height), 48, out)
                sendBinary(out.toByteArray())
            } catch (_: Exception) {
            } finally {
                i420.release()
                encodingBusy.set(false)
            }
        }
    }

    fun shutdown() {
        enabled = false
        encoderExecutor.shutdownNow()
    }

    private fun i420ToNv21(i420: VideoFrame.I420Buffer): ByteArray {
        val width = i420.width
        val height = i420.height
        val ySize = width * height
        val uvWidth = (width + 1) / 2
        val uvHeight = (height + 1) / 2
        val nv21 = ByteArray(ySize + uvWidth * uvHeight * 2)

        copyPlane(i420.dataY, i420.strideY, width, height, nv21, 0, 1)

        val uBuf = i420.dataU
        val vBuf = i420.dataV
        val strideU = i420.strideU
        val strideV = i420.strideV
        var outIndex = ySize
        for (row in 0 until uvHeight) {
            val uRowOffset = row * strideU
            val vRowOffset = row * strideV
            for (col in 0 until uvWidth) {
                nv21[outIndex++] = vBuf.get(vRowOffset + col)
                nv21[outIndex++] = uBuf.get(uRowOffset + col)
            }
        }
        return nv21
    }

    private fun copyPlane(
        src: ByteBuffer,
        stride: Int,
        width: Int,
        height: Int,
        dst: ByteArray,
        offset: Int,
        pixelStride: Int
    ) {
        var pos = offset
        val rowBytes = ByteArray(width)
        for (row in 0 until height) {
            src.position(row * stride)
            src.get(rowBytes, 0, width)
            if (pixelStride == 1) {
                System.arraycopy(rowBytes, 0, dst, pos, width)
                pos += width
            } else {
                for (col in 0 until width) {
                    dst[pos] = rowBytes[col]
                    pos += pixelStride
                }
            }
        }
    }

    companion object {
        const val FRAME_TYPE_VIDEO: Byte = 0x01

        fun decodeFrame(packet: ByteArray): Bitmap? {
            if (packet.size <= 2) return null
            val rotationSteps = packet[1].toInt() and 0x03
            val raw = BitmapFactory.decodeByteArray(packet, 2, packet.size - 2) ?: return null
            if (rotationSteps == 0) return raw
            val matrix = Matrix().apply { postRotate(rotationSteps * 90f) }
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated !== raw) raw.recycle()
            return rotated
        }
    }
}
