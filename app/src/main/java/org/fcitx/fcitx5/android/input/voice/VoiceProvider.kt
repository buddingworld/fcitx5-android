/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.voice

import org.fcitx.fcitx5.android.R

enum class VoiceProvider(val prefId: String, val labelRes: Int) {
    DoubaoCloud("voice_doubao", R.string.voice_provider_doubao),
    Qwen("voice_qwen", R.string.voice_provider_qwen),
    Wetype("voice_wetype", R.string.voice_provider_wetype),
    Baidu("voice_baidu", R.string.voice_provider_baidu),
    Ifly("voice_ifly", R.string.voice_provider_ifly);

    fun createSession(onPartial: (String) -> Unit): VoiceSession = when (this) {
        DoubaoCloud -> DoubaoApiSession(onPartial)
        Qwen -> QwenSession(onPartial)
        Wetype -> WetypeSession(onPartial)
        Baidu -> BaiduSession(onPartial)
        Ifly -> IflySession(onPartial)
    }

    companion object {
        val all: List<VoiceProvider> = entries

        fun fromPrefId(id: String?): VoiceProvider? = entries.find { it.prefId == id }
    }
}
