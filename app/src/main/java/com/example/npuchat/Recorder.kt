package com.example.npuchat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.abs

/** 录制 16 kHz 单声道语音，这是模型需要的格式。到上限会自动停下，等用户发送。 */
@SuppressLint("MissingPermission") // 界面在开始录音前已取得权限
class Recorder(private val onProgress: (durationMs: Long, level: Float) -> Unit) {
    private val data = ByteArrayOutputStream()
    private val record = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, SAMPLE_RATE,
    )

    @Volatile
    private var running = true
    private var peak = 0
    private val worker: Thread

    init {
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "麦克风不可用" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麦克风正被其他应用使用" }
        } catch (e: Exception) {
            record.release()
            throw e
        }
        worker = thread { read() }
    }

    private fun read() {
        val chunk = ShortArray(SAMPLE_RATE / 10)
        while (running && data.size() < MAX_BYTES) {
            val count = record.read(chunk, 0, chunk.size)
            if (count <= 0) break
            val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            var loudest = 0
            for (i in 0 until count) {
                bytes.putShort(chunk[i])
                loudest = maxOf(loudest, abs(chunk[i].toInt()))
            }
            data.write(bytes.array())
            peak = maxOf(peak, loudest)
            onProgress(durationMs(data.size().toLong()), (loudest / 12_000f).coerceAtMost(1f))
        }
        record.stop()
        record.release()
    }

    /** 停止并返回录到的声音；太短或完全没有声音时返回空。 */
    fun stop(): ByteArray? {
        running = false
        worker.join()
        return data.toByteArray().takeIf { peak > 0 && durationMs(it.size.toLong()) >= 500 }
    }

    companion object {
        const val MAX_SECONDS = 30
        private const val SAMPLE_RATE = 16_000
        private const val BYTES_PER_SECOND = SAMPLE_RATE * 2
        private const val MAX_BYTES = BYTES_PER_SECOND * MAX_SECONDS
        private const val HEADER_SIZE = 44

        fun durationMs(bytes: Long) = bytes * 1000 / BYTES_PER_SECOND

        fun durationMs(file: File) = durationMs((file.length() - HEADER_SIZE).coerceAtLeast(0))

        fun writeWav(file: File, pcm: ByteArray) {
            val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(HEADER_SIZE - 8 + pcm.size).put("WAVE".toByteArray())
                .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                .putInt(SAMPLE_RATE).putInt(BYTES_PER_SECOND).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(pcm.size)
            file.outputStream().use {
                it.write(header.array())
                it.write(pcm)
            }
        }
    }
}
