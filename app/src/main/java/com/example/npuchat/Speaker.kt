package com.example.npuchat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/** 用系统自带的语音朗读回复。第一次使用时才启动。 */
class Speaker(private val context: Context, private val onStopped: () -> Unit, private val onUnavailable: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    fun speak(text: String) {
        pending = text
        if (ready) speakPending() else if (engine == null) start()
    }

    private fun start() {
        engine = TextToSpeech(context) { status -> main.post { onStarted(status) } }
    }

    private fun onStarted(status: Int) {
        if (engine == null) return
        if (status != TextToSpeech.SUCCESS) {
            release()
            onStopped()
            onUnavailable()
            return
        }
        ready = true
        engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) = finished(id)

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) = finished(id)
        })
        speakPending()
    }

    private fun speakPending() {
        val text = pending ?: return
        pending = null
        // 系统限制单次朗读的长度，分段排队
        val parts = text.chunked(TextToSpeech.getMaxSpeechInputLength() - 1)
        parts.forEachIndexed { index, part ->
            val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            engine?.speak(part, mode, null, if (index == parts.lastIndex) LAST else "part")
        }
    }

    private fun finished(id: String?) {
        if (id == LAST) main.post { onStopped() }
    }

    fun stop() {
        pending = null
        engine?.stop()
    }

    fun release() {
        engine?.shutdown()
        engine = null
        ready = false
    }

    private companion object {
        const val LAST = "last"
    }
}
