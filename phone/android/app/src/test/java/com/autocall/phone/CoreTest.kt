package com.autocall.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class CoreTest {
    private val menu = Menu(
        listOf(
            MenuItem("Veg Classic Burger", 60.0, "Burger", 50.0, 5),
            MenuItem("French Fries", 70.0, "Sides", 60.0, 3),
            MenuItem("Cold Coffee", 80.0, "Drinks", null, null)
        )
    )

    @Test fun quoteAppliesBulkPriceOnlyAtTheThreshold() {
        val q = menu.quote(listOf("veg classic burger" to 3, "Veg Classic Burger" to 2, "French Fries" to 2, "Cold Coffee" to 1))
        assertTrue(q.ok)
        assertEquals(5 * 50L + 2 * 70L + 80L, q.total)
        assertTrue(q.lines.first { it.name == "Veg Classic Burger" }.bulk)
        assertFalse(q.lines.first { it.name == "French Fries" }.bulk)
    }

    @Test fun quoteReportsUnknownItemsInsteadOfGuessing() {
        val q = menu.quote(listOf("Pizza" to 1, "Cold Coffee" to 2))
        assertFalse(q.ok)
        assertEquals(listOf("Pizza"), q.unknown)
    }

    @Test fun findIgnoresCaseSpacingAndPunctuation() {
        assertEquals("Veg Classic Burger", menu.find("  VEG-classic  burger ")?.name)
        assertNull(menu.find("Burger"))
    }

    @Test fun promptTextListsBulkPrices() {
        val text = menu.promptText()
        assertTrue(text.contains("- Veg Classic Burger — 60 (50 each for 5 or more)"))
        assertTrue(text.contains("- Cold Coffee — 80\n"))
    }

    @Test fun duplicateMenuRowsCollapseToTheFirstOne() {
        // The real Menu sheet lists "Masala Fries" twice, under "Sides" and "sides".
        val m = Menu(
            listOf(
                MenuItem("Masala Fries", 45.0, "Sides", 40.0, 3),
                MenuItem("Cold Coffee", 55.0, "Drinks", null, null),
                MenuItem("masala fries", 99.0, "sides", null, null),
                MenuItem("Diet coke", 40.0, "sides", null, null)
            )
        )
        assertEquals(listOf("Masala Fries", "Cold Coffee", "Diet coke"), m.items.map { it.name })
        assertEquals(m.keyterms().size, m.keyterms().map { it.lowercase() }.toSet().size)
        assertEquals(45.0, m.find("MASALA FRIES")!!.price, 0.0)
        // One "Sides" heading, not a second "sides" one.
        assertEquals(1, Regex("(?i)^sides:$", RegexOption.MULTILINE).findAll(m.promptText()).count())
    }

    @Test fun largeQuantitiesAreNotSilentlyDropped() {
        // They must reach the agent, which is the one that refuses them out loud.
        val q = menu.quote(listOf("Cold Coffee" to 500))
        assertEquals(500, q.lines.single().qty)
    }

    @Test fun suggestOffersItemsThatShareAWord() {
        assertEquals("Veg Classic Burger", menu.suggest("classic burger").first())
        assertEquals("Cold Coffee", menu.suggest("iced coffee").first())
        assertTrue(menu.suggest("pizza").isEmpty())
        assertEquals(listOf("Burger", "Sides", "Drinks"), menu.categories())
    }

    @Test fun openingHoursIncludingPastMidnight() {
        val day = Hours.parse("10:00-22:00")!!
        assertTrue(day.isOpen(10 * 60))
        assertTrue(day.isOpen(21 * 60 + 59))
        assertFalse(day.isOpen(22 * 60))
        assertFalse(day.isOpen(9 * 60 + 59))

        val late = Hours.parse("18-2")!!
        assertTrue(late.isOpen(23 * 60))
        assertTrue(late.isOpen(60))
        assertFalse(late.isOpen(3 * 60))
        assertFalse(late.isOpen(12 * 60))

        assertTrue(Hours.parse("9:30 to 24:00")!!.isOpen(23 * 60 + 59))
        assertNull(Hours.parse(""))
        assertNull(Hours.parse("morning to night"))
        assertNull(Hours.parse("10:75-22:00"))
        assertEquals("सुबह 10 बजे से रात 10 बजे तक", day.spoken())
        assertEquals("सुबह 9 बजकर 30 मिनट", Hours.speakTime(9 * 60 + 30))
        assertEquals("दोपहर 12 बजे", Hours.speakTime(12 * 60))
    }

    @Test fun repliesAreSplitIntoSpeakablePieces() {
        val reply = "जी Rahul जी, आपका order है: दो Veg Classic Burger और एक Cold Coffee। कुल 155 रुपये होते हैं। क्या मैं यह order confirm कर दूँ?"
        val pieces = Speech.split(reply)
        assertTrue(pieces.size >= 2)
        assertEquals(reply, pieces.joinToString(" "))
        assertEquals(listOf("जी, एक second."), Speech.split("जी, एक second."))
        assertTrue(Speech.split("   ").isEmpty())
        // A short goodbye stays with the sentence before it, and nothing gets too long to say in one go.
        assertEquals(1, Speech.split("Order counter पर भेज दिया है, आप वहीं pay कर दीजिएगा। धन्यवाद!").size)
        assertTrue(Speech.split("एक दो तीन चार पाँच, ".repeat(40)).all { it.length <= 200 })
    }

    @Test fun theOpeningSentenceIsAPieceOfItsOwn() {
        // A single word is kept with what follows it.
        assertEquals("जी। आपका total 160 rupees हुआ।", Speech.split("जी। आपका total 160 rupees हुआ।").first())
        // A long list is cut at commas, and nothing is lost.
        val list = "Sides में हमारे पास ये हैं: " + "Belgian French Fries 45 rupees, ".repeat(12) + "और veggie Fingers 45 rupees।"
        val pieces = Speech.split(list)
        assertTrue(pieces.size >= 2 && pieces.dropLast(1).all { it.endsWith(",") })
        assertEquals(list, pieces.joinToString(" "))
    }

    @Test fun grammarFollowsTheVoice() {
        assertFalse("the standard voice is a man's", Voice.isFeminine("", "auto"))
        assertTrue(Voice.isFeminine("shalini_enhi_customer", "auto"))
        assertTrue(Voice.isFeminine("Kavya_hi_conversational", ""))
        assertFalse(Voice.isFeminine("sunny_enhi_customer", "auto"))
        assertFalse(Voice.isFeminine("some_new_voice", "auto"))
        assertTrue("the setting wins over the name", Voice.isFeminine("sunny_enhi_customer", "woman"))
        assertFalse(Voice.isFeminine("shalini_enhi_customer", "man"))
        assertTrue(Lines().declined(true).contains("पाऊँगी"))
        assertTrue(Lines().declined(false).contains("पाऊँगा"))
    }

    @Test fun theVoiceSaysNumbersInEnglish() {
        assertEquals("fifty five", Speech.inEnglish(55))
        assertEquals("one hundred fifty five", Speech.inEnglish(155))
        assertEquals("seven hundred five", Speech.inEnglish(705))
        assertEquals("one thousand two hundred forty", Speech.inEnglish(1240))
        assertEquals("ten", Speech.inEnglish(10))
        assertEquals("five thousand", Speech.inEnglish(5000))
        assertEquals("zero", Speech.inEnglish(0))
        // What the voice is given: digits and the Hindi word for rupees both become English.
        assertEquals("कुल fifty five रुपीज़", Speech.spoken("कुल 55 रुपये"))
        assertEquals("fifty five रुपीज़", Speech.spoken("₹55"))
        assertEquals(
            "five या ज़्यादा Veg Classic Burger लेने पर forty five रुपीज़ per burger",
            Speech.spoken("5 या ज़्यादा Veg Classic Burger लेने पर 45 rupees per burger")
        )
        // A phone number is read out digit by digit.
        assertEquals("nine eight seven six five four three two one zero", Speech.spoken("9876543210"))
        assertEquals("जी, एक second", Speech.spoken("जी, एक second"))
    }

    @Test fun wavRoundTrip() {
        val pcm = Pcm(ShortArray(1600) { (it % 200 - 100).toShort() }, 16000)
        val back = Wav.decode(Wav.encode(pcm))
        assertEquals(16000, back.rate)
        assertTrue(pcm.samples.contentEquals(back.samples))
    }

    private fun tone(ms: Int, amp: Int) = ShortArray(16 * ms) { (amp * sin(2 * PI * 300 * it / 16000.0)).toInt().toShort() }
    private fun feedAll(vad: Vad, audio: ShortArray): List<Pcm> {
        val out = ArrayList<Pcm>()
        var i = 0
        while (i + 320 <= audio.size) { vad.feed(audio.copyOfRange(i, i + 320))?.let(out::add); i += 320 }
        return out
    }

    @Test fun vadCutsOneUtteranceAfterAPause() {
        val vad = Vad()
        val audio = tone(500, 40) + tone(900, 6000) + tone(1000, 40)
        val found = feedAll(vad, audio)
        assertEquals(1, found.size)
        assertTrue("got ${found[0].durationMs} ms", found[0].durationMs in 900..2000)
    }

    @Test fun vadIgnoresShortClicksAndSteadyNoise() {
        val vad = Vad()
        assertTrue(feedAll(vad, tone(600, 40) + tone(100, 6000) + tone(1200, 40)).isEmpty())
        assertTrue(feedAll(Vad(), tone(4000, 300)).isEmpty())
    }

    @Test fun vadEndsTheSentenceEvenWithQuieterTalkBehindIt() {
        // A caller (loud), then four seconds of a TV in the room (clearly audible, but much quieter).
        val found = feedAll(Vad(), tone(400, 40) + tone(900, 6000) + tone(4000, 1200) + tone(1000, 40))
        assertEquals("the TV must not become a sentence of its own", 1, found.size)
        assertTrue("got ${found[0].durationMs} ms", found[0].durationMs in 900..2100)
    }

    @Test fun vadStillHearsTheCallerWhenTheySpeakMoreSoftly() {
        val found = feedAll(Vad(), tone(300, 40) + tone(800, 6000) + tone(1500, 40) + tone(800, 2500) + tone(1000, 40))
        assertEquals(2, found.size)
    }

    @Test fun speechCleanupRemovesSymbols() {
        assertEquals("Total 120 rupees है", OrderAgent.cleanForSpeech("**Total** ₹120 hai"))
        assertEquals("ok", OrderAgent.cleanForSpeech("# ok `"))
        // everyday words instead of formal ones, and Hindi kept in its own script
        assertEquals("जी, thank you Rahul जी। please counter पर बता दीजिए", OrderAgent.cleanForSpeech("जी, धन्यवाद Rahul जी। कृपया counter पर बता दीजिए"))
        assertEquals("Burger और Maggi है, नाम क्या है", OrderAgent.cleanForSpeech("Burger aur Maggi hai, naam kya hai"))
        assertEquals("Chai and Hair", OrderAgent.cleanForSpeech("Chai and Hair"))
    }

    // ------------------------------------------------------------ talking over the assistant

    /** Feeds [frames] frames at [level] while the assistant talks; the steps it took. */
    private fun TalkOver.hears(level: Double, frames: Int): List<TalkOver.Step> {
        val steps = ArrayList<TalkOver.Step>()
        repeat(frames) {
            val over = level > bar
            learn(level)
            heard(over).let { if (it != TalkOver.Step.NOTHING) steps.add(it) }
        }
        return steps
    }

    @Test fun callerTalkingOverStopsTheAssistant() {
        val t = TalkOver()
        assertTrue("its own leftover voice must not stop it", t.hears(40.0, 200).isEmpty())
        // First the voice is turned down; if they are still talking 0.9 s later, it stops.
        assertEquals(listOf(TalkOver.Step.SUSPECT), t.hears(900.0, 30))
        assertEquals(listOf(TalkOver.Step.CUT_IN), t.hears(900.0, 14))
    }

    @Test fun haanOkSaidAlongWithTheAssistantDoesNotStopIt() {
        for (frames in listOf(10, 20, 30, 35)) {          // "हाँ" ... "हाँ ठीक है", 0.2 s to 0.7 s
            val t = TalkOver()
            t.hears(5.0, 150)
            val steps = t.hears(2500.0, frames) + t.hears(5.0, 60)
            // The voice dips and comes back; the assistant never stops.
            assertEquals("$frames frames", listOf(TalkOver.Step.SUSPECT, TalkOver.Step.CLEAR), steps)
        }
    }

    @Test fun someoneWhoKeepsTalkingDoesStopIt() {
        val t = TalkOver()
        t.hears(5.0, 150)
        var stoppedAfter = -1
        for (i in 0 until 100) if (TalkOver.Step.CUT_IN in t.hears(2500.0, 1)) { stoppedAfter = i; break }
        // Within a second of starting to talk.
        assertTrue("stopped after frame $stoppedAfter", stoppedAfter in 34..46)
    }

    @Test fun aCallerMadeQuietByEchoCancellingStillGetsThrough() {
        val t = TalkOver()
        t.hears(5.0, 150)
        // Someone talking, let through only in bursts: two frames in every five.
        var stoppedAfter = -1
        for (i in 0 until 80) {
            if (TalkOver.Step.CUT_IN in t.hears(if (i % 5 < 2) 450.0 else 30.0, 1)) { stoppedAfter = i; break }
        }
        assertTrue("stopped after frame $stoppedAfter", stoppedAfter in 38..65)
    }

    @Test fun strayLoudFramesDoNotStopTheAssistant() {
        val t = TalkOver()
        t.hears(5.0, 150)
        // What echo cancelling lets slip now and then: one loud frame in every second.
        val steps = ArrayList<TalkOver.Step>()
        repeat(500) { i -> steps += t.hears(if (i % 50 == 0) 320.0 else 5.0, 1) }
        assertTrue(steps.isEmpty())
    }

    @Test fun theCallersVoiceIsNotLearnedAsEcho() {
        val t = TalkOver()
        t.hears(5.0, 150)
        val before = t.bar
        t.hears(190.0, 100)   // just under the bar for two seconds
        assertTrue("the bar must not creep up after the caller", t.bar < before * 1.5)
    }

    @Test fun nobodyCanCutInWhileTheLineIsBeingMeasured() {
        val t = TalkOver()
        assertTrue(t.hears(4000.0, TalkOver.WARM_UP - 1).isEmpty())
    }

    @Test fun aShortSoundTurnsTheVoiceDownAndUpAgain() {
        val t = TalkOver()
        t.hears(20.0, 100)
        assertEquals("a knock", listOf(TalkOver.Step.SUSPECT), t.hears(3000.0, 6))
        assertEquals(listOf(TalkOver.Step.CLEAR), t.hears(20.0, 40))
    }

    @Test fun aLoudEchoIsLearnedAndIgnored() {
        // No echo cancelling at all: the assistant comes back at full strength.
        val t = TalkOver()
        val steps = ArrayList<TalkOver.Step>()
        repeat(400) { i -> steps += t.hears(if (i % 5 == 0) 900.0 else 3000.0, 1) }
        assertFalse(TalkOver.Step.CUT_IN in steps)
    }

    @Test fun afterThreeFalseAlarmsItStopsTrying() {
        val t = TalkOver()
        t.hears(20.0, 100)
        repeat(3) { t.mistaken() }
        assertFalse(t.trusted)
        assertTrue(t.hears(6000.0, 100).isEmpty())
    }

    @Test fun aRealInterruptionRestoresTrust() {
        val t = TalkOver()
        t.hears(20.0, 100)
        t.mistaken(); t.mistaken(); t.confirmed(); t.mistaken()
        assertTrue(t.trusted)
    }

    private fun tone(level: Int) = ShortArray(320) { i -> (if (i % 2 == 0) level else -level).toShort() }

    @Test fun theBarKeepsAssistantLeftoverOutOfTheCallersWords() {
        val v = Vad()
        repeat(30) { v.feed(tone(0)) }
        repeat(40) { v.feed(tone(900), bar = 2000.0) }
        assertFalse(v.speaking)
        repeat(5) { v.feed(tone(900)) }
        assertTrue("the same sound with nothing playing is someone talking", v.speaking)
    }

    @Test fun wordsSpokenWhileCuttingInAreKept() {
        val v = Vad()
        repeat(30) { v.feed(tone(0), bar = 200.0) }
        // Half a second of a caller made quiet by echo cancelling, then they are noticed.
        repeat(25) { i -> v.feed(tone(if (i % 2 == 0) 260 else 120), bar = 200.0) }
        v.begin(TalkOver.CUT_IN_FRAMES)
        assertTrue(v.speaking)
        repeat(20) { v.feed(tone(2500)) }
        var out: Pcm? = null
        repeat(60) { v.feed(tone(0))?.let { out = it } }
        assertTrue("the half second before they were noticed is in what goes to be transcribed", out!!.durationMs >= 900)
    }

    @Test fun rupeesIsSpelledTheWayTheVoiceSaysItInEnglish() {
        assertEquals("fifty रुपीज़ का है", Speech.spoken("50 rupees का है"))
        assertEquals("one hundred sixty रुपीज़", Speech.spoken("Rs. 160"))
        assertEquals("one रुपीज़", Speech.spoken("1 rupee"))
    }

    @Test fun finishedSentencesAreSpokenWhileTheReplyIsStillArriving() {
        val soFar = "जी, Veg Classic Burger 50 rupees का है। कितने burger चा"
        val end = OrderAgent.sentenceEnd(soFar, 0)
        assertEquals("जी, Veg Classic Burger 50 rupees का है।", soFar.substring(0, end))
        // Nothing is said until a sentence is complete, and a lone "जी।" waits for company.
        assertEquals(0, OrderAgent.sentenceEnd("जी, Veg Classic Burger 50 rupees का है।", 0))
        assertEquals(0, OrderAgent.sentenceEnd("जी। आपका", 0))
        // "Rs. 50" is not the end of a sentence.
        assertEquals(0, OrderAgent.sentenceEnd("Total Rs. 50 hai aur", 0))
        // From where the last one ended.
        val two = "पहला sentence यहाँ ख़त्म। दूसरा sentence भी ख़त्म है? तीसरा अभी"
        val first = OrderAgent.sentenceEnd(two, 0)
        assertEquals(first, OrderAgent.sentenceEnd(two, first).coerceAtMost(first))
    }

    /** A vowel: a pitch with overtones. [from] leaves out the lowest ones, as a phone line does. */
    private fun wave(hz: Double, secs: Double, level: Int = 6000, from: Int = 1): ShortArray =
        ShortArray((16000 * secs).toInt()) { i ->
            val t = i / 16000.0
            var v = 0.0
            for (k in from..from + 5) v += sin(2 * PI * k * hz * t) / (k - from + 1)
            (level * v / 2.5).toInt().toShort()
        }

    private fun hiss(secs: Double, level: Int = 6000, smooth: Double = 0.85): ShortArray {
        val r = java.util.Random(7)
        var prev = 0.0
        return ShortArray((16000 * secs).toInt()) {
            prev = smooth * prev + (1 - smooth) * (r.nextDouble() * 2 - 1)
            (prev * level / (1 - smooth) / 2.2).toInt().coerceIn(-32000, 32000).toShort()
        }
    }

    private fun voice(samples: ShortArray) = Voicing.check(Pcm(samples, 16000))
    private fun Voicing.Result.told() = "$voiced of $loud windows had a voice's pitch"

    @Test fun aVoiceIsToldFromANoise() {
        for ((what, sound) in listOf(
            "a man's voice" to wave(120.0, 0.5), "a woman's voice" to wave(230.0, 0.5), "one short word" to wave(160.0, 0.25),
            // A word with noise around it is still a voice.
            "a word in some noise" to hiss(0.3, 800) + wave(150.0, 0.6) + hiss(0.3, 800)
        )) voice(sound).let { assertTrue("$what: ${it.told()}", it.isVoice) }

        for ((what, sound) in listOf(
            "a chair scraping" to hiss(0.9), "a knock" to hiss(0.12), "a hiss" to hiss(2.0, smooth = 0.0),
            "a fan or traffic" to hiss(2.0, smooth = 0.97), "a rumble" to hiss(0.5, smooth = 0.97), "mains hum" to wave(50.0, 1.0),
            "silence" to ShortArray(16000), "too short to tell" to ShortArray(200)
        )) voice(sound).let {
            assertFalse("$what: ${it.told()}", it.isVoice)
            // Nowhere near being taken for one, either.
            assertTrue("$what: ${it.told()}", it.share < 0.09)
        }
        assertTrue(voice(ShortArray(16000)).isNoise)
        assertTrue(voice(hiss(0.12)).isNoise)
    }

    @Test fun aVoiceOnAPhoneLineIsStillAVoice() {
        // A phone line carries nothing below 300 Hz: the pitch itself is gone, its overtones remain.
        assertTrue("a man, overtones from 360 Hz up", Voicing.check(Pcm(wave(120.0, 0.4, from = 3), 16000)).isVoice)
        assertTrue("a woman, overtones from 440 Hz up", Voicing.check(Pcm(wave(220.0, 0.4, from = 2), 16000)).isVoice)
        assertTrue("a short yes", Voicing.check(Pcm(wave(140.0, 0.2, from = 3), 16000)).isVoice)
    }

    @Test fun aBareYesIsRecognisedAsOne() {
        for (yes in listOf("हाँ।", "हां", "जी हाँ", "हाँ जी।", "ok", "Okay.", "ठीक है", "हम्म", "yes")) assertTrue(yes, Speech.onlyAgreement(yes))
        for (more in listOf("हाँ confirm", "हाँ एक और coffee", "नहीं", "दो कर दो", "", "हाँ हाँ हाँ हाँ", "Rahul")) assertFalse(more, Speech.onlyAgreement(more))
    }

    @Test fun speechCanBePlayedWhileItIsStillArriving() {
        val s = PcmStream()
        assertEquals("nothing yet", 0, s.take(5)!!.size)
        s.add(ShortArray(160) { 7 })
        assertEquals(160, s.take(5)!!.size)
        assertEquals(0, s.take(5)!!.size)
        s.add(ShortArray(80) { 9 })
        s.end()
        assertEquals(80, s.take(5)!!.size)
        assertNull("all taken", s.take(5))
        assertEquals(15, s.durationMs)
        s.rewind()
        assertEquals(160, s.take(5)!!.size)
        assertTrue(PcmStream().apply { end() }.silent)
    }

    @Test fun onTheDirectLineSomeoneBehindTheCallerIsNotTheCaller() {
        fun afterTheCallerSpoke() = Vad().apply {
            repeat(30) { feed(tone(0)) }
            repeat(40) { feed(tone(3000)) }     // the caller, at their usual loudness
            repeat(40) { feed(tone(0)) }
        }
        // While the assistant talks, a much quieter voice is heard on the line.
        val direct = afterTheCallerSpoke()
        repeat(10) { direct.feed(tone(600), bar = 200.0, muffled = false) }
        assertFalse("on the direct line that is someone in the background", direct.speaking)
        // With echo cancelling at work the caller themself comes through that quietly.
        val speaker = afterTheCallerSpoke()
        repeat(10) { speaker.feed(tone(600), bar = 200.0, muffled = true) }
        assertTrue(speaker.speaking)
    }

    @Test fun aWordInALotOfNoiseIsNotThrownAway() {
        // Too little of it is voice to be sure, but it is not called a noise either,
        // so it still goes to be transcribed.
        val noisy = hiss(3.0) + wave(150.0, 0.6) + hiss(1.0)
        assertFalse(Voicing.check(Pcm(noisy, 16000)).isNoise)
    }

    @Test fun everySpellingOfRupeesIsSaidInEnglish() {
        for (written in listOf("50 rupees", "50 rupee", "50 rupaye", "50 rupay", "50 रुपये", "50 रुपए", "₹50", "Rs 50", "Rs. 50", "rs.50")) {
            assertEquals(written, "fifty रुपीज़", Speech.spoken(written))
        }
        assertEquals("one thousand two hundred fifty रुपीज़", Speech.spoken("₹1,250"))
        assertEquals("two burgers, three coffees", Speech.spoken("2 burgers, 3 coffees"))
        // Words that only look like it are left alone.
        assertEquals("two burgers", Speech.spoken("2 burgers"))
        assertEquals("अरे रुको", Speech.spoken("अरे रुको"))
    }

    @Test fun wordsNextToALoudBangAreNotThrownOutWithIt() {
        // A door slams, far louder than the caller, who then speaks.
        val bang = hiss(0.08, 30000, smooth = 0.5)
        val sound = bang + ShortArray(3200) + wave(150.0, 0.5, level = 1200)
        voice(sound).let { assertTrue("${it.told()}", it.isVoice) }
        // And the bang alone is still not a voice.
        assertFalse(voice(bang + ShortArray(8000)).isVoice)
    }

    @Test fun wordsLateInALongStretchOfNoiseAreStillFound() {
        // Noise holds the line open for eight seconds before the caller speaks.
        val sound = hiss(8.0, 2500) + wave(140.0, 0.6)
        assertFalse("not thrown away as noise", voice(sound).isNoise)
    }

    @Test fun whatTheCallerWasSayingAsTheyHungUpIsKept() {
        val v = Vad()
        repeat(30) { v.feed(tone(0)) }
        repeat(25) { v.feed(tone(2500)) }          // half a second of speech, and then the line goes
        assertTrue(v.speaking)
        val last = v.flush()
        assertTrue(last != null && last.durationMs >= 500)
        assertFalse(v.speaking)
        // A blip is not words.
        repeat(30) { v.feed(tone(0)) }
        repeat(4) { v.feed(tone(2500)) }
        assertNull(v.flush())
        assertNull(Vad().flush())
    }

    @Test fun fixedLinesAreStoredTheWayTheyAreSpoken() {
        // Lines are stored a piece at a time and looked up a piece at a time. Splitting a
        // piece again must give back the same piece, or the stored sound is never found.
        val hours = Hours.parse("10:00-22:00")
        val all = Lines().all(Defaults.GREETING, "Sharma Sweets", hours, false) + Lines().all("", "Sharma Sweets", null, true) +
            Lines(english = true).all(Defaults.GREETING_ENGLISH, "Sharma Sweets", hours, false)
        for (line in all) {
            for (piece in Speech.split(line)) assertEquals(line, listOf(piece), Speech.split(piece))
        }
    }

    @Test fun statementsStayTogetherAndAQuestionStandsAlone() {
        val reply = "Rahul जी, 2 Cold Coffee, total 110 rupees है। Order आपके number ending 3 2 1 0 पर save कर रहा हूँ। Confirm कर दूँ?"
        val pieces = Speech.split(reply)
        // One request for the statements keeps the tone even across them.
        assertEquals(2, pieces.size)
        // Cutting in on the question at the end does not count as missing the total.
        assertEquals("Confirm कर दूँ?", pieces.last())
        assertFalse(pieces.last().contains("110"))
        assertEquals(reply, pieces.joinToString(" "))
        // Two lists and a question: the lists together, the question apart.
        val menu = "Drinks में Tea 15 rupees और Coffee 20 rupees हैं। Sides में Masala Fries 45 rupees और Cheese Slice 12 rupees हैं। कौन सा लेंगे?"
        assertEquals(listOf("कौन सा लेंगे?"), Speech.split(menu).drop(1))
        // A word or two stays with its neighbour.
        assertEquals(listOf("Thank you! Bye."), Speech.split("Thank you! Bye."))
        assertEquals(listOf("जी। Total 50 rupees है।"), Speech.split("जी। Total 50 rupees है।"))
        // A question is a piece of its own however short, so that the voice asks it as one.
        assertEquals(listOf("Hello?", "आप मुझे सुन पा रहे हैं?"), Speech.split("Hello? आप मुझे सुन पा रहे हैं?"))
        assertEquals(listOf("Order place हो गया।", "और कुछ?"), Speech.split("Order place हो गया। और कुछ?"))
        assertEquals(listOf("Total 110 rupees है।", "Confirm करूँ?"), Speech.split("Total 110 rupees है। Confirm करूँ?"))
        assertEquals(listOf("जी। और कुछ?"), Speech.split("जी। और कुछ?"))
    }

    @Test fun theCallerNeverHearsTheWordQuote() {
        assertEquals("price निकाल रहा हूँ।", OrderAgent.cleanForSpeech("Quote निकाल रहा हूँ।"))
        assertEquals("एक second, price check कर रहा हूँ।", OrderAgent.cleanForSpeech("एक second, quote check कर रहा हूँ।"))
        // Other words are left alone.
        assertEquals("Total 50 rupees है।", OrderAgent.cleanForSpeech("Total 50 rupees है।"))
        // A quantity price is said "per burger", in those words.
        assertEquals("5 या ज़्यादा हो तो per burger 45 rupees का पड़ता है।", OrderAgent.cleanForSpeech("5 या ज़्यादा हो तो हर burger 45 rupees का पड़ता है।"))
        assertEquals("45 rupees per piece", OrderAgent.cleanForSpeech("45 rupees प्रति piece"))
        assertEquals("हर दिन", OrderAgent.cleanForSpeech("हर दिन"))
        assertEquals("Green Garden और Green Cheesy दोनों", OrderAgent.cleanForSpeech("Green Garden व Green Cheesy दोनों"))
        assertEquals("वैसे 5 लेने पर", OrderAgent.cleanForSpeech("वैसे 5 लेने पर"))
    }

    @Test fun aNumberSaidInWordsIsCountedInCode() {
        assertEquals(listOf("9111222333"), Speech.phoneNumbersIn("नहीं, दूसरा number लिखो: नौ एक एक एक दो दो दो तीन तीन तीन।"))
        assertEquals(listOf("9876543210"), Speech.phoneNumbersIn("mera number hai nine eight seven six five four three two one zero"))
        assertEquals(listOf("9988776655"), Speech.phoneNumbersIn("double nine double eight डबल सात double six double five"))
        assertEquals(listOf("9876543210"), Speech.phoneNumbersIn("98765 43210 पर save कर दो"))
        assertEquals(listOf("9876543210"), Speech.phoneNumbersIn("+91 98765 43210"))
        // A quantity or a price is not a phone number.
        assertTrue(Speech.phoneNumbersIn("दो Veg Classic Burger और एक Cold Coffee, 155 rupees").isEmpty())
        assertTrue(Speech.phoneNumbersIn("नौ एक एक").isEmpty())
    }

    @Test fun scatteredBurstsDuringALongSentenceDoNotStopIt() {
        // What the phone heard while the assistant read an order back with nobody else talking:
        // a frame or two over the bar in some tenths of a second, for three seconds.
        val perTenth = listOf(1, 1, 0, 0, 2, 0, 0, 0, 1, 2, 0, 1, 1, 0, 1, 0, 2, 0, 4, 1, 1, 0, 2, 0, 1, 1, 0, 2, 2, 1)
        val t = TalkOver()
        t.hears(5.0, 150)
        val steps = ArrayList<TalkOver.Step>()
        for (n in perTenth) repeat(5) { i -> steps += t.hears(if (i < n) 700.0 else 5.0, 1) }
        assertFalse("stopped for scattered bursts: $steps", TalkOver.Step.CUT_IN in steps)
    }

    @Test fun aFloorIsWrittenDownTheSameHoweverItWasSaid() {
        assertEquals("3", Handover.floor("3"))
        assertEquals("3", Handover.floor("3rd floor"))
        assertEquals("3", Handover.floor("Floor 03"))
        assertEquals("12", Handover.floor("12th"))
        assertEquals("Ground", Handover.floor("ground floor"))
        assertEquals("Ground", Handover.floor("G"))
        assertEquals("Ground", Handover.floor("0"))
        assertEquals("Basement 1", Handover.floor("basement"))
        assertEquals("Basement 1", Handover.floor("B1"))
        assertEquals("3", Handover.floor("third"))
        assertEquals("3", Handover.floor("तीसरा floor"))
        assertEquals("deliver to basement 1", Handover.label("Basement 1"))
        assertEquals("Basement 2", Handover.floor("Basement 2"))
        assertEquals("Mezzanine", Handover.floor("Mezzanine floor"))
        assertEquals("", Handover.floor("  "))
        assertEquals("pickup", Handover.label(null))
        assertEquals("deliver to Sector 14", Handover.label("Sector 14"))
        assertEquals("deliver to floor 3", Handover.label("3"))
        assertEquals("deliver to the ground floor", Handover.label("Ground"))
    }

    @Test fun anOlderPosStillShowsStaffTheFloorAndTheCallingNumber() {
        // That script shows nothing but the notes.
        assertEquals("PICKUP", Handover.notes(null, "9876543210", "+919876543210", ""))
        assertEquals("DELIVER TO FLOOR 3. less spicy", Handover.notes("3", "9876543210", "9876543210", "less spicy"))
        // A different contact number: the number the call came from is not lost.
        assertEquals("DELIVER TO FLOOR 3. called from 9876543210", Handover.notes("3", "9111222333", "+91 98765 43210", ""))
        // A hidden number has nothing to add.
        assertEquals("PICKUP", Handover.notes(null, "9111222333", null, ""))
    }

    @Test fun aSentenceThatOnlyRepeatsTheOrderIsKnownForOne() {
        val menu = setOf("cold", "coffee", "masala", "fries", "veg", "classic", "burger", "chocolate", "frappe", "vegetable", "maggi")
        fun echo(s: String) = Speech.onlyEcho(s, menu)
        assertTrue(echo("जी, दो Cold Coffee और एक Masala Fries।"))
        assertTrue(echo("जी Isha जी, एक Chocolate Frappe।"))
        assertTrue(echo("एक Cold Coffee नोट कर लिया।"))
        assertTrue(echo("Okay, 5 Veg Classic Burger."))
        assertTrue(echo("जी, दो Cold Coffee, ठीक है।"))
        // Anything that tells the caller something is not an echo.
        assertFalse(echo("दो Cold Coffee?"))
        assertFalse(echo("जी।"))
        assertFalse(echo("जी, Dev जी।"))
        assertFalse(echo("एक Cold Coffee 55 rupees का है।"))
        assertFalse(echo("जी, एक Vegetable Maggi, कम spicy नोट कर लिया।"))
        assertFalse(echo("तो दो Cold Coffee और एक Masala Fries, total 155 rupees होगा, counter pickup।"))
        assertFalse(echo("Sorry, Cold Coffee अभी नहीं है।"))
        assertFalse(echo("जी, दो Cold Coffee, 5th floor पर delivery।"))
        assertEquals(listOf("जी।", "और कुछ?"), Speech.sentences("जी। और कुछ?"))
        assertEquals(listOf("Order place हो गया।", "Thank you Rahul जी!"), Speech.sentences("Order place हो गया। Thank you Rahul जी!"))
    }

    @Test fun aFloorIsSpokenAsAWord() {
        assertEquals("fifth floor पर delivery", Speech.spoken("5th floor पर delivery"))
        assertEquals("third floor पर पहुँचा देंगे", Speech.spoken("3rd floor पर पहुँचा देंगे"))
        assertEquals("second floor", Speech.spoken("2nd floor"))
        assertEquals("first floor", Speech.spoken("1st floor"))
        assertEquals("twelfth floor", Speech.spoken("12th floor"))
        assertEquals("twentieth floor", Speech.spoken("20th floor"))
        assertEquals("twenty first floor", Speech.spoken("21st floor"))
        assertEquals("fifth floor पर delivery", Speech.spoken("5वें floor पर delivery"))
        assertEquals("third floor", Speech.spoken("3रे floor"))
        assertEquals("second floor", Speech.spoken("2 रा floor"))
        // A plain number is still a plain number, and the money is untouched.
        assertEquals("five रात को", Speech.spoken("5 रात को"))
        assertEquals("floor three", Speech.spoken("floor 3"))
        assertEquals("total one hundred fifty five " + Speech.RUPEES + " होगा, third floor पर delivery", Speech.spoken("total 155 rupees होगा, 3rd floor पर delivery"))
    }

    @Test fun aQuestionIsAskedWithoutTheNameInFront() {
        assertEquals("Counter pickup या floor पर delivery?", Speech.bareQuestion("Kabir जी, counter pickup या floor पर delivery?"))
        assertEquals("Confirm करूँ?", Speech.bareQuestion("जी Tara जी, Confirm करूँ?"))
        assertEquals("Counter pickup या floor पर delivery?", Speech.bareQuestion("नाम Neha जी, counter pickup या floor पर delivery?"))
        // Not a question, or no name in front: left alone.
        assertEquals("Thank you Rahul जी!", Speech.bareQuestion("Thank you Rahul जी!"))
        assertEquals("Rahul जी, order place हो गया।", Speech.bareQuestion("Rahul जी, order place हो गया।"))
        assertEquals("Confirm करूँ?", Speech.bareQuestion("Confirm करूँ?"))
        assertEquals("Rahul जी?", Speech.bareQuestion("Rahul जी?"))
    }

    @Test fun aBareHelloIsKnownForOne() {
        for (hello in listOf("Hello.", "हेलो", "Hello hello?", "हेलो जी", "नमस्ते", "Hi")) assertTrue(hello, Speech.onlyHello(hello))
        // The business's own name may follow the hello.
        assertTrue(Speech.onlyHello("Hello, Sharma Sweets?", "Sharma Sweets"))
        assertFalse(Speech.onlyHello("Hello, Sharma Sweets?"))
        for (more in listOf("Hello, एक Cold Coffee चाहिए", "हाँ", "जी", "Hello क्या क्या है आपके पास", "", "Hello मुझे order करना है")) assertFalse(more, Speech.onlyHello(more))
    }

    @Test fun theNumberAnOrderIsSavedUnder() {
        val caller = "+919876543210"
        fun number(given: String, calling: String? = caller, heard: List<String> = emptyList(), garbled: Boolean = false) =
            OrderAgent.contactNumber(given, calling, heard, garbled)
        // Nothing dictated: the number they are calling from.
        assertEquals(caller to null, number(""))
        // The assistant passing that number's own last four digits changes nothing.
        assertEquals(caller to null, number("3210"))
        assertEquals(caller to null, number("9876543210"))
        // A dictated number is found by its last four digits, and saved whole.
        assertEquals("9111222333" to null, number("2333", heard = listOf("9111222333")))
        assertEquals("9111222333" to null, number("9111222333", heard = listOf("9111222333")))
        // The latest of two numbers ending the same way.
        assertEquals("8111222333" to null, number("2333", heard = listOf("9111222333", "8111222333")))
        // A number the caller never said is refused, and the assistant is told theirs.
        val wrong = number("9111222334", heard = listOf("9111222333"))
        assertNull(wrong.first); assertTrue(wrong.second!!.contains("2 3 3 3"))
        // Four digits from nowhere, with nothing dictated: the calling number stands.
        assertEquals(caller to null, number("1234"))
        // A try at a number that did not come through as ten digits is asked for again.
        assertNull(number("4321", garbled = true).first)
        assertNull(number("", garbled = true).first)
        // Hidden calling number: the dictated one, or nothing if none was given.
        assertEquals("9111222333" to null, number("", calling = null, heard = listOf("9111222333")))
        assertEquals("9111222333" to null, number("2333", calling = null, heard = listOf("9111222333")))
        assertEquals(null to null, number("", calling = null))
        assertNull(number("2333", calling = null).first)
        assertTrue(number("2333", calling = null).second != null)
    }

    @Test fun aRunOfDigitsSoundsLikeANumber() {
        assertTrue(Speech.soundsLikeANumber("नौ एक एक एक दो दो दो तीन तीन"))        // nine of the ten
        assertTrue(Speech.soundsLikeANumber("मेरा number 98765 432 है"))
        assertTrue(Speech.soundsLikeANumber("nine eight double seven six five"))
        assertFalse(Speech.soundsLikeANumber("दो Cold Coffee और एक Masala Fries"))
        assertFalse(Speech.soundsLikeANumber("5 Veg Classic Burger और 12 Masala Fries"))
        assertFalse(Speech.soundsLikeANumber("तीसरा floor"))
    }

    @Test fun deliveryIsOnlyToThePlacesTheOwnerListed() {
        val floors = Areas.parse("Ground, 1-10, Basement 1")
        assertTrue(Areas.floorsOnly(floors))
        fun served(f: String) = Areas.match(f, floors) != null
        for (f in listOf("1", "5", "6th floor", "10", "10th", "Ground", "G", "basement", "Basement 1", "B1")) assertTrue(f, served(f))
        for (f in listOf("11", "12th floor", "15", "100", "Basement 2", "B2", "Terrace", "Mezzanine", "parking", "")) assertFalse(f, served(f))
        assertEquals("6", Areas.match("6th floor", floors))
        // A lower building with no basement.
        val low = Areas.parse("0-6")
        assertFalse(Areas.match("Basement 1", low) != null)
        assertFalse(Areas.match("7", low) != null)
        assertTrue(Areas.match("6", low) != null)
        assertEquals("the ground floor, floors 1 to 10 and basement 1", Areas.describe(floors))
        assertEquals("the ground floor and floors 1 to 6", Areas.describe(low))
        // Named areas: matched without caring about case or spaces, never by floor.
        val sectors = Areas.parse("Sector 14; Sector 15\nGreen Park")
        assertFalse(Areas.floorsOnly(sectors))
        assertEquals("Sector 15", Areas.match("sector15", sectors))
        assertEquals("Green Park", Areas.match("House 12, Green Park", sectors))
        assertNull(Areas.match("Sector 16", sectors))
        assertEquals("Sector 14, Sector 15 and Green Park", Areas.describe(sectors))
        // No list: wherever the caller said.
        assertEquals("12 MG Road", Areas.match(" 12 MG Road ", emptyList()))
        assertNull(Areas.match("  ", emptyList()))
    }

    @Test fun theFloorACallerSaidIsReadFromTheirWords() {
        assertEquals(listOf("5"), Handover.floorsIn("दो Cold Coffee भेज दो, पाँचवें floor पर delivery चाहिए।"))
        assertEquals(listOf("5"), Handover.floorsIn("Delivery चाहिए 5th floor पर।"))
        assertEquals(listOf("5"), Handover.floorsIn("Delivery चाहिए 5वें floor पर।"))
        assertEquals(listOf("3"), Handover.floorsIn("3rd floor."))
        assertEquals(listOf("2"), Handover.floorsIn("floor number 2 पर 3 burger भेज दो"))
        assertEquals(listOf("3"), Handover.floorsIn("तीन burger तीसरी मंज़िल पर"))
        assertEquals(listOf("12"), Handover.floorsIn("बारहवें floor पर भेज दो"))
        assertEquals(listOf("Ground"), Handover.floorsIn("ground floor पर ही हूँ"))
        assertEquals(listOf("Basement 1"), Handover.floorsIn("basement में दो Cold Coffee भेज दो"))
        assertEquals(listOf("Basement 2"), Handover.floorsIn("basement 2 में"))
        assertEquals(listOf("3", "4"), Handover.floorsIn("तीसरा floor नहीं, चौथा floor"))
        // "दो" is two, and is also the end of "कर दो" and "भेज दो". Only plain wording is a floor.
        assertEquals(emptyList<String>(), Handover.floorsIn("Delivery कर दो।"))
        assertEquals(emptyList<String>(), Handover.floorsIn("Delivery कर दो।", asked = true))
        assertEquals(emptyList<String>(), Handover.floorsIn("दो Cold Coffee भेज दो floor पर"))
        assertEquals(emptyList<String>(), Handover.floorsIn("floor पर दो Cold Coffee भेज दो"))
        assertEquals(emptyList<String>(), Handover.floorsIn("एक burger और दो coffee", asked = true))
        assertEquals(listOf("2"), Handover.floorsIn("दूसरे floor पर भेज दो"))
        assertEquals(listOf("2"), Handover.floorsIn("floor दो"))
        assertEquals(listOf("2"), Handover.floorsIn("floor number दो पर"))
        assertEquals(listOf("2"), Handover.floorsIn("दो", asked = true))
        assertEquals(listOf("2"), Handover.floorsIn("जी, दो पर", asked = true))
        // A number is only a floor when it stands by the word, or answers "which floor?".
        assertEquals(emptyList<String>(), Handover.floorsIn("दो Cold Coffee और 5 Veg Classic Burger"))
        assertEquals(emptyList<String>(), Handover.floorsIn("तीसरा।"))
        assertEquals(listOf("3"), Handover.floorsIn("तीसरा।", asked = true))
        assertEquals(listOf("5"), Handover.floorsIn("5", asked = true))
        assertEquals(listOf("3"), Handover.floorsIn("third", asked = true))
    }

    private val smallMenu = Menu(listOf(
        MenuItem("Coffee", 20.0, "Drinks", null, null), MenuItem("Cold Coffee", 55.0, "Drinks", null, null),
        MenuItem("Cold Drink", 20.0, "Drinks", null, null), MenuItem("Diet coke", 40.0, "Drinks", null, null),
        MenuItem("Veg Classic Burger", 50.0, "Burger", 45.0, 5), MenuItem("Veg Big Classic Burger", 60.0, "Burger", 55.0, 5),
        MenuItem("Green Garden Burger", 65.0, "Burger", 60.0, 5), MenuItem("Green Cheesy Burger", 65.0, "Burger", 60.0, 5),
        MenuItem("Masala Fries", 45.0, "Sides", 40.0, 3), MenuItem("Cheese Slice", 12.0, "Sides", null, null),
        MenuItem("Cheese Maggi", 45.0, "Maggi", 40.0, 5), MenuItem("Peri Peri Maggi", 45.0, "Maggi", 40.0, 5),
        MenuItem("Chocolate Frappe", 90.0, "Drinks", null, null), MenuItem("Combo burger", 99.0, "Burger", null, null)
    ))

    @Test fun whatIsTrueMayBeSaid() {
        val facts = Facts(smallMenu)
        val quoted = setOf(155L, 110L, 225L)
        fun wrong(s: String, caller: String = "") = facts.problem(s, facts.menuAmounts + quoted + 5000L, quoted, caller.lowercase())
        for (fine in listOf(
            "Burger में Veg Classic Burger 50 rupees का है, Veg Big Classic 60 का, और Green Garden और Green Cheesy दोनों 65 rupees के हैं।",
            "इसके अलावा Combo burger 99 rupees का है।",
            "5 या ज़्यादा लेने पर Veg Classic Burger 45 rupees per burger, और Veg Big Classic Burger 55 rupees per burger।",
            "Masala Fries 3 या ज़्यादा लेने पर 5 rupees कम, per piece।",
            "Peri Peri Maggi और Cheese Maggi दोनों 45 rupees के हैं।",
            "तो दो Cold Coffee और एक Masala Fries, total 155 rupees होगा, 3rd floor पर delivery।",
            "5 Veg Classic Burger, 45 rupees each, 225 rupees के होंगे।",
            "Order 3 2 1 0 वाले number पर save होगा।",
            "Sorry, pizza नहीं है हमारे पास।",
            "Coke की जगह Cold Drink 20 rupees का है, या Diet coke 40 rupees का है।",
            "Order place हो गया। Counter से pickup कर लीजिए, payment वहीं cash या UPI से।",
            "हमारे पास Drinks, Burger, Sides, Maggi और Snacks हैं।",
            "जी, Chicken Burger नहीं है हमारे पास।",
            "Phone पर discount नहीं मिलता, counter पर staff बता देंगे।",
            "Delivery में कितना time लगेगा यह मुझे पक्का नहीं पता।",
            "Veg Classic Burger अच्छा option है, और साथ में Masala Fries या Cold Coffee भी ले सकते हैं।",
            "जी, एक second, total check कर रहा हूँ।",
            "Sorry, delivery सिर्फ 10th floor तक और basement 1 में होती है।",
            Lines().CALL_BACK, Defaults.CALLBACK_LINE_ENGLISH, Lines().NOT_SURE, "वो भी staff call पर बता देंगे।"
        )) assertNull(fine, wrong(fine))
        assertEquals("हमने आपका number note कर लिया है, staff member आपको shortly call करेंगे।", Lines().CALL_BACK)
        // What the caller brought up may be said back to them.
        assertNull(wrong("Cold Coffee 55 rupees का है, 10 rupees में नहीं दे सकते।", caller = "Cold Coffee 10 रुपये में लगा दो"))
        assertNull(wrong("Paneer Burger की जगह Veg Classic Burger ले सकते हैं।", caller = "paneer burger है क्या"))
        assertNull(wrong("ठीक है, 10 minute में आ जाइए।", caller = "मैं 10 minute में आ रहा हूँ"))
    }

    @Test fun whatIsMadeUpIsCaught() {
        val facts = Facts(smallMenu)
        fun wrong(s: String, caller: String = "") = facts.problem(s, facts.menuAmounts + 155L, setOf(155L), caller.lowercase())
        // A price that is on no menu.
        assertTrue(wrong("Cold Coffee 70 rupees का है।")!!.contains("70"))
        assertTrue(wrong("Chocolate Frappe ₹95 का है।")!!.contains("95"))
        // A real price, said of the wrong item.
        assertTrue(wrong("Cold Coffee 60 rupees का है।")!!.contains("60"))
        assertTrue(wrong("Veg Classic Burger 65 rupees का है।")!!.contains("65"))
        // The same in plain English, where other words stand between the item and its price.
        assertTrue(wrong("The menu says Cold Coffee is 60 rupees.")!!.contains("60"))
        assertTrue(wrong("Looking at the menu again: Cold Coffee is listed under Drinks at 65 rupees.")!!.contains("65"))
        assertNull(wrong("The menu says Cold Coffee is 55 rupees."))
        assertNull(wrong("A Veg Classic Burger costs 50 rupees and Masala Fries are 45 rupees."))
        // A total nobody worked out.
        assertTrue(wrong("तो दो Cold Coffee, total 120 rupees होगा।")!!.contains("120"))
        assertTrue(wrong("दो Cold Coffee 110 rupees के होंगे।")!!.contains("110"))
        // Items the business does not sell, offered as if it did.
        assertTrue(wrong("हमारे पास Paneer Burger भी है।")!!.contains("Paneer Burger"))
        assertTrue(wrong("Large Cold Coffee भी मिल जाएगी।")!!.contains("Large Cold Coffee"))
        assertTrue(wrong("Cheese Burger try करेंगे क्या?")!!.contains("Cheese Burger"))
        assertTrue(wrong("Hot Coffee 20 rupees की है।")!!.contains("Hot Coffee"))
        // Offers, and promises of time.
        assertNotNull(wrong("आज burger पर 10% discount है।"))
        assertNotNull(wrong("दो लेने पर एक free मिलेगा।"))
        assertNotNull(wrong("आपका order 10 minute में आ जाएगा।"))
        assertNotNull(wrong("15-20 मिनट में पहुँच जाएगा।"))
        // What is popular, said on a real call on 24 Nov 2026: nobody told it that.
        assertNotNull(wrong("पर अगर आप चाहें तो Burger में Veg Classic Burger 50 rupees का है, और Drinks में Cold Coffee 55 rupees का है, ये दोनों लोग अक्सर लेते हैं।"))
        assertNotNull(wrong("Veg Classic Burger हमारा best-seller है।"))
        assertNotNull(wrong("Cold Coffee यहाँ बहुत popular है।"))
        assertNull(wrong("जी, मैं किसी category को \"best\" नहीं बता पाऊँगा।"))
        assertNull(wrong("Veg Classic Burger अच्छा option है, 50 rupees का।"))
        assertNull(wrong("कौन सा popular है यह मुझे पक्का नहीं पता।", caller = "सबसे popular क्या है"))
        // The owner's own notes are known: what they say may be said.
        val withNotes = Facts(smallMenu, "Orders above 500 get 10% off. Delivery takes about 15 minutes.")
        assertNull(withNotes.problem("500 rupees से ऊपर के order पर 10% discount है।", withNotes.menuAmounts, emptySet(), ""))
        assertNull(withNotes.problem("Delivery में करीब 15 minute लगते हैं।", withNotes.menuAmounts, emptySet(), ""))
    }
}
