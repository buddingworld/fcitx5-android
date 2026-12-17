/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.utils.appContext
import java.io.File
import java.util.UUID
import kotlin.random.Random

@Serializable
data class DoubaoPhone(
    val brand: String,
    val model: String,
    val os: String,
    val api: String,
    val build: String,
    val resolution: String,
    val dpi: String
)

@Serializable
data class DoubaoDevice(val did: String, val phone: DoubaoPhone)

@Serializable
data class WetypeDevice(val device: String, val uin: String)

@Serializable
private data class VoiceDevices(
    val doubao_api: DoubaoDevice? = null,
    val qwen: QwenDevice? = null,
    val wetype: WetypeDevice? = null,
    val baidu: BaiduDevice? = null
)

@Serializable
private data class QwenDevice(val utdid: String)

@Serializable
private data class BaiduDevice(val cuid: String)

/**
 * Device identifiers for the cloud speech engines, stored in a single JSON file
 * next to fcitx5's config files (e.g. `profile`).
 */
object VoiceDeviceStore {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    val configDir: File
        get() = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "config")

    val deviceFile: File
        get() = File(configDir, "voice_devices.json")

    private fun read(): VoiceDevices {
        return runCatching {
            if (!deviceFile.exists()) return VoiceDevices()
            json.decodeFromString<VoiceDevices>(deviceFile.readText())
        }.getOrDefault(VoiceDevices())
    }

    private fun write(data: VoiceDevices) {
        runCatching {
            configDir.mkdirs()
            deviceFile.writeText(json.encodeToString(data))
        }
    }

    private fun update(block: (VoiceDevices) -> VoiceDevices) {
        synchronized(lock) {
            write(block(read()))
        }
    }

    fun getDoubaoDevice(): DoubaoDevice? = synchronized(lock) {
        read().doubao_api?.takeIf { it.did.isNotBlank() }
    }

    fun saveDoubaoDevice(device: DoubaoDevice) = update { it.copy(doubao_api = device) }

    fun clearDoubaoDevice() = update { it.copy(doubao_api = null) }

    fun getOrCreateQwenUtdid(): String = synchronized(lock) {
        val saved = read().qwen?.utdid
        if (!saved.isNullOrBlank()) return saved
        val utdid = "VK" + UUID.randomUUID().toString().replace("-", "").uppercase().take(20)
        write(read().copy(qwen = QwenDevice(utdid)))
        utdid
    }

    fun getOrCreateBaiduCuid(): String = synchronized(lock) {
        val saved = read().baidu?.cuid
        if (!saved.isNullOrBlank()) return saved
        val cuid = UUID.randomUUID().toString().replace("-", "").uppercase() +
                "|" + randomLower(9).uppercase()
        write(read().copy(baidu = BaiduDevice(cuid)))
        cuid
    }

    fun getWetypeDevice(): WetypeDevice? = synchronized(lock) {
        read().wetype?.takeIf { it.device.isNotBlank() && it.uin.isNotBlank() }
    }

    fun saveWetypeDevice(device: WetypeDevice) = update { it.copy(wetype = device) }

    fun randomLower(length: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyz"
        return buildString(length) {
            repeat(length) { append(chars[Random.nextInt(chars.length)]) }
        }
    }
}
