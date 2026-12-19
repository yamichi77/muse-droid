package io.github.yamichi77.musedroid.fixture

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Fixture APK only. No speech data or network. Only known probes can produce silent PCM. */
class SilentJapaneseEngine : TextToSpeechService() {
    private val voices = listOf(
        Voice("fixture.local.japanese", Locale.JAPAN, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet()),
        Voice("fixture.remote.japanese", Locale.JAPAN, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, true, emptySet()),
    )
    @Volatile private var waiting: CountDownLatch? = null

    override fun onIsLanguageAvailable(lang: String, country: String?, variant: String?) =
        if (lang == "jpn") TextToSpeech.LANG_COUNTRY_AVAILABLE else TextToSpeech.LANG_NOT_SUPPORTED

    override fun onLoadLanguage(lang: String, country: String?, variant: String?) =
        onIsLanguageAvailable(lang, country, variant)

    override fun onGetLanguage() = arrayOf("jpn", "JPN", "")
    override fun onGetVoices() = voices
    override fun onGetDefaultVoiceNameFor(lang: String, country: String?, variant: String?) =
        if (lang == "jpn") "fixture.remote.japanese" else null

    override fun onIsValidVoiceName(voiceName: String) =
        if (voices.any { it.name == voiceName }) TextToSpeech.SUCCESS else TextToSpeech.ERROR

    override fun onLoadVoice(voiceName: String) = onIsValidVoiceName(voiceName)

    override fun onStop() {
        waiting?.countDown()
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        val text = request.charSequenceText.toString()
        val error = when {
            request.voiceName != "fixture.local.japanese" || request.language != "jpn" -> TextToSpeech.ERROR_INVALID_REQUEST
            text == "試験・未通知" -> return // Deliberately omit both start and done.
            text == "試験・失敗" -> TextToSpeech.ERROR_SYNTHESIS
            text == "試験・未導入" -> TextToSpeech.ERROR_NOT_INSTALLED_YET
            text == "試験・正常" || text == "試験・再生中" -> null
            else -> TextToSpeech.ERROR_INVALID_REQUEST
        }
        if (error != null) {
            callback.error(error)
            callback.done()
            return
        }
        val stop = if (text == "試験・再生中") CountDownLatch(1) else null
        waiting = stop
        try {
            if (callback.start(16_000, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) return
            val silence = ByteArray(minOf(1024, callback.maxBufferSize))
            if (callback.audioAvailable(silence, 0, silence.size) == TextToSpeech.SUCCESS) {
                stop?.await(8, TimeUnit.SECONDS)
            }
        } finally {
            waiting = null
            callback.done()
        }
    }
}
