/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import android.media.MediaCodec
import android.media.MediaFormat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

val voiceHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
}

class VoiceWebSocket(
    url: String,
    headers: List<Pair<String, String>> = emptyList(),
    timeoutMs: Long = 10_000
) {
    sealed class Message {
        class Binary(val data: ByteArray) : Message()
        class Text(val text: String) : Message()
    }

    private object Closed

    private val queue = LinkedBlockingQueue<Any>()
    private val openLatch = CountDownLatch(1)
    @Volatile
    private var failure: Throwable? = null
    @Volatile
    private var opened = false
    @Volatile
    private var closeRequested = false
    private val ws: WebSocket

    init {
        val builder = Request.Builder().url(url)
        for ((k, v) in headers) {
            builder.header(k, v)
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened = true
                openLatch.countDown()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                queue.offer(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                queue.offer(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                queue.offer(Closed)
                webSocket.close(code, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!opened) {
                    if (failure == null) failure = IOException("websocket closed: $code $reason")
                    openLatch.countDown()
                }
                queue.offer(Closed)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (failure == null) failure = t
                openLatch.countDown()
                queue.offer(Closed)
            }
        }
        ws = voiceHttpClient.newWebSocket(builder.build(), listener)
        if (!openLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            closeRequested = true
            ws.cancel()
            throw IOException("websocket connect timeout")
        }
        failure?.let {
            closeRequested = true
            ws.cancel()
            throw IOException("websocket connect failed: ${it.message}", it)
        }
        if (!opened) {
            throw IOException("websocket closed")
        }
    }

    fun sendBinary(data: ByteArray) {
        if (closeRequested || !ws.send(data.toByteString())) {
            throw IOException("websocket send failed")
        }
    }

    fun sendText(text: String) {
        if (closeRequested || !ws.send(text)) {
            throw IOException("websocket send failed")
        }
    }

    fun recv(timeoutMs: Long): Message {
        val item = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
            ?: throw SocketTimeoutException("websocket read timeout")
        return when (item) {
            is ByteString -> Message.Binary(item.toByteArray())
            is ByteArray -> Message.Binary(item)
            is String -> Message.Text(item)
            else -> throw IOException("websocket closed")
        }
    }

    fun close() {
        if (closeRequested) return
        closeRequested = true
        runCatching { ws.close(1000, null) }
        runCatching { ws.cancel() }
    }
}

class OpusEncoder(bitrate: Int) {
    private val codec: MediaCodec
    private var pts = 0L

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 16000, 1)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    fun encode(pcm: ByteArray): ByteArray {
        val inputIndex = codec.dequeueInputBuffer(100_000)
        if (inputIndex < 0) throw IOException("opus encoder input timeout")
        val inputBuf = codec.getInputBuffer(inputIndex) ?: throw IOException("opus encoder input buffer")
        inputBuf.clear()
        inputBuf.put(pcm)
        codec.queueInputBuffer(inputIndex, 0, pcm.size, pts, 0)
        pts += 20_000

        val info = MediaCodec.BufferInfo()
        val deadline = System.nanoTime() + 500_000_000L
        while (true) {
            val outIndex = if (System.nanoTime() < deadline) {
                codec.dequeueOutputBuffer(info, 100_000)
            } else {
                throw IOException("opus encoder output timeout")
            }
            if (outIndex >= 0) {
                val outBuf = codec.getOutputBuffer(outIndex)
                val bytes = if (outBuf != null && info.size > 0) {
                    val data = ByteArray(info.size)
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    outBuf.get(data)
                    data
                } else {
                    ByteArray(0)
                }
                codec.releaseOutputBuffer(outIndex, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue
                if (bytes.isNotEmpty()) return bytes
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                continue
            }
        }
    }

    fun close() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}

abstract class VoiceSession(
    protected val onPartial: (String) -> Unit
) {
    @Volatile
    var text: String = ""

    @Volatile
    var cancelled: Boolean = false

    @Volatile
    var closed: Boolean = false

    @Volatile
    var error: Throwable? = null
        protected set

    protected val releaseEvent = CountDownLatch(1)
    protected val stop = AtomicBoolean(false)

    private val audioLock = Any()
    private val audio = ByteArrayOutputStream()
    private var lastLive = 0L

    fun push(data: ByteArray) {
        if (cancelled || closed || data.isEmpty()) return
        synchronized(audioLock) {
            val remain = MAX_AUDIO_BYTES - audio.size()
            if (remain > 0) {
                audio.write(data, 0, minOf(remain, data.size))
            }
        }
    }

    protected fun takeAudio(): ByteArray {
        synchronized(audioLock) {
            val data = audio.toByteArray()
            audio.reset()
            return data
        }
    }

    fun requestRelease() {
        releaseEvent.countDown()
    }

    fun awaitRelease(timeoutMs: Long): Boolean =
        releaseEvent.await(timeoutMs, TimeUnit.MILLISECONDS)

    protected fun isReleased(): Boolean = releaseEvent.count == 0L

    fun cancel() {
        cancelled = true
        stop.set(true)
        releaseEvent.countDown()
        closeTransport()
    }

    abstract fun start()

    abstract fun finish()

    protected abstract fun closeTransport()

    open fun close() {
        closed = true
        stop.set(true)
        closeTransport()
    }

    protected fun updateTranscript(newText: String) {
        if (newText == text) return
        text = newText
        val now = System.nanoTime() / 1_000_000L
        if (now - lastLive >= 80) {
            lastLive = now
            runCatching { onPartial(newText) }
        }
    }

    protected fun sleepCheckingStop(ms: Long): Boolean {
        if (ms <= 0) return stop.get()
        val end = System.nanoTime() + ms * 1_000_000L
        while (true) {
            if (stop.get()) return true
            val remain = (end - System.nanoTime()) / 1_000_000L
            if (remain <= 0) return stop.get()
            try {
                Thread.sleep(minOf(remain, 20L))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return true
            }
        }
    }

    protected fun joinThread(thread: Thread?, timeoutMs: Long) {
        if (thread == null) return
        try {
            thread.join(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val MAX_AUDIO_BYTES = 16000 * 2 * 30
    }
}
