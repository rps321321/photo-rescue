package app.photorescue

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import app.photorescue.core.Library
import java.io.File

/** Spoken stories, stored beside the photo they belong to. */
class VoiceNotes(private val context: Context, private val dir: File) {
    private var recorder: MediaRecorder? = null
    private var target: File? = null
    private var player: MediaPlayer? = null

    val recording get() = recorder != null
    val playing get() = player != null
    fun all(): List<File> = dir.listFiles { f -> f.name.endsWith(".aac") }?.sortedBy { it.name } ?: emptyList()

    fun record() {
        stopPlaying()
        val file = File(dir, "voice_${Library.stamp()}.aac")
        val next = MediaRecorder(context)
        try {
            next.setAudioSource(MediaRecorder.AudioSource.MIC)
            // ADTS stays playable up to the last moment even if the battery dies while recording.
            next.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
            next.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            next.setAudioSamplingRate(44_100)
            next.setAudioEncodingBitRate(96_000)
            next.setOutputFile(file)
            next.prepare()
            next.start()
        } catch (e: Exception) {
            next.release()
            file.delete()
            throw e
        }
        recorder = next
        target = file
    }

    fun stopRecording() {
        val current = recorder ?: return
        // stop() throws when nothing was captured, for example after an instant double tap.
        if (runCatching { current.stop() }.isFailure && target?.length() == 0L) target?.delete()
        current.release()
        recorder = null
    }

    fun play(file: File, finished: () -> Unit) {
        stopPlaying()
        player = MediaPlayer().apply {
            setDataSource(file.path)
            setOnCompletionListener { stopPlaying(); finished() }
            prepare()
            start()
        }
    }

    fun stopPlaying() {
        player?.release()
        player = null
    }
}
