package com.autocall.phone

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Looper
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * The direct call-audio line.
 *
 * Android does not let an ordinary app touch the audio of a phone call, which is why
 * the app otherwise has to use the loudspeaker and microphone. The phone's "shell"
 * user, the one behind USB debugging, is allowed to. So this small program is not
 * part of the running app: it is started over USB debugging (see
 * start-direct-audio.sh), runs as shell, and passes call audio to and from the app
 * over a connection inside the phone:
 *
 *   caller's voice  -> this program -> the app   (speech-to-text hears a clean signal)
 *   the app's voice -> this program -> the call  (nothing comes out of the loudspeaker)
 *
 * Only the app may connect: it has to present a secret that this program hands to it
 * through a broadcast that only shell is allowed to send. The program keeps running
 * until the phone restarts.
 */
object Bridge {
    const val PORT = 47811
    const val ACTION = "autocall.BRIDGE"
    private const val SHELL = "com.android.shell"
    private const val LOG = "/data/local/tmp/autocall_bridge.log"

    private lateinit var am: AudioManager
    private lateinit var shell: Context
    private var token = ""
    private var appPackage = ""
    private val streaming = AtomicBoolean(false)

    /** Passes for the shell package, so the audio service checks shell's permissions. */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = SHELL
        override fun getOpPackageName(): String = SHELL
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(2000).setPackageName(SHELL).build()
        override fun getApplicationContext(): Context = this
        override fun getDeviceId(): Int = 0
    }

    @JvmStatic
    fun main(args: Array<String>) {
        token = args.getOrElse(0) { "" }
        appPackage = args.getOrElse(1) { "com.autocall.phone" }
        try {
            require(token.length >= 16) { "no secret given" }
            am = audioManager()
            val server = ServerSocket(PORT, 4, InetAddress.getLoopbackAddress())
            log("started; this phone allows call audio to be intercepted: ${interceptable()}")
            announce()
            while (true) {
                val client = server.accept()
                Thread({ serve(client) }, "bridge-client").start()
            }
        } catch (t: Throwable) {
            log("stopped: ${why(t)}")
            exitProcess(1)
        }
    }

    private fun audioManager(): AudioManager {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        val system = at.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(thread) as Context
        shell = ShellContext(system)
        return AudioManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(shell)
    }

    /**
     * The track that carries the assistant's voice into the call, and what kind it is.
     *
     * This phone has two paths into what the caller hears. Android's own call-injection
     * track is mono, and a mono stream lands on the one the caller never hears
     * ("voice_tx"). The one the modem does mix into the call ("incall_music_uplink")
     * takes stereo only, and is reached by an ordinary stereo track that asks for the
     * call's transmit device by name. A five-route test on a real call settled it: the
     * caller heard every stereo route and not the mono one, and a recording of what the
     * phone sent said the same.
     */
    private fun uplinkTrack(rate: Int): Pair<AudioTrack, String> {
        val tx = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
        if (tx == null) log("this phone lists no call transmit device")
        val stereo = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val kinds = listOf(
            Triple(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.CONTENT_TYPE_SPEECH, "call sound, stereo"),
            Triple(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC, "media sound, stereo")
        )
        if (tx != null) for ((usage, content, name) in kinds) {
            try {
                // A quarter of a second: short enough that the assistant stops at once when the caller cuts in.
                val size = maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT), rate)
                val b = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(content).build())
                    .setAudioFormat(stereo).setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(size)
                // Made in shell's name, as everything here is: that is who holds the permission.
                runCatching { AudioTrack.Builder::class.java.getMethod("setContext", Context::class.java).invoke(b, shell) }
                val t = b.build()
                if (t.state == AudioTrack.STATE_INITIALIZED && t.setPreferredDevice(tx)) return t to name
                log("the call's transmit device was refused for $name")
                t.release()
            } catch (e: Throwable) {
                log("could not open $name: ${why(e)}")
            }
        }
        // Last resort, and silent to the caller on this phone: Android's own injection track.
        val t = AudioManager::class.java.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
            .invoke(am, format(rate, true)) as AudioTrack
        return t to "Android's call-injection track, mono"
    }

    private fun interceptable(): Boolean = runCatching {
        AudioManager::class.java.getMethod("isPstnCallAudioInterceptable").invoke(am) as Boolean
    }.getOrDefault(false)

    private fun why(t: Throwable): String {
        val c = if (t is InvocationTargetException && t.cause != null) t.cause!! else t
        return "${c.javaClass.simpleName}: ${c.message}"
    }

    private fun log(msg: String) {
        val line = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()) + "  " + msg
        println(line)
        runCatching {
            val f = File(LOG)
            if (f.length() > 200_000) f.writeText("")
            f.appendText(line + "\n")
        }
    }

    /** Hands the secret to the app. Only shell can send to that receiver, and only the app receives it. */
    private fun announce() {
        runCatching {
            Runtime.getRuntime().exec(
                arrayOf(
                    "am", "broadcast", "-n", "$appPackage/.BridgeReceiver", "-a", ACTION,
                    "--es", "token", token, "--ei", "port", PORT.toString(), "-f", "0x20"
                )
            ).waitFor()
        }.onFailure { log("could not reach the app: ${why(it)}") }
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (sb.length < 200) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            sb.append(b.toChar())
        }
        return sb.toString().trim()
    }

    private fun serve(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 5000
            val input = socket.getInputStream()
            val out = socket.getOutputStream()
            val hello = readLine(input)
            if (hello == "WHO") {
                // The app has lost the secret (reinstalled, say). Send it again.
                announce()
                return
            }
            if (hello != "HELLO $token") {
                out.write("BAD\n".toByteArray())
                return
            }
            val command = readLine(input)
            when {
                command == "PING" -> out.write("PONG ${interceptable()}\n".toByteArray())
                command.startsWith("OPEN") -> {
                    val rate = command.substringAfter("OPEN").trim().toIntOrNull() ?: 16000
                    socket.soTimeout = 0
                    stream(input, out, rate)
                }
                else -> out.write("ERR unknown\n".toByteArray())
            }
        } catch (t: Throwable) {
            log("connection ended: ${why(t)}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun format(rate: Int, out: Boolean): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(rate)
        .setChannelMask(if (out) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_IN_MONO)
        .build()

    /** Carries one call: caller's audio out to the app, the app's audio into the call. */
    private fun stream(input: InputStream, out: OutputStream, rate: Int) {
        if (!streaming.compareAndSet(false, true)) {
            out.write("ERR busy\n".toByteArray())
            return
        }
        var rec: AudioRecord? = null
        var trk: AudioTrack? = null
        var how = ""
        var opened = false
        try {
            // The line only exists while a call is connected.
            val deadline = System.currentTimeMillis() + 4000
            while (am.mode != AudioManager.MODE_IN_CALL && System.currentTimeMillis() < deadline) Thread.sleep(100)
            if (am.mode != AudioManager.MODE_IN_CALL) {
                out.write("ERR no call\n".toByteArray())
                return
            }
            try {
                rec = AudioManager::class.java.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java)
                    .invoke(am, format(rate, false)) as AudioRecord
                val up = uplinkTrack(rate)
                trk = up.first
                how = up.second
            } catch (t: Throwable) {
                log("could not open the call line: ${why(t)}")
                out.write("ERR ${why(t).take(120)}\n".toByteArray())
                return
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED || trk.state != AudioTrack.STATE_INITIALIZED) {
                out.write("ERR line not ready\n".toByteArray())
                return
            }
            out.write("OK\n".toByteArray())
            out.flush()
            opened = true
            log("call line open at $rate Hz; speaking into the call as $how")

            rec.startRecording()
            trk.play()
            val live = AtomicBoolean(true)
            val track = trk

            // the app's voice -> the call. It arrives mono; the path into the call wants the
            // same sound on both channels.
            val twoChannels = track.channelCount == 2
            val up = Thread({
                val buf = ByteArray(1280)
                val both = ByteArray(buf.size * 2)
                var carry = 0 // a sample is two bytes; never write half of one
                try {
                    while (live.get()) {
                        val n = input.read(buf, carry, buf.size - carry)
                        if (n < 0) break
                        val have = carry + n
                        val even = have and 1.inv()
                        if (even > 0) {
                            if (twoChannels) {
                                var o = 0
                                var i = 0
                                while (i < even) {
                                    both[o] = buf[i]; both[o + 1] = buf[i + 1]
                                    both[o + 2] = buf[i]; both[o + 3] = buf[i + 1]
                                    o += 4; i += 2
                                }
                                track.write(both, 0, even * 2)
                            } else {
                                track.write(buf, 0, even)
                            }
                        }
                        carry = have - even
                        if (carry == 1) buf[0] = buf[even]
                    }
                } catch (t: Throwable) {
                    // the app hung up or the call ended
                } finally {
                    live.set(false)
                }
            }, "bridge-up").also { it.start() }

            // the caller's voice -> the app
            val frame = ByteArray(rate / 50 * 2) // 20 ms
            var notInCall = 0
            while (live.get()) {
                val n = rec.read(frame, 0, frame.size)
                if (n <= 0) break
                out.write(frame, 0, n)
                notInCall = if (am.mode == AudioManager.MODE_IN_CALL) 0 else notInCall + 1
                if (notInCall > 25) break // the call has ended
            }
            live.set(false)
            runCatching { up.interrupt() }
        } catch (t: Throwable) {
            log("call line closed: ${why(t)}")
        } finally {
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            runCatching { trk?.stop() }
            runCatching { trk?.release() }
            streaming.set(false)
            if (opened) log("call line closed")
        }
    }
}
