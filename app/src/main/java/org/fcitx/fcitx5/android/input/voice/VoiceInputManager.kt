/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.ui.main.MainActivity
import splitties.dimensions.dp
import timber.log.Timber
import java.io.IOException
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

private class VoiceOverlay(private val service: FcitxInputMethodService) {
    private val textView = TextView(service).apply {
        isFocusable = false
        isClickable = false
        gravity = Gravity.CENTER
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        maxLines = 3
        setPadding(service.dp(16), service.dp(8), service.dp(16), service.dp(8))
        background = GradientDrawable().apply {
            setColor(0xCC000000.toInt())
            cornerRadius = service.dp(12).toFloat()
        }
        visibility = View.GONE
    }
    private var attached = false
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hide() }

    private fun ensureAttached() {
        if (attached) return
        attached = true
        service.attachVoiceOverlay(textView)
    }

    fun showError(message: String) {
        ensureAttached()
        handler.removeCallbacks(hideRunnable)
        textView.text = message
        textView.visibility = View.VISIBLE
        handler.postDelayed(hideRunnable, 4000)
    }

    fun hide() {
        handler.removeCallbacks(hideRunnable)
        textView.visibility = View.GONE
        textView.text = ""
    }
}

class VoiceInputManager(private val service: FcitxInputMethodService) {

    private enum class Mode { Hold, HandsFree }

    private enum class State { Idle, Recording, Recognizing }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val overlay = VoiceOverlay(service)
    private val captureLock = Any()

    @Volatile
    private var state = State.Idle

    @Volatile
    private var mode = Mode.HandsFree

    private var session: VoiceSession? = null
    private var generation = 0
    private var previewActive = false

    @Volatile
    private var lastVoiceLevel = 1

    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile
    private var captureRunning = false

    private var workerThread: Thread? = null

    val isActive: Boolean
        get() = state != State.Idle

    val isRecording: Boolean
        get() = state == State.Recording

    private fun toast(resId: Int) {
        mainHandler.post {
            Toast.makeText(service, resId, Toast.LENGTH_SHORT).show()
        }
    }

    private fun toast(text: String) {
        mainHandler.post {
            Toast.makeText(service, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun requestMicPermission() {
        runCatching {
            service.startActivity(
                Intent(service, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    putExtra(MainActivity.EXTRA_REQUEST_MICROPHONE, true)
                }
            )
        }
    }

    fun startHold() {
        if (state != State.Idle) return
        start(Mode.Hold)
    }

    fun finishHold() {
        if (state == State.Recording && mode == Mode.Hold) {
            finishRecording()
        }
    }

    fun toggleHandsFree() {
        when (state) {
            State.Recording -> finishRecording()
            State.Recognizing -> {}
            State.Idle -> start(Mode.HandsFree)
        }
    }

    /**
     * Handle key actions while a hands-free recording is in progress.
     * Returns true if the action was consumed to stop/commit the recording.
     */
    fun handleKeyWhileRecording(action: KeyAction): Boolean {
        if (state == State.Idle) return false
        if (state == State.Recognizing) {
            return action !is KeyAction.VoiceInputReleaseAction
        }
        if (mode != Mode.HandsFree) return false
        if (action is KeyAction.SpaceLongPressAction) return false
        if (action is KeyAction.VoiceInputReleaseAction) return false
        finishRecording()
        return true
    }

    private fun clearPreview() {
        if (!previewActive) return
        previewActive = false
        service.setVoiceComposingText("")
    }

    private fun finishRecording() {
        if (state != State.Recording) return
        state = State.Recognizing
        session?.requestRelease()
    }

    private fun start(mode: Mode) {
        if (state != State.Idle) return
        val provider = VoiceProvider.fromPrefId(
            AppPrefs.getInstance().keyboard.preferredVoiceInput.getValue()
        )
        if (provider == null) {
            toast(R.string.voice_input_no_provider)
            return
        }
        if (!hasMicPermission()) {
            toast(R.string.voice_input_mic_permission_denied)
            requestMicPermission()
            return
        }
        startInternal(provider, mode)
    }

    private fun startInternal(provider: VoiceProvider, mode: Mode) {
        generation++
        val gen = generation
        this.mode = mode
        previewActive = false
        state = State.Recording
        overlay.hide()
        lastVoiceLevel = 1
        service.setVoiceSpaceIndicator(true, 1)

        val newSession = try {
            provider.createSession { text ->
                mainHandler.post {
                    if (gen == generation && state != State.Idle) {
                        if (text.isNotEmpty()) {
                            previewActive = true
                            service.setVoiceComposingText(text)
                        } else {
                            clearPreview()
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Timber.w(e, "failed to create voice session")
            state = State.Idle
            overlay.hide()
            service.setVoiceSpaceIndicator(false, 0)
            toast(service.getString(R.string.voice_input_failed, e.message ?: "error"))
            return
        }
        session = newSession
        try {
            startCapture(newSession)
        } catch (e: Throwable) {
            Timber.w(e, "failed to start audio capture")
            state = State.Idle
            session = null
            overlay.hide()
            service.setVoiceSpaceIndicator(false, 0)
            runCatching { newSession.close() }
            toast(service.getString(R.string.voice_input_failed, e.message ?: "audio"))
            return
        }

        val worker = Thread({
            var resultText = ""
            var error: Throwable? = null
            try {
                newSession.start()
                newSession.awaitRelease(120_000)
                stopCapture()
                if (!newSession.cancelled && gen == generation) {
                    newSession.requestRelease()
                    newSession.finish()
                    resultText = newSession.text.trim()
                }
            } catch (e: Throwable) {
                if (!newSession.cancelled) {
                    error = e
                    Timber.w(e, "voice input error")
                }
            } finally {
                stopCapture()
                runCatching { newSession.close() }
                mainHandler.post {
                    if (gen == generation) {
                        val hadError = error ?: if (resultText.isEmpty()) newSession.error else null
                        state = State.Idle
                        session = null
                        service.setVoiceSpaceIndicator(false, 0)
                        when {
                            hadError != null -> {
                                clearPreview()
                                val message = hadError.message?.takeIf { it.isNotBlank() }
                                    ?: hadError.javaClass.simpleName
                                overlay.showError(
                                    service.getString(R.string.voice_input_failed, message)
                                )
                            }
                            resultText.isNotEmpty() -> {
                                overlay.hide()
                                previewActive = false
                                service.commitText(resultText)
                                service.postFcitxJob { reset() }
                            }
                            else -> {
                                clearPreview()
                                overlay.hide()
                                toast(R.string.voice_input_no_result)
                            }
                        }
                    }
                }
            }
        }, "voice-input-worker")
        worker.isDaemon = true
        workerThread = worker
        worker.start()
    }

    fun cancel() {
        if (state == State.Idle) return
        generation++
        state = State.Idle
        val current = session
        session = null
        current?.cancel()
        stopCapture()
        clearPreview()
        overlay.hide()
        service.setVoiceSpaceIndicator(false, 0)
    }

    private fun startCapture(session: VoiceSession) {
        val minBuf = AudioRecord.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) throw IOException("无法获取音频缓冲区")
        val bufSize = maxOf(minBuf, 1280 * 4)
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            throw IOException("无法打开麦克风")
        }
        try {
            record.startRecording()
        } catch (e: Throwable) {
            runCatching { record.release() }
            throw e
        }
        synchronized(captureLock) {
            audioRecord = record
            captureRunning = true
            captureThread = Thread({
                captureLoop(record, session)
            }, "voice-capture").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun captureLoop(record: AudioRecord, session: VoiceSession) {
        val buf = ByteArray(1280)
        var smoothedLevel = 1f
        try {
            while (captureRunning && !session.cancelled && !session.closed) {
                val n = record.read(buf, 0, buf.size)
                if (n > 0) {
                    session.push(buf.copyOf(n))
                    val rawLevel = computeVoiceLevel(buf, n)
                    smoothedLevel = if (rawLevel >= smoothedLevel) {
                        smoothedLevel + (rawLevel - smoothedLevel) * 0.6f
                    } else {
                        smoothedLevel + (rawLevel - smoothedLevel) * 0.25f
                    }
                    updateVoiceSpaceLevel(smoothedLevel.roundToInt().coerceIn(1, 5))
                } else if (n < 0) {
                    break
                }
            }
        } catch (e: Throwable) {
            if (!session.cancelled && !session.closed) {
                Timber.w(e, "audio capture error")
            }
        } finally {
            synchronized(captureLock) {
                if (audioRecord === record) audioRecord = null
            }
            runCatching { record.stop() }
            runCatching { record.release() }
        }
    }

    private fun computeVoiceLevel(buf: ByteArray, len: Int): Int {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < len) {
            val sample = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8))
                .toShort().toInt()
            sum += sample.toDouble() * sample
            count++
            i += 2
        }
        if (count == 0) return 1
        val rms = sqrt(sum / count)
        val db = 20.0 * log10((rms / 32768.0).coerceAtLeast(1e-4))
        return when {
            db < -48.0 -> 1
            db < -40.0 -> 2
            db < -32.0 -> 3
            db < -24.0 -> 4
            else -> 5
        }
    }

    private fun updateVoiceSpaceLevel(level: Int) {
        if (level == lastVoiceLevel) return
        lastVoiceLevel = level
        mainHandler.post {
            if (state == State.Recording) {
                service.setVoiceSpaceIndicator(true, level)
            }
        }
    }

    private fun stopCapture() {
        val (record, thread) = synchronized(captureLock) {
            captureRunning = false
            val r = audioRecord
            val t = captureThread
            audioRecord = null
            captureThread = null
            Pair(r, t)
        }
        runCatching { record?.stop() }
        thread?.let {
            try {
                it.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
