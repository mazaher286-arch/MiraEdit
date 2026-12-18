package com.miraedit

import android.speech.tts.TextToSpeech
import java.util.Locale

/** Shared Android TextToSpeech locale preference for Mira/Hinglish replies. */
object MiraTts {
    val HINDI_INDIA: Locale = Locale("hi", "IN")
    val ENGLISH_INDIA: Locale = Locale("en", "IN")

    /**
     * Explicitly prefers the Indian Hindi voice (Locale("hi", "IN")) and falls
     * back to Indian English (Locale("en", "IN")). Returns the locale applied,
     * or null when neither language is available on the installed TTS engine.
     */
    fun applyPreferredVoice(tts: TextToSpeech): Locale? {
        val candidates = listOf(HINDI_INDIA, ENGLISH_INDIA)
        for (locale in candidates) {
            val availability = runCatching { tts.isLanguageAvailable(locale) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (availability < TextToSpeech.LANG_AVAILABLE) continue
            val result = runCatching { tts.setLanguage(locale) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (result >= TextToSpeech.LANG_AVAILABLE) {
                // Prefer a voice that exactly matches the chosen Indian locale.
                val matchingVoice = runCatching {
                    tts.getVoices()?.firstOrNull { voice ->
                        voice.locale.language.equals(locale.language, ignoreCase = true) &&
                            voice.locale.country.equals(locale.country, ignoreCase = true)
                    }
                }.getOrNull()
                if (matchingVoice != null) {
                    runCatching { tts.setVoice(matchingVoice) }
                }
                return locale
            }
        }
        // Last-resort explicit request; the engine decides whether to use a fallback.
        runCatching { tts.setLanguage(ENGLISH_INDIA) }
        return null
    }
}
