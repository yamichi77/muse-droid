package io.github.yamichi77.musedroid

import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class SpeechReliabilityTest {
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val ctx = driver.targetContext

    @Test fun installedOfflineJapaneseWins() {
        val local = Voice("local", Locale.JAPAN, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet())
        val remote = Voice("remote", Locale.JAPAN, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, true, emptySet())
        val absent = Voice("absent", Locale.JAPAN, Voice.QUALITY_HIGH, Voice.LATENCY_LOW, false,
            setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))
        val other = Voice("other", Locale.US, Voice.QUALITY_HIGH, Voice.LATENCY_LOW, false, emptySet())
        check(SpeechPlayback.japaneseVoice(setOf(absent, remote, other, local), remote.name) == local)
        check(SpeechPlayback.japaneseVoice(setOf(absent, remote, other), absent.name) == remote)
        check(SpeechPlayback.japaneseVoice(setOf(absent, other), other.name) == null)
    }

    private fun fixture(canSpeak: () -> Boolean = { true }): SpeechPlayback {
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualSpeech") == "true")
        val pkg = "${ctx.packageName}.fixture"
        check(isTestEmulator() && !File(ctx.filesDir, "musegadget/pairing.json").exists())
        check(ctx.packageManager.getLaunchIntentForPackage(pkg) != null)
        // TextToSpeech may silently fall back to the system engine. Require the fixture voice too.
        return SpeechPlayback(ctx, canSpeak, pkg, requiredVoice = "fixture.local.japanese", progressTimeoutMs = 2_500L)
    }

    private fun SpeechPlayback.await(expected: String) {
        val until = SystemClock.elapsedRealtime() + 14_000
        while (state != expected) {
            check(SystemClock.elapsedRealtime() < until) { "Expected $expected, got $state" }
            SystemClock.sleep(15)
        }
    }

    private fun SpeechPlayback.play(text: String, expected: String) {
        driver.runOnMainSync { say(text) }
        await(expected)
    }

    @Test fun onlyLatestPlaysAndStopCancels() {
        var allowed = true
        val speech = fixture { allowed }
        try {
            check(speech.state == "not_initialized")
            driver.runOnMainSync {
                speech.say("試験・正常")
                check(speech.state == "initializing")
                speech.stop()
                check(speech.state == "stopped")
                speech.say("試験・失敗")
                speech.say("試験・正常")
            }
            speech.await("completed")
            speech.play("試験・再生中", "speaking")
            speech.play("試験・正常", "completed")
            speech.play("試験・再生中", "speaking")
            driver.runOnMainSync { speech.stop() }
            speech.await("stopped")
            driver.runOnMainSync {
                speech.say("試験・正常")
                allowed = false // Access revoked while the engine is binding.
            }
            speech.await("stopped")
            driver.runOnMainSync { allowed = true }
            speech.play("試験・正常", "completed")
        } finally {
            driver.runOnMainSync { speech.stop() }
        }
    }

    @Test fun revokedSpeechCannotRestartOrCancelLocalPlayback() {
        val speech = fixture()
        try {
            val remote = AtomicBoolean(true)
            driver.runOnMainSync {
                speech.say("試験・正常", SpeechPlayback.Source(remote))
                check(speech.state == "initializing")
                remote.set(false)
            }
            speech.await("stopped")
            val pc = AtomicBoolean(true)
            driver.runOnMainSync { speech.say("試験・再生中", SpeechPlayback.Source(pc)) }
            speech.await("speaking")
            driver.runOnMainSync {
                pc.set(false)
                speech.stopIfRevoked()
                check(speech.state == "stopped")
                speech.say("試験・正常")
                speech.stopIfRevoked()
            }
            speech.await("completed")
            driver.runOnMainSync {
                val shortGrant = SpeechPlayback.Source(AtomicBoolean(true), DeviceBridge.now() + 500)
                speech.say("試験・再生中", shortGrant)
            }
            speech.await("stopped")
            speech.play("試験・正常", "completed")
        } finally {
            driver.runOnMainSync { speech.stop() }
        }
    }

    @Test fun recoversAfterErrorsAndMissingCallbacks() {
        val speech = fixture()
        try {
            speech.play("試験・失敗", "failed")
            speech.play("試験・正常", "completed")
            // The Android 10 framework forwards both engine errors via the legacy
            // onError(id), without the code. It must still release the engine and recover.
            val missing = if (android.os.Build.VERSION.SDK_INT == 29) "failed" else "missing_japanese_voice"
            speech.play("試験・未導入", missing)
            speech.play("試験・未通知", "queued")
            speech.await("failed")
            speech.play("試験・再生中", "speaking")
            speech.await("failed")
            speech.play("試験・正常", "completed")
        } finally {
            driver.runOnMainSync { speech.stop() }
        }
    }
}
