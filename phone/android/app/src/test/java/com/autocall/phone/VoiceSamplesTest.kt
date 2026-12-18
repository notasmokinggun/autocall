package com.autocall.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The voice-or-noise check against recorded samples: speech as recorded, as a phone
 * line carries it, with hiss, and very quiet; and a set of noises. Runs when
 * AUTOCALL_VOICE_SAMPLES names a folder of voice_*.wav and noise_*.wav files.
 */
class VoiceSamplesTest {
    @Test fun recordedVoicesAndNoises() {
        val dir = File(System.getenv("AUTOCALL_VOICE_SAMPLES").orEmpty())
        assumeTrue("no samples folder", dir.isDirectory)
        val report = StringBuilder()
        var wrong = 0
        for (f in dir.listFiles { x -> x.name.endsWith(".wav") }!!.sortedBy { it.name }) {
            val r = Voicing.check(Wav.decode(f.readBytes()))
            val isVoiceFile = f.name.startsWith("voice_")
            val ok = if (isVoiceFile) r.isVoice else !r.isVoice
            if (!ok) wrong++
            report.append("%-34s %3d of %3d  %s%s\n".format(f.name, r.voiced, r.loud, if (r.isVoice) "voice" else if (r.isNoise) "noise" else "doubtful", if (ok) "" else "   <-- WRONG"))
        }
        print(report)
        System.getenv("AUTOCALL_SCENARIO_OUT").orEmpty().let { if (it.isNotBlank()) File(it).writeText(report.toString()) }
        assertTrue("$wrong samples judged wrongly\n$report", wrong == 0)
        assertFalse(report.isEmpty())
    }
}
