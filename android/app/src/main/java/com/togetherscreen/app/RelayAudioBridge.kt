package com.togetherscreen.app

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import kotlin.concurrent.thread

/**
 * Lightweight 16kHz G.711 mu-law voice bridge over WebSocket when P2P WebRTC ICE is blocked.
 */
class RelayAudioBridge(
    private val sendBinary: (ByteArray) -> Unit
) {

    @Volatile
    private var running = false
    @Volatile
    var micEnabled = true

    private var recordThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var audioTrack: AudioTrack? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true

        val sampleRate = 16_000
        val minRecBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf
            )
        } catch (_: Exception) {
            null
        }
        audioRecord = recorder

        if (recorder != null && AcousticEchoCanceler.isAvailable()) {
            try {
                echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                    enabled = true
                }
            } catch (_: Exception) {
            }
        }

        val minPlayBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        audioTrack = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minPlayBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
        } catch (_: Exception) {
            null
        }

        if (recorder != null && recorder.state == AudioRecord.STATE_INITIALIZED) {
            recorder.startRecording()
            recordThread = thread(name = "RelayAudioCapture") {
                val pcm = ShortArray(640) // 40ms @ 16kHz
                val outPacket = ByteArray(1 + pcm.size)
                outPacket[0] = FRAME_TYPE_AUDIO
                while (running) {
                    val read = recorder.read(pcm, 0, pcm.size)
                    if (read > 0 && micEnabled) {
                        for (i in 0 until read) {
                            outPacket[i + 1] = linearToMuLaw(pcm[i].toInt())
                        }
                        if (read == pcm.size) {
                            sendBinary(outPacket.copyOf())
                        } else {
                            sendBinary(outPacket.copyOfRange(0, read + 1))
                        }
                    }
                }
            }
        }
    }

    fun feedIncomingAudio(packet: ByteArray) {
        if (!running || packet.size <= 1) return
        val track = audioTrack ?: return
        val count = packet.size - 1
        val pcm = ShortArray(count)
        for (i in 0 until count) {
            pcm[i] = muLawToLinear(packet[i + 1])
        }
        try {
            track.write(pcm, 0, count)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        running = false
        recordThread?.interrupt()
        recordThread = null

        echoCanceler?.release()
        echoCanceler = null

        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        audioRecord?.release()
        audioRecord = null

        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        audioTrack?.release()
        audioTrack = null
    }

    private fun linearToMuLaw(sampleInput: Int): Byte {
        var sample = sampleInput
        val sign = (sample shr 8) and 0x80
        if (sign != 0) sample = -sample
        if (sample > 32635) sample = 32635
        sample += 132

        var exponent = 7
        var expMask = 0x4000
        while (exponent > 0 && (sample and expMask) == 0) {
            exponent--
            expMask = expMask shr 1
        }
        val mantissa = (sample shr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv().toByte()
    }

    private fun muLawToLinear(muLawByte: Byte): Short {
        val u = muLawByte.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        var sample = ((mantissa shl 3) + 0x84) shl exponent
        sample -= 0x84
        return (if (sign != 0) -sample else sample).toShort()
    }

    companion object {
        const val FRAME_TYPE_AUDIO: Byte = 0x02
    }
}
