package com.example.voiceteacher

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** מקליט מהמיקרופון (16kHz, מונו, PCM 16 ביט) ומוסר חתיכות של 40ms. */
class MicStreamer(
    private val onChunk: (ByteArray) -> Unit,
    private val onError: (String) -> Unit
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    @Suppress("MissingPermission")
    fun start() {
        if (running) return
        val sampleRate = 16000
        val chunkBytes = 1280 // 40ms
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onError("לא ניתן לאתחל את המיקרופון")
            return
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, chunkBytes * 8)
            )
        } catch (e: Exception) {
            onError("שגיאת מיקרופון: " + e.message)
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("המיקרופון לא זמין (ייתכן שאפליקציה אחרת משתמשת בו)")
            return
        }
        record = rec

        // ביטול הד ורעשים, אם המכשיר תומך
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(rec.audioSessionId)
                aec?.setEnabled(true)
            }
        } catch (_: Throwable) {
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(rec.audioSessionId)
                ns?.setEnabled(true)
            }
        } catch (_: Throwable) {
        }

        running = true
        try {
            rec.startRecording()
        } catch (e: Exception) {
            running = false
            onError("שגיאה בהפעלת המיקרופון: " + e.message)
            return
        }

        thread = Thread {
            val buf = ByteArray(chunkBytes)
            while (running) {
                var read = 0
                while (read < chunkBytes && running) {
                    val n = rec.read(buf, read, chunkBytes - read)
                    if (n < 0) {
                        running = false
                        onError("שגיאת הקלטה ($n)")
                        break
                    }
                    read += n
                }
                if (running && read == chunkBytes) onChunk(buf.copyOf())
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    fun stop() {
        running = false
        try { thread?.join(400) } catch (_: InterruptedException) {}
        thread = null
        try { record?.stop() } catch (_: Exception) {}
        try { aec?.release() } catch (_: Exception) {}
        try { ns?.release() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        aec = null
        ns = null
        record = null
    }
}

/** משמיע את הקול שחוזר מ-Gemini (24kHz, מונו, PCM 16 ביט) ותומך בקטיעה מיידית. */
class SpeechPlayer {
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = false
    @Volatile private var generation = 0
    private var track: AudioTrack? = null
    private var thread: Thread? = null

    fun start() {
        if (running) return
        val rate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, rate)) // כחצי שנייה
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        t.play()
        running = true
        thread = Thread {
            while (running) {
                val data = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val gen = generation
                var off = 0
                while (running && off < data.size && gen == generation) {
                    val n = try {
                        t.write(data, off, data.size - off)
                    } catch (e: Exception) {
                        -1
                    }
                    if (n < 0) break
                    off += n
                }
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    fun enqueue(pcm: ByteArray) {
        if (running) queue.offer(pcm)
    }

    /** עוצר מיד את מה שמושמע ומרוקן את התור. */
    fun interrupt() {
        generation++
        queue.clear()
        try {
            track?.pause()
            track?.flush()
            track?.play()
        } catch (_: Exception) {
        }
    }

    fun stop() {
        running = false
        generation++
        queue.clear()
        try { thread?.join(400) } catch (_: InterruptedException) {}
        thread = null
        try { track?.stop() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        track = null
    }
}
