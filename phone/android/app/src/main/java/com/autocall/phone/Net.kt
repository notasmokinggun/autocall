package com.autocall.phone

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    /** Speech has to be quick or it is useless on a live call, so it gives up sooner. */
    val speech: OkHttpClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    val JSON = "application/json; charset=utf-8".toMediaType()
}

object Net {
    /** True when the phone has a working internet connection. If Android cannot say, assume it has. */
    fun online(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)
}

class PosException(message: String) : IOException(message)

/** Talks to the doPost webhook in phone.gs. */
class PosClient(private val url: String, private val key: String) : OrderSink {

    private fun call(action: String, fill: (JSONObject) -> Unit = {}): JSONObject {
        if (url.isBlank() || key.isBlank()) throw PosException("POS URL or key is not set")
        val body = JSONObject().put("action", action).put("key", key).also(fill)
        // Apps Script answers a POST with a redirect to the real response; OkHttp follows it.
        val req = Request.Builder().url(url).post(body.toString().toRequestBody(Http.JSON)).build()
        Http.client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw PosException("POS answered HTTP ${resp.code}")
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw PosException(
                    "POS did not return JSON. Check that the web app is deployed with access set to Anyone " +
                        "and that the URL ends in /exec."
                )
            }
            return json
        }
    }

    fun ping(): Boolean = call("ping").optBoolean("ok")

    fun fetchMenu(): Menu {
        val json = call("menu")
        if (!json.optBoolean("ok")) throw PosException("POS menu error: ${json.optString("error")}")
        return Menu.fromJson(json.getJSONArray("menu"))
    }

    /**
     * Returns the server's JSON: {ok, id, total} or {ok:false, error, unknown:[...]}.
     * With replace = true, this call's order is rewritten if staff have not picked it up yet.
     */
    override fun createOrder(
        callId: String, name: String, phone: String?, lines: List<OrderLine>, notes: String, replace: Boolean,
        calledFrom: String?, deliverTo: String?
    ): JSONObject =
        call("create_order") { body ->
            body.put("callId", callId)
            body.put("name", name)
            body.put("phone", phone ?: "")
            body.put("calledFrom", calledFrom ?: "")
            body.put("handover", if (deliverTo == null) "pickup" else "delivery")
            // "floor" for a POS script written for delivery inside one building; "address" for any other.
            body.put("floor", deliverTo ?: "")
            body.put("address", deliverTo ?: "")
            // An older POS script knows none of the three fields above and shows only the
            // notes, so they are written into the notes as well. A current one takes the
            // caller's own notes from plainNotes and ignores the rest.
            body.put("notes", Handover.notes(deliverTo, phone, calledFrom, notes))
            body.put("plainNotes", notes)
            if (replace) body.put("replace", true)
            body.put("items", JSONArray().apply {
                for (l in lines) put(JSONObject().put("name", l.name).put("qty", l.qty))
            })
        }

    override fun cancelOrder(callId: String): JSONObject =
        call("cancel_order") { body -> body.put("callId", callId) }

    override fun requestCallback(callId: String, name: String, phone: String?, calledFrom: String?, reason: String): JSONObject =
        call("request_callback") { body ->
            body.put("callId", callId)
            body.put("name", name)
            body.put("phone", phone ?: "")
            body.put("calledFrom", calledFrom ?: "")
            body.put("reason", reason)
        }

    fun logCall(
        callId: String, startedAtIso: String, phone: String?, durationSec: Long,
        outcome: String, summary: String, transcript: String
    ) {
        call("log_call") { body ->
            body.put("callId", callId)
            body.put("startedAt", startedAtIso)
            body.put("phone", phone ?: "")
            body.put("durationSec", durationSec)
            body.put("outcome", outcome)
            body.put("summary", summary)
            body.put("transcript", transcript)
        }
    }
}

class SpeechException(message: String) : IOException(message)

/** Sarvam AI speech-to-text and text-to-speech (REST). */
class SarvamClient(private val ctx: Context, private val cfg: Config) {
    /** An English voice says "rupees" as it is written; only the Hindi voice needs it spelled out. */
    private val english = cfg.language.startsWith("en")

    private fun errorText(code: Int, body: String): String {
        val msg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull()
        return "HTTP $code" + (if (!msg.isNullOrBlank()) ": $msg" else "")
    }

    /** Every answer from the speech service passes through here: 402 is how it says the credit has run out. */
    private fun noteCredit(code: Int) {
        if (code == 402) {
            if (!cfg.speechCreditOut) L.e("The speech service's credit has run out. Add credit on the Sarvam dashboard; until then calls are left to ring.")
            cfg.speechCreditOut = true
        } else if (code in 200..299) {
            cfg.speechCreditOut = false
        }
    }

    /** Transcribes one utterance. keyterms bias recognition towards menu item names. */
    fun transcribe(wav: ByteArray, keyterms: List<String>): String {
        val hints = if (cfg.sttModel.startsWith("saaras:v4")) keyterms else emptyList()
        var (code, text) = sttRequest(wav, hints)
        // Busy for a moment: one more try is worth the caller's half second.
        if (code == 429 || code >= 500) {
            Thread.sleep(400)
            sttRequest(wav, hints).let { code = it.first; text = it.second }
        }
        if (code in 200..299) return JSONObject(text).optString("transcript").trim()
        // The hints are optional. If the service objects to them (it rejects the whole
        // request over one bad name), the caller must still be heard: try without.
        if (code == 400 && hints.isNotEmpty()) {
            L.e("Speech-to-text refused the menu hints (${errorText(code, text)}), retrying without them")
            val (code2, text2) = sttRequest(wav, emptyList())
            if (code2 in 200..299) return JSONObject(text2).optString("transcript").trim()
            throw SpeechException("Speech-to-text failed, ${errorText(code2, text2)}")
        }
        throw SpeechException("Speech-to-text failed, ${errorText(code, text)}")
    }

    private fun sttRequest(wav: ByteArray, keyterms: List<String>): Pair<Int, String> {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "utterance.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", cfg.sttModel)
            .addFormDataPart("language_code", cfg.language)
        // codemix keeps English words in Latin script and Hindi in Devanagari.
        if (cfg.sttModel.startsWith("saaras")) form.addFormDataPart("mode", "codemix")
        if (keyterms.isNotEmpty()) form.addFormDataPart("keyterms", JSONArray(keyterms).toString())
        val req = Request.Builder()
            .url("https://api.sarvam.ai/speech-to-text")
            .header("api-subscription-key", cfg.sarvamKey)
            .post(form.build())
            .build()
        Http.speech.newCall(req).execute().use { resp ->
            noteCredit(resp.code)
            return resp.code to resp.body?.string().orEmpty()
        }
    }

    /**
     * Fixed lines live in the app's files folder (not the cache, which Android may empty),
     * so they can be spoken even when the speech service cannot be reached.
     */
    private fun storeFile(text: String): File {
        val key = sha1("${cfg.ttsModel}|${cfg.voice}|${cfg.language}|raw|${Speech.spoken(text, english)}")
        return File(File(ctx.filesDir, "voice").apply { mkdirs() }, "$key.wav")
    }

    /** A stored line, or null if it has not been prepared. Never touches the network. */
    fun stored(text: String): Pcm? {
        val f = storeFile(text)
        return if (f.exists()) runCatching { Wav.decode(f.readBytes()) }.getOrNull() else null
    }

    /**
     * Prepares the fixed lines ahead of a call and removes ones no longer in use.
     * Returns how many of them are ready.
     */
    fun prepare(lines: List<String>): Int {
        var ready = 0
        val keep = HashSet<String>()
        // Lines are spoken a sentence at a time, and looked up that way, so that is how
        // they are stored. A goodbye stored whole would never be found.
        for (line in lines.flatMap { Speech.split(it) }.distinct()) {
            keep.add(storeFile(line).name)
            if (stored(line) != null) { ready++; continue }
            try {
                synthesize(line, keep = true)
                ready++
            } catch (e: Exception) {
                L.e("Could not prepare a voice line", e)
            }
        }
        File(ctx.filesDir, "voice").listFiles()?.forEach { if (it.name !in keep) it.delete() }
        File(ctx.cacheDir, "tts").deleteRecursively() // where earlier versions kept them
        return ready
    }

    /**
     * Says [text] into [into], a little at a time as the voice service makes it, so
     * playing can begin with the first of it. A stored line is used if there is one.
     * [onSound] is called each time more of it has arrived; once it answers no (the
     * caller has cut in), the rest is not fetched.
     *
     * Returns false if the line broke off part of the way through, so the caller heard
     * only the start of it. Throws if nothing at all could be said.
     */
    fun speak(text: String, into: PcmStream, onSound: () -> Boolean = { true }): Boolean {
        stored(text)?.let { into.add(it.samples); into.end(); onSound(); return true }
        val body = JSONObject()
            .put("text", Speech.spoken(text, english).take(2400))
            .put("language_code", cfg.language)
            .put("model", cfg.ttsModel)
            .put("speech_sample_rate", into.rate)
            .put("output_audio_codec", "linear16")   // plain samples, no file wrapper
            .put("enable_preprocessing", false)
            .put("speaker", cfg.voice)
        val req = Request.Builder()
            .url("https://api.sarvam.ai/text-to-speech/stream")
            .header("api-subscription-key", cfg.sarvamKey)
            .post(body.toString().toRequestBody(Http.JSON))
            .build()
        var sent = 0
        try {
            for (attempt in 1..2) {
                Http.speech.newCall(req).execute().use { resp ->
                    noteCredit(resp.code)
                    if (!resp.isSuccessful) {
                        val raw = resp.body?.string().orEmpty()
                        // Busy for a moment: one more try is worth the caller's half second.
                        if (attempt == 1 && (resp.code == 429 || resp.code >= 500)) { Thread.sleep(400); return@use }
                        throw SpeechException("Text-to-speech failed, ${errorText(resp.code, raw)}")
                    }
                    val input = resp.body?.byteStream() ?: throw SpeechException("Text-to-speech returned no audio")
                    val buf = ByteArray(8192)
                    var carry = 0 // a sample is two bytes; a read can end in the middle of one
                    while (true) {
                        val n = input.read(buf, carry, buf.size - carry)
                        if (n < 0) break
                        val have = carry + n
                        val whole = have and 1.inv()
                        if (whole > 0) {
                            val samples = ShortArray(whole / 2)
                            ByteBuffer.wrap(buf, 0, whole).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                            into.add(samples)
                            sent += samples.size
                            if (!onSound()) { into.end(); return true }
                        }
                        carry = have - whole
                        if (carry == 1) buf[0] = buf[whole]
                    }
                    if (sent == 0) throw SpeechException("Text-to-speech returned empty audio")
                    into.end()
                    return true
                }
            }
            throw SpeechException("Text-to-speech is busy")
        } catch (e: Exception) {
            // Cut short part of the way through: what arrived has been said, the rest is lost.
            if (sent > 0) { into.end(); L.e("The voice was cut short", e); return false }
            into.fail()
            throw e
        }
    }

    /**
     * One tiny real request, to find out whether the speech service will serve this
     * account right now. Throws, with the service's own reason, if it will not.
     */
    fun alive() {
        speak("ठीक", PcmStream())
    }

    /** Text to 16 kHz mono PCM, all at once. With keep = true the result is stored for next time. */
    fun synthesize(text: String, keep: Boolean = false): Pcm {
        stored(text)?.let { return it }
        val cacheFile = storeFile(text)

        val body = JSONObject()
            // Numbers are spelled out in English before the voice sees them.
            .put("text", Speech.spoken(text, english).take(2400))
            .put("language_code", cfg.language)
            .put("model", cfg.ttsModel)
            .put("speech_sample_rate", Pcm.RATE)
            .put("output_audio_codec", "wav")
            // The service's own tidying turns "60 rupees" into "साठ रुपये". The text is
            // already spelled the way it should be said (see Speech.spoken), so it is off.
            .put("enable_preprocessing", false)
            .put("speaker", cfg.voice)

        val req = Request.Builder()
            .url("https://api.sarvam.ai/text-to-speech")
            .header("api-subscription-key", cfg.sarvamKey)
            .post(body.toString().toRequestBody(Http.JSON))
            .build()
        Http.speech.newCall(req).execute().use { resp ->
            noteCredit(resp.code)
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw SpeechException("Text-to-speech failed, ${errorText(resp.code, raw)}")
            val audios = JSONObject(raw).optJSONArray("audios") ?: throw SpeechException("Text-to-speech returned no audio")
            var samples = ShortArray(0)
            var rate = Pcm.RATE
            for (i in 0 until audios.length()) {
                val pcm = Wav.decode(Base64.decode(audios.getString(i), Base64.DEFAULT))
                rate = pcm.rate
                samples += pcm.samples
            }
            if (samples.isEmpty()) throw SpeechException("Text-to-speech returned empty audio")
            val pcm = Pcm(samples, rate)
            if (keep) runCatching { cacheFile.writeBytes(Wav.encode(pcm)) }
            return pcm
        }
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
