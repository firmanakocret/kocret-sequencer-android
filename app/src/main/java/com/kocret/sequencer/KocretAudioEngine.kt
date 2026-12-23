package com.kocret.sequencer

import android.content.Context
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.util.Locale
import android.os.Process
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

interface KocretAudioListener {
    fun onMeterUpdate(left: Float, right: Float)
    fun onPatternStepUpdate(step: Int, patternKey: String)
    fun onMidiNoteReceived(note: Int, velocity: Int, channel: Int, mappedLaneId: String?)
    fun onStatusMessage(message: String)
    fun onPlayheadUpdate(sec: Double, isPlaying: Boolean)
    fun onRecordingUpdate(peak: Float, elapsedSec: Double)
    fun onRecordingFinished(track: KocretTrack)
}

class KocretAudioEngine(private val context: Context) {

    companion object {
        const val SAMPLE_RATE = 44100
        private const val MAX_VOICES = 28
    }

    private class SamplerVoice {
        @Volatile var active = false
        var pcm: FloatArray? = null
        var pos = 0
        var delaySamples = 0
        var gainL = 0f
        var gainR = 0f
        var isClickOrCue = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    var listener: KocretAudioListener? = null

    // Setlist & Active Song
    val songs: MutableList<KocretSong> = mutableListOf(KocretSong("Lagu 1"))
    var activeSongIndex: Int = 0
    val currentSong: KocretSong
        get() = songs.getOrElse(activeSongIndex) { songs.first() }

    // Groove Kit & Patterns (11 slots: intro, varA..D, fill1..4, break, ending)
    var currentKitName: String = "Default Groove Kit"
    val kitPieces: CopyOnWriteArrayList<KocretKitPiece> = CopyOnWriteArrayList()
    val patterns: MutableMap<String, KocretPattern> = LinkedHashMap()
    private val sampleCache: MutableMap<String, FloatArray> = HashMap()

    // Sequencer & Groove State
    @Volatile var isPlaying: Boolean = false
    @Volatile var isGrooveRunning: Boolean = false
    @Volatile var isRecording: Boolean = false
    @Volatile var playheadSec: Double = 0.0
    @Volatile var loopEnabled: Boolean = false
    @Volatile var loopStartSec: Double = 0.0
    @Volatile var loopEndSec: Double = 16.0

    @Volatile var activeVarKey: String = "varA"
    @Volatile var editingPatKey: String = "varA"
    @Volatile var activeFillKey: String? = null
    @Volatile var pendingFillKey: String? = null
    @Volatile var fillPlayStep: Int = 0
    @Volatile var grooveStep: Int = 0
    @Volatile var sabetKey: String = "C"

    // Groove editing / MIDI state
    var drawVelocity: Int = 112
    var quantizeMode: QuantizeMode = QuantizeMode.Q16
    var swingPct: Int = 0
    var humanizePct: Int = 25
    @Volatile var midiLearnMode: Boolean = false
    @Volatile var midiLearningLaneId: String? = null
    @Volatile var midiRecEnabled: Boolean = false
    @Volatile var midiReplaceMode: Boolean = false
    var midiStepCursor: Int = 0
    @Volatile var midiClockOutEnabled: Boolean = false

    // Mixer & Routing
    @Volatile var masterVolume: Float = 0.90f
    @Volatile var limiterEnabled: Boolean = true
    @Volatile var grooveVolume: Float = 0.90f
    @Volatile var groovePan: Float = 0f
    @Volatile var grooveMuted: Boolean = false
    @Volatile var grooveSolo: Boolean = false
    val grooveFX: KocretFX = KocretFX()

    @Volatile var masterPan: Float = 0f
    @Volatile var clickEnabled: Boolean = true
    @Volatile var clickVolume: Float = 0.72f
    @Volatile var clickPan: Float = 0f
    @Volatile var clickSolo: Boolean = false
    @Volatile var cueEnabled: Boolean = true
    @Volatile var cueVolume: Float = 0.80f
    @Volatile var cuePan: Float = 0f
    @Volatile var cueSolo: Boolean = false
    @Volatile var cueLeadInBeats: Int = 2 // 1, 2, or 4 beats before Part/Cue
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady: Boolean = false
    @Volatile var splitRouting: SplitRoutingMode = SplitRoutingMode.STEREO
    @Volatile var liveMonitorEnabled: Boolean = false

    // Undo / Redo / Clipboard
    private val patternUndoStack = ArrayDeque<Pair<String, KocretPattern>>()
    private val patternRedoStack = ArrayDeque<Pair<String, KocretPattern>>()
    private var patternClipboard: KocretPattern? = null

    // Real-time Audio Engine internals
    private val running = AtomicBoolean(false)
    private var audioThread: Thread? = null
    private var audioTrack: AudioTrack? = null
    private val voices = Array(MAX_VOICES) { SamplerVoice() }
    private var voiceCursor = 0
    private val clickHighPcm: FloatArray
    private val clickLowPcm: FloatArray
    private val cueBeepPcm: FloatArray

    // Groove step scheduler state (audio-thread owned)
    private var sampleCounter: Long = 0L
    private var nextGrooveStepSample: Long = 0L
    private var grooveGridCounter: Int = 0
    private var lastClickBeatIndex: Int = -1
    private var lastCueSectionIdx: Int = -1
    private var repeatSectionIdx: Int = -1
    private var repeatCountDone: Int = 0

    // Simple 1-pole / stereo delay FX state for Groove Bus
    private val delayBufL = FloatArray(SAMPLE_RATE)
    private val delayBufR = FloatArray(SAMPLE_RATE)
    private var delayIdx = 0
    private var eqLowStateL = 0f
    private var eqLowStateR = 0f
    private var eqHighStateL = 0f
    private var eqHighStateR = 0f
    // Shared stereo Track FX Send buffers (Delay + Reverb, zero audio-thread GC)
    private val trackDelayBufL = FloatArray(SAMPLE_RATE)
    private val trackDelayBufR = FloatArray(SAMPLE_RATE)
    private var trackDelayIdx = 0
    private val trackRevBufL = FloatArray(4800)
    private val trackRevBufR = FloatArray(5231)
    private var trackRevIdxL = 0
    private var trackRevIdxR = 0
    private var trackRevLpL = 0f
    private var trackRevLpR = 0f

    // AudioRecord state
    private var recordThread: Thread? = null
    private val stopRecFlag = AtomicBoolean(false)

    // External MIDI Clock callback
    var onSendMidiClockPulse: (() -> Unit)? = null

    init {
        clickHighPcm = synthesizeClick(1480.0, 0.028, 0.95f)
        clickLowPcm = synthesizeClick(980.0, 0.024, 0.72f)
        cueBeepPcm = synthesizeClick(760.0, 0.090, 0.65f)
        loadBundledSamples()
        initDefaultKitAndPatterns()
        initVoiceCueTts()
        startAudioThread()
    }

    private fun initVoiceCueTts() {
        try {
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.US
                    tts?.setSpeechRate(1.18f)
                    ttsReady = true
                }
            }
        } catch (_: Throwable) {
            ttsReady = false
        }
    }

    fun speakVoiceCue(phrase: String) {
        if (!cueEnabled || phrase.isBlank()) return
        val vol = cueVolume.coerceIn(0f, 1f)
        if (vol <= 0.01f) return
        if (ttsReady && tts != null) {
            mainHandler.post {
                try {
                    val params = Bundle().apply {
                        putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol)
                        putFloat(TextToSpeech.Engine.KEY_PARAM_PAN, cuePan.coerceIn(-1f, 1f))
                    }
                    tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, params, "cue_${System.nanoTime()}")
                } catch (_: Throwable) {
                    triggerInternalVoice(cueBeepPcm, vol * 0.7f, cuePan, 0, true)
                }
            }
        } else {
            triggerInternalVoice(cueBeepPcm, vol * 0.7f, cuePan, 0, true)
        }
    }

    fun testVoiceCue() {
        val prev = cueEnabled
        cueEnabled = true
        speakVoiceCue("Chorus, one, two, three, four")
        triggerInternalVoice(cueBeepPcm, cueVolume * 0.5f, cuePan, 0, true)
        cueEnabled = prev
    }

    private fun synthesizeClick(freqHz: Double, durSec: Double, amp: Float): FloatArray {
        val n = (SAMPLE_RATE * durSec).toInt()
        val out = FloatArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val env = exp(-t * 95.0).toFloat()
            out[i] = (sin(2.0 * PI * freqHz * t) * amp * env).toFloat()
        }
        return out
    }

    private fun loadBundledSamples() {
        val names = listOf(
            "tung", "pong", "tok", "tong", "prang1", "prang2",
            "sabet_C", "sabet_Cs", "sabet_D", "sabet_F", "sabet_G", "sabet_A", "sabet_B"
        )
        for (name in names) {
            try {
                context.assets.open("samples/$name.wav").use { ins ->
                    val bytes = ins.readBytes()
                    val pcm = decodeWavBytesToMonoFloat(bytes)
                    if (pcm != null && pcm.isNotEmpty()) {
                        sampleCache[name] = pcm
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun initDefaultKitAndPatterns() {
        kitPieces.clear()
        val defaults = listOf(
            KocretKitPiece("tung", "DUT / Tung", "tung", Color.rgb(245, 158, 11), 0.92f, 0f, false, 0, 36, 0, false, null, null, sampleCache["tung"] ?: synthesizePercussion("Kick Punch")),
            KocretKitPiece("pong", "TAK / Pong", "pong", Color.rgb(56, 189, 248), 0.90f, 0f, false, 0, 38, 0, false, null, null, sampleCache["pong"] ?: synthesizePercussion("Snare Tight")),
            KocretKitPiece("tok", "Tok", "tok", Color.rgb(168, 85, 247), 0.85f, -0.15f, false, 0, 40, 0, false, null, null, sampleCache["tok"] ?: synthesizePercussion("Rimshot")),
            KocretKitPiece("tong", "Tong", "tong", Color.rgb(34, 197, 94), 0.88f, 0.15f, false, 0, 41, 0, false, null, null, sampleCache["tong"] ?: synthesizePercussion("Clap Studio")),
            KocretKitPiece("prang1", "Prang 1", "prang1", Color.rgb(236, 72, 153), 0.86f, -0.2f, false, 0, 43, 0, false, null, null, sampleCache["prang1"] ?: synthesizePercussion("Hi-Hat Closed")),
            KocretKitPiece("prang2", "Prang 2", "prang2", Color.rgb(249, 115, 22), 0.86f, 0.2f, false, 0, 45, 0, false, null, null, sampleCache["prang2"] ?: synthesizePercussion("Hi-Hat Open")),
            KocretKitPiece("sabet", "Sabet", "sabet_C", Color.rgb(20, 184, 166), 0.90f, 0f, false, 0, 47, 0, false, null, null, sampleCache["sabet_C"] ?: synthesizePercussion("Cowbell"))
        )
        kitPieces.addAll(defaults)

        patterns.clear()
        for (pk in KocretPalette.grooveKeys) {
            patterns[pk] = buildDefaultPatternForKey(pk)
        }
    }

    fun buildDefaultPatternForKey(pk: String): KocretPattern {
        val pat = KocretPattern(pk, 16)
        for (p in kitPieces) {
            pat.lanes[p.pieceId] = IntArray(16)
            pat.offsets[p.pieceId] = FloatArray(16)
        }
        when (pk) {
            "varA", "intro" -> {
                pat.lanes["tung"] = intArrayOf(115,0,0,90, 0,0,110,0, 115,0,0,90, 0,0,105,0)
                pat.lanes["pong"] = intArrayOf(0,0,95,0,  120,0,0,85, 0,0,95,0,  120,0,0,90)
                pat.lanes["tok"]  = intArrayOf(0,55,0,0,  0,60,0,0,   0,55,0,0,  0,60,0,55)
                pat.lanes["tong"] = intArrayOf(0,0,0,0,   0,0,0,95,   0,0,0,0,   0,0,85,0)
            }
            "varB", "varC", "varD" -> {
                pat.lanes["tung"]   = intArrayOf(120,0,70,105, 0,0,115,0, 120,0,75,105, 0,90,115,0)
                pat.lanes["pong"]   = intArrayOf(0,0,100,0,    125,0,0,95,0,0,100,0,    125,0,0,105)
                pat.lanes["tok"]    = intArrayOf(50,65,0,50,   0,70,0,55, 50,65,0,50,   0,70,0,65)
                pat.lanes["prang1"] = intArrayOf(105,0,0,0,    0,0,0,0,   100,0,0,0,    0,0,0,0)
            }
            "fill1" -> {
                pat.lanes["tung"]  = intArrayOf(110,0,95,0,  115,0,100,0, 120,110,120,110, 127,0,127,0)
                pat.lanes["pong"]  = intArrayOf(0,95,0,105,  0,100,0,110, 0,0,0,0,         0,120,0,127)
                pat.lanes["sabet"] = intArrayOf(0,0,0,0,     0,0,0,0,     0,0,0,0,         115,0,127,0)
            }
            "fill2" -> {
                pat.lanes["tung"] = intArrayOf(115,0,0,100, 115,0,0,100, 122,0,115,0,     127,118,127,0)
                pat.lanes["pong"] = intArrayOf(0,0,105,0,   0,0,110,0,   0,105,0,118,     0,0,0,127)
                pat.lanes["tok"]  = intArrayOf(0,70,0,0,    0,75,0,0,    0,0,85,0,        0,90,0,0)
            }
            "fill3" -> {
                pat.lanes["tung"]   = intArrayOf(120,90,100,110, 120,90,105,115, 125,0,125,0, 127,120,127,127)
                pat.lanes["pong"]   = intArrayOf(0,0,0,0,        0,105,0,115,    0,115,0,120, 0,0,0,0)
                pat.lanes["prang1"] = intArrayOf(0,0,0,0,        0,0,0,0,        0,0,0,0,     115,0,125,0)
            }
            "fill4" -> {
                pat.lanes["tung"]  = intArrayOf(105,0,0,0,   112,0,112,0, 120,115,120,115, 127,127,0,0)
                pat.lanes["pong"]  = intArrayOf(0,0,110,0,   0,105,0,115, 0,0,0,0,         0,0,127,127)
                pat.lanes["sabet"] = intArrayOf(0,0,0,0,     0,0,0,0,     0,0,0,0,         122,0,127,0)
            }
            "ending" -> {
                pat.lanes["tung"]   = intArrayOf(127,0,0,0, 0,0,0,0, 0,0,0,0, 0,0,0,0)
                pat.lanes["prang1"] = intArrayOf(120,0,0,0, 0,0,0,0, 0,0,0,0, 0,0,0,0)
            }
        }
        return pat
    }

    fun updateSabetKey(key: String) {
        sabetKey = key
        val buf = sampleCache["sabet_$key"] ?: sampleCache["sabet_C"] ?: return
        for (p in kitPieces) {
            if (p.pieceId == "sabet") {
                p.wavKey = "sabet_$key"
                p.pcmData = buf
            }
        }
    }

    // ------------------------------------------------------------------------
    // Real-Time Audio Thread (Low-Latency Stereo Float AudioTrack)
    // ------------------------------------------------------------------------
    private fun isBluetoothOutputActive(): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun startAudioThread() {
        if (running.getAndSet(true)) return
        audioThread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val bt = isBluetoothOutputActive()
            val blockFrames = if (bt) 512 else 256
            val minBytes = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_FLOAT
            )
            val targetBytes = max(minBytes, blockFrames * 2 * 4 * (if (bt) 4 else 2))

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()

            val builder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(targetBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= 26) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }

            val track = builder.build()
            audioTrack = track
            track.play()

            val outBuf = FloatArray(blockFrames * 2)
            var uiTickCounter = 0

            while (running.get()) {
                renderAudioBlock(outBuf, blockFrames)
                track.write(outBuf, 0, outBuf.size, AudioTrack.WRITE_BLOCKING)
                uiTickCounter++
                if (uiTickCounter >= 4) {
                    uiTickCounter = 0
                    val ph = playheadSec
                    val pl = isPlaying
                    mainHandler.post {
                        listener?.onPlayheadUpdate(ph, pl)
                    }
                }
            }
            try {
                track.stop()
                track.release()
            } catch (_: Throwable) {
            }
            audioTrack = null
        }.apply {
            name = "KocretAudioEngine"
            start()
        }
    }

    fun release() {
        running.set(false)
        stopRecording()
        try {
            tts?.stop()
            tts?.shutdown()
            tts = null
        } catch (_: Throwable) {}
        try {
            audioThread?.join(500)
        } catch (_: Throwable) {
        }
        audioThread = null
    }

    private fun renderAudioBlock(out: FloatArray, frames: Int) {
        val song = currentSong
        val bpm = max(40.0, song.bpm)
        val beatSec = 60.0 / bpm
        val stepSec = beatSec * 0.25
        val anyTrackSolo = song.tracks.any { it.solo } || grooveSolo || clickSolo || cueSolo
        var peakL = 0f
        var peakR = 0f

        for (i in 0 until frames) {
            var mainL = 0f
            var mainR = 0f
            var clickL = 0f
            var clickR = 0f

            // 1. Transport playback (audio tracks + click + section cues)
            if (isPlaying) {
                val curSec = playheadSec
                if (loopEnabled && loopEndSec > loopStartSec + 0.1 && curSec >= loopEndSec) {
                    playheadSec = loopStartSec
                    lastClickBeatIndex = -1
                }

                // Metronome Click (respects Mute, Solo, Volume & Pan)
                if (clickEnabled && (!anyTrackSolo || clickSolo)) {
                    val rel = curSec - song.beat1Sec
                    if (rel >= 0.0) {
                        val beatIdx = floor(rel / beatSec).toInt()
                        if (beatIdx != lastClickBeatIndex) {
                            lastClickBeatIndex = beatIdx
                            val isDownbeat = (beatIdx % max(1, song.meter)) == 0
                            triggerInternalVoice(
                                if (isDownbeat) clickHighPcm else clickLowPcm,
                                clickVolume,
                                clickPan,
                                0,
                                true
                            )
                        }
                    }
                }

                // Section Pre-Cue Voice & Beep (respects Mute, Solo, Volume & Pan)
                if (cueEnabled && (!anyTrackSolo || cueSolo) && song.sections.isNotEmpty()) {
                    val leadSec = beatSec * cueLeadInBeats.coerceIn(1, 4)
                    for (si in song.sections.indices) {
                        val s = song.sections[si]
                        val triggerAt = max(0.0, s.startSec - leadSec)
                        if (abs(curSec - triggerAt) < 0.012 && lastCueSectionIdx != si) {
                            lastCueSectionIdx = si
                            triggerInternalVoice(cueBeepPcm, cueVolume * 0.45f, cuePan, 0, true)
                            speakVoiceCue(s.name)
                        }
                    }
                }

                // Section Repeat Engine (2x, 3x, 4x, ∞)
                if (song.sections.isNotEmpty()) {
                    var activePartIdx = -1
                    var nextPartStart = song.durationSec
                    for (si in song.sections.indices) {
                        val sec = song.sections[si]
                        if (sec.isCueOnly) continue
                        if (curSec >= sec.startSec - 0.02) {
                            activePartIdx = si
                        } else if (activePartIdx >= 0) {
                            nextPartStart = sec.startSec
                            break
                        }
                    }
                    if (activePartIdx >= 0) {
                        val activeSec = song.sections[activePartIdx]
                        if (repeatSectionIdx != activePartIdx) {
                            repeatSectionIdx = activePartIdx
                            repeatCountDone = 1
                        }
                        val needRepeat = (activeSec.repeatCount == 0) || (repeatCountDone < activeSec.repeatCount)
                        if (needRepeat && curSec >= nextPartStart - 0.015 && nextPartStart > activeSec.startSec + 0.5) {
                            if (activeSec.repeatCount != 0) repeatCountDone++
                            playheadSec = activeSec.startSec
                            lastClickBeatIndex = -1
                            lastCueSectionIdx = -1
                            if (cueEnabled && (!anyTrackSolo || cueSolo)) speakVoiceCue("Repeat ${activeSec.name}")
                        }
                    }
                }

                // Multitrack audio mix with per-track 3-band EQ, Comp, Reverb & Delay sends
                var trDelaySendL = 0f
                var trDelaySendR = 0f
                var trDelayTimeMs = 260f
                var trHasDelay = false
                var trRevSendL = 0f
                var trRevSendR = 0f
                var trHasRev = false

                for (tr in song.tracks) {
                    val pcm = tr.pcmStereo ?: continue
                    if (tr.muted) continue
                    if (anyTrackSolo && !tr.solo) continue
                    val vol = tr.volume
                    if (vol <= 0.001f) continue
                    val panL = min(1f, 1f - tr.pan) * vol
                    val panR = min(1f, 1f + tr.pan) * vol
                    val rateRatio = if (tr.warpEnabled && tr.origBpm > 20.0) (bpm / tr.origBpm) else 1.0
                    val pitchRatio = 2.0.pow(tr.pitchSemitones.toDouble() / 12.0)
                    val speed = rateRatio * pitchRatio

                    var tL = 0f
                    var tR = 0f
                    var hitClip = false
                    for (cl in tr.clips) {
                        val localSec = curSec - cl.startOffsetSec
                        if (localSec >= 0.0 && localSec < cl.clipDurationSec) {
                            val srcSec = cl.trimStartSec + localSec * speed
                            val srcFrame = (srcSec * tr.sampleRate).toInt()
                            val idx2 = srcFrame * 2
                            if (idx2 >= 0 && idx2 + 1 < pcm.size) {
                                tL += pcm[idx2] * panL
                                tR += pcm[idx2 + 1] * panR
                                hitClip = true
                            }
                        }
                    }
                    if (!hitClip) continue

                    val fx = tr.fx
                    // Per-track 3-band EQ (Low / Mid / High)
                    if (abs(fx.eqLowDb) > 0.2f || abs(fx.eqMidDb) > 0.2f || abs(fx.eqHighDb) > 0.2f) {
                        tr.dspLowL += 0.042f * (tL - tr.dspLowL)
                        tr.dspLowR += 0.042f * (tR - tr.dspLowR)
                        tr.dspMidL += 0.24f * (tL - tr.dspMidL)
                        tr.dspMidR += 0.24f * (tR - tr.dspMidR)
                        val lowL = tr.dspLowL
                        val lowR = tr.dspLowR
                        val midL = tr.dspMidL - lowL
                        val midR = tr.dspMidR - lowR
                        val hiL = tL - tr.dspMidL
                        val hiR = tR - tr.dspMidR
                        val gLow = 10f.pow(fx.eqLowDb / 20f)
                        val gMid = 10f.pow(fx.eqMidDb / 20f)
                        val gHi = 10f.pow(fx.eqHighDb / 20f)
                        tL = lowL * gLow + midL * gMid + hiL * gHi
                        tR = lowR * gLow + midR * gMid + hiR * gHi
                    }

                    // Per-track soft compressor
                    if (fx.compAmount > 0.02f) {
                        val peak = max(abs(tL), abs(tR))
                        val coeff = if (peak > tr.dspCompEnv) 0.08f else 0.002f
                        tr.dspCompEnv += coeff * (peak - tr.dspCompEnv)
                        val thresh = 0.55f - fx.compAmount * 0.35f
                        if (tr.dspCompEnv > thresh && tr.dspCompEnv > 0.0001f) {
                            val ratio = 1f + fx.compAmount * 4f
                            val over = tr.dspCompEnv - thresh
                            val targetEnv = thresh + over / ratio
                            val gain = (targetEnv / tr.dspCompEnv) * (1f + fx.compAmount * 0.35f)
                            tL *= gain
                            tR *= gain
                        } else {
                            val makeup = 1f + fx.compAmount * 0.22f
                            tL *= makeup
                            tR *= makeup
                        }
                    }

                    // Per-track Delay & Reverb sends
                    if (fx.delayMix > 0.02f) {
                        trDelaySendL += tL * fx.delayMix
                        trDelaySendR += tR * fx.delayMix
                        trDelayTimeMs = fx.delayTimeMs
                        trHasDelay = true
                    }
                    if (fx.reverbMix > 0.02f) {
                        trRevSendL += tL * fx.reverbMix
                        trRevSendR += tR * fx.reverbMix
                        trHasRev = true
                    }

                    mainL += tL
                    mainR += tR
                }

                // Process shared stereo Track Delay return
                if (trHasDelay || abs(trackDelayBufL[trackDelayIdx]) > 0.0002f) {
                    val dSamp = ((trDelayTimeMs / 1000f) * SAMPLE_RATE).toInt().coerceIn(441, SAMPLE_RATE - 1)
                    val rIdx = (trackDelayIdx - dSamp + SAMPLE_RATE) % SAMPLE_RATE
                    val dl = trackDelayBufL[rIdx]
                    val dr = trackDelayBufR[rIdx]
                    trackDelayBufL[trackDelayIdx] = trDelaySendL + dl * 0.38f
                    trackDelayBufR[trackDelayIdx] = trDelaySendR + dr * 0.38f
                    trackDelayIdx = (trackDelayIdx + 1) % SAMPLE_RATE
                    mainL += dl * 0.55f
                    mainR += dr * 0.55f
                }

                // Process shared stereo Track Reverb return (damped cross-feedback comb)
                if (trHasRev || abs(trackRevLpL) > 0.0002f || abs(trackRevLpR) > 0.0002f) {
                    val rl = trackRevBufL[trackRevIdxL]
                    val rr = trackRevBufR[trackRevIdxR]
                    trackRevLpL += 0.28f * (rl - trackRevLpL)
                    trackRevLpR += 0.28f * (rr - trackRevLpR)
                    trackRevBufL[trackRevIdxL] = trRevSendL + trackRevLpR * 0.62f
                    trackRevBufR[trackRevIdxR] = trRevSendR + trackRevLpL * 0.62f
                    trackRevIdxL = (trackRevIdxL + 1) % trackRevBufL.size
                    trackRevIdxR = (trackRevIdxR + 1) % trackRevBufR.size
                    mainL += trackRevLpL * 0.50f
                    mainR += trackRevLpR * 0.50f
                }

                playheadSec += 1.0 / SAMPLE_RATE
                if (playheadSec >= song.durationSec) {
                    playheadSec = 0.0
                    isPlaying = false
                }
            }

            // 2. Groove Step Sequencer (sample-accurate with dedicated fillPlayStep + micro-timing!)
            if (isGrooveRunning) {
                if (nextGrooveStepSample == 0L) {
                    nextGrooveStepSample = sampleCounter
                }
                if (sampleCounter >= nextGrooveStepSample) {
                    fireGrooveStepAudioThread(grooveGridCounter, stepSec)
                    val effSwing = if (quantizeMode == QuantizeMode.Q8T) max(swingPct, 33) else swingPct
                    val swingFrac = effSwing.toDouble() / 100.0
                    val dur = if (grooveGridCounter % 2 == 0) stepSec * (1.0 + swingFrac) else stepSec * (1.0 - swingFrac)
                    nextGrooveStepSample += max(800L, (max(0.03, dur) * SAMPLE_RATE).toLong())
                    grooveGridCounter++
                }
            }

            // 3. Mix 28-voice sampler pool (Groove + Click/Cue)
            var grvL = 0f
            var grvR = 0f
            for (v in voices) {
                if (!v.active) continue
                if (v.delaySamples > 0) {
                    v.delaySamples--
                    continue
                }
                val buf = v.pcm
                if (buf == null || v.pos >= buf.size) {
                    v.active = false
                    continue
                }
                val s = buf[v.pos++]
                if (v.isClickOrCue) {
                    clickL += s * v.gainL
                    clickR += s * v.gainR
                } else {
                    grvL += s * v.gainL
                    grvR += s * v.gainR
                }
            }

            // Apply Groove Bus volume / pan / mute / simple 3-band EQ & Delay
            if (!grooveMuted && (!anyTrackSolo || grooveSolo)) {
                val gPanL = min(1f, 1f - groovePan) * grooveVolume
                val gPanR = min(1f, 1f + groovePan) * grooveVolume
                var gl = grvL * gPanL
                var gr = grvR * gPanR

                // Simple 3-band EQ tilt on Groove Bus
                if (abs(grooveFX.eqLowDb) > 0.2f || abs(grooveFX.eqHighDb) > 0.2f) {
                    eqLowStateL += 0.045f * (gl - eqLowStateL)
                    eqLowStateR += 0.045f * (gr - eqLowStateR)
                    val highL = gl - eqLowStateL
                    val highR = gr - eqLowStateR
                    val lowGain = 10f.pow(grooveFX.eqLowDb / 20f)
                    val highGain = 10f.pow(grooveFX.eqHighDb / 20f)
                    gl = eqLowStateL * lowGain + highL * highGain
                    gr = eqLowStateR * lowGain + highR * highGain
                }

                // Simple Delay FX on Groove Bus
                if (grooveFX.delayMix > 0.02f) {
                    val dSamples = ((grooveFX.delayTimeMs / 1000f) * SAMPLE_RATE).toInt().coerceIn(441, SAMPLE_RATE - 1)
                    val readIdx = (delayIdx - dSamples + SAMPLE_RATE) % SAMPLE_RATE
                    val dl = delayBufL[readIdx]
                    val dr = delayBufR[readIdx]
                    delayBufL[delayIdx] = gl + dl * 0.35f
                    delayBufR[delayIdx] = gr + dr * 0.35f
                    delayIdx = (delayIdx + 1) % SAMPLE_RATE
                    gl += dl * grooveFX.delayMix * 0.55f
                    gr += dr * grooveFX.delayMix * 0.55f
                }

                mainL += gl
                mainR += gr
            }

            // 4. Output Routing: Stereo vs Split L/R (CLICK vs MAIN)
            var outL: Float
            var outR: Float
            when (splitRouting) {
                SplitRoutingMode.STEREO -> {
                    val mPanL = min(1f, 1f - masterPan) * masterVolume
                    val mPanR = min(1f, 1f + masterPan) * masterVolume
                    outL = (mainL + clickL) * mPanL
                    outR = (mainR + clickR) * mPanR
                }
                SplitRoutingMode.LEFT_CLICK_RIGHT_MAIN -> {
                    outL = (clickL + clickR) * 0.5f * masterVolume
                    outR = (mainL + mainR) * 0.5f * masterVolume
                }
                SplitRoutingMode.LEFT_MAIN_RIGHT_CLICK -> {
                    outL = (mainL + mainR) * 0.5f * masterVolume
                    outR = (clickL + clickR) * 0.5f * masterVolume
                }
            }

            if (limiterEnabled) {
                outL = tanh(outL.toDouble()).toFloat()
                outR = tanh(outR.toDouble()).toFloat()
            } else {
                outL = outL.coerceIn(-1f, 1f)
                outR = outR.coerceIn(-1f, 1f)
            }

            out[i * 2] = outL
            out[i * 2 + 1] = outR
            val aL = abs(outL)
            val aR = abs(outR)
            if (aL > peakL) peakL = aL
            if (aR > peakR) peakR = aR
            sampleCounter++
        }

        mainHandler.post {
            listener?.onMeterUpdate(peakL, peakR)
        }
    }

    private fun fireGrooveStepAudioThread(gridStep: Int, stepSec: Double) {
        val baseKey = activeVarKey
        val basePat = patterns[baseKey] ?: patterns["varA"]
        val baseTotal = max(16, basePat?.steps ?: 16)
        val baseStep = ((gridStep % baseTotal) + baseTotal) % baseTotal

        val pFill = pendingFillKey
        if (pFill != null && (baseStep % 8 == 0)) {
            activeFillKey = pFill
            pendingFillKey = null
            fillPlayStep = 0
        }

        val curFill = activeFillKey
        val playingFill = !curFill.isNullOrEmpty()
        val patKey = if (playingFill) curFill!! else baseKey
        val pat = patterns[patKey] ?: patterns["varA"] ?: return
        val totalSteps = max(16, pat.steps)
        val step = if (playingFill) (((fillPlayStep % totalSteps) + totalSteps) % totalSteps) else baseStep

        val stepSamples = stepSec * SAMPLE_RATE
        for (p in kitPieces) {
            if (p.muted) continue
            val lane = pat.lanes[p.pieceId] ?: continue
            if (step >= lane.size) continue
            val vel = lane[step]
            if (vel > 0) {
                val offLane = pat.offsets[p.pieceId]
                val offFrac = if (offLane != null && step < offLane.size) offLane[step].coerceIn(-0.48f, 0.48f) else 0f
                // Shift base slightly forward (+0.5 step lookahead when negative offset exists, or direct positive delay)
                val delaySamples = max(0, ((offFrac + 0.48f) * stepSamples * 0.5f).roundToInt())
                val vNorm = (vel / 127f).coerceIn(0.12f, 1f)
                triggerKitPieceInternal(p, vNorm, true, if (abs(offFrac) > 0.005f) delaySamples else 0)
            }
        }

        if (midiClockOutEnabled) {
            onSendMidiClockPulse?.invoke()
        }

        grooveStep = step
        mainHandler.post {
            listener?.onPatternStepUpdate(step, patKey)
        }

        if (playingFill) {
            if (fillPlayStep + 1 >= totalSteps) {
                if (activeFillKey == "ending") {
                    fillPlayStep = 0
                    mainHandler.postDelayed({ stopGroove() }, 180)
                } else {
                    activeFillKey = null
                    fillPlayStep = 0
                }
            } else {
                fillPlayStep += 1
            }
        } else if (((step + 1) % totalSteps) == 0 && activeVarKey == "intro") {
            activeVarKey = "varA"
        }
    }

    private fun triggerInternalVoice(pcm: FloatArray, vol: Float, pan: Float, delaySamples: Int, isClickOrCue: Boolean) {
        val v = voices[voiceCursor % MAX_VOICES]
        voiceCursor++
        v.active = false
        v.pcm = pcm
        v.pos = 0
        v.delaySamples = max(0, delaySamples)
        v.gainL = min(1f, 1f - pan) * vol
        v.gainR = min(1f, 1f + pan) * vol
        v.isClickOrCue = isClickOrCue
        v.active = true
    }

    private fun triggerKitPieceInternal(piece: KocretKitPiece, vel01: Float, humanize: Boolean, delaySamples: Int) {
        val pcm = piece.pcmData ?: return
        val hum = if (humanize) (humanizePct / 100f) else 0f
        val jitter = 1f + (Random.nextFloat() * 2f - 1f) * 0.06f * hum
        val finalVol = (vel01 * piece.volume * jitter).coerceIn(0.08f, 0.90f)
        triggerInternalVoice(pcm, finalVol, piece.pan, delaySamples, false)
    }

    fun triggerKitPieceId(pieceId: String, vel01: Float = 0.9f, humanize: Boolean = false) {
        val p = kitPieces.firstOrNull { it.pieceId == pieceId } ?: return
        if (p.muted) return
        triggerKitPieceInternal(p, vel01, humanize, 0)
    }

    // ------------------------------------------------------------------------
    // Transport & Groove Controls
    // ------------------------------------------------------------------------
    fun togglePlay() {
        isPlaying = !isPlaying
        if (isPlaying) {
            lastClickBeatIndex = -1
            lastCueSectionIdx = -1
        }
    }

    fun stopAndRewind() {
        isPlaying = false
        playheadSec = 0.0
        lastClickBeatIndex = -1
        lastCueSectionIdx = -1
        repeatSectionIdx = -1
        repeatCountDone = 0
        stopRecording()
    }

    fun panicStopAll() {
        isPlaying = false
        stopGroove()
        stopRecording()
        for (v in voices) v.active = false
        notifyStatus("PANIC STOP — Semua audio dihentikan.")
    }

    fun seekToSec(sec: Double) {
        playheadSec = sec.coerceIn(0.0, currentSong.durationSec)
        lastClickBeatIndex = -1
        lastCueSectionIdx = -1
        repeatSectionIdx = -1
        repeatCountDone = 0
    }

    fun startGroove() {
        if (isGrooveRunning) return
        activeFillKey = null
        fillPlayStep = 0
        grooveGridCounter = 0
        nextGrooveStepSample = sampleCounter
        isGrooveRunning = true
    }

    fun stopGroove() {
        isGrooveRunning = false
        activeFillKey = null
        pendingFillKey = null
        fillPlayStep = 0
        nextGrooveStepSample = 0L
        mainHandler.post {
            listener?.onPatternStepUpdate(-1, editingPatKey)
        }
    }

    fun toggleGroove() {
        if (isGrooveRunning) stopGroove() else startGroove()
    }

    fun queueFill(fillKey: String) {
        pendingFillKey = fillKey
        if (!isGrooveRunning) startGroove()
    }

    // ------------------------------------------------------------------------
    // MIDI Note Handling (Channel-Aware + Auto-Swap MIDI Learn, Zero +12 Ghost!)
    // ------------------------------------------------------------------------
    fun handleIncomingMidiNote(note: Int, velocity: Int, channel: Int) {
        if (velocity <= 0) return

        // 1. MIDI Learn assignment
        val learnId = midiLearningLaneId
        if (learnId != null) {
            val target = kitPieces.firstOrNull { it.pieceId == learnId }
            var learnedId: String? = null
            if (target != null) {
                val oldNote = target.midiNote
                val oldCh = target.midiChannel
                var swapped: KocretKitPiece? = null
                for (other in kitPieces) {
                    if (other === target) continue
                    val sameSlot = (other.midiNote == note) && (other.midiChannel == channel || other.midiChannel == 0)
                    if (sameSlot) {
                        other.midiNote = oldNote
                        other.midiChannel = oldCh
                        swapped = other
                        break
                    }
                }
                target.midiNote = note
                target.midiChannel = channel
                learnedId = target.pieceId
                triggerKitPieceInternal(target, max(0.35f, velocity / 127f), false, 0)
                if (swapped != null) {
                    notifyStatus("MIDI Learn OK: ${target.name} -> Ch$channel N$note (tukar dgn ${swapped.name})")
                } else {
                    notifyStatus("MIDI Learn OK: ${target.name} -> Ch$channel N$note")
                }
            }
            midiLearningLaneId = null
            mainHandler.post {
                listener?.onMidiNoteReceived(note, velocity, channel, learnedId)
            }
            return
        }

        // 2. Exact (channel + note) match first, then Any-channel (0) fallback
        val hit = kitPieces.firstOrNull { it.midiNote == note && it.midiChannel == channel }
            ?: kitPieces.firstOrNull { it.midiNote == note && it.midiChannel == 0 }

        if (hit != null) {
            if (!hit.muted) {
                triggerKitPieceInternal(hit, max(0.2f, velocity / 120f), false, 0)
            }
            if (midiRecEnabled) {
                val pat = patterns[editingPatKey] ?: patterns["varA"]
                if (pat != null) {
                    val total = max(16, pat.steps)
                    val qDiv = quantizeMode.div
                    val targetStep = if (isGrooveRunning) {
                        var s = ((grooveStep) % total + total) % total
                        if (qDiv > 1) s = (((s.toDouble() / qDiv).roundToInt() * qDiv) % total)
                        s
                    } else {
                        val s = ((midiStepCursor % total) + total) % total
                        midiStepCursor = (s + qDiv) % total
                        s
                    }
                    pushPatternUndo()
                    if (midiReplaceMode) {
                        for (kp in kitPieces) {
                            val ln = pat.ensureLane(kp.pieceId)
                            if (targetStep < ln.size) ln[targetStep] = 0
                        }
                    }
                    val ln = pat.ensureLane(hit.pieceId)
                    if (targetStep < ln.size) ln[targetStep] = velocity.coerceIn(20, 127)
                }
            }
        }

        mainHandler.post {
            listener?.onMidiNoteReceived(note, velocity, channel, hit?.pieceId)
        }
    }

    // ------------------------------------------------------------------------
    // Pattern Editing Helpers (Undo, Redo, Shift, Vel, Quantize, Resize, 2x, Clear)
    // ------------------------------------------------------------------------
    fun pushPatternUndo() {
        val pat = patterns[editingPatKey] ?: return
        patternUndoStack.addLast(editingPatKey to pat.deepCopy())
        while (patternUndoStack.size > 30) patternUndoStack.removeFirst()
        patternRedoStack.clear()
    }

    fun undoPattern(): Boolean {
        if (patternUndoStack.isEmpty()) return false
        val (key, prev) = patternUndoStack.removeLast()
        patterns[key]?.let { patternRedoStack.addLast(key to it.deepCopy()) }
        patterns[key] = prev
        editingPatKey = key
        return true
    }

    fun redoPattern(): Boolean {
        if (patternRedoStack.isEmpty()) return false
        val (key, next) = patternRedoStack.removeLast()
        patterns[key]?.let { patternUndoStack.addLast(key to it.deepCopy()) }
        patterns[key] = next
        editingPatKey = key
        return true
    }

    fun shiftEditingPatternBy(delta: Int) {
        val pat = patterns[editingPatKey] ?: return
        pushPatternUndo()
        val n = pat.steps
        for (lid in pat.lanes.keys.toList()) {
            val lane = pat.lanes[lid] ?: continue
            if (lane.size != n) continue
            val rot = IntArray(n)
            for (i in 0 until n) rot[((i + delta) % n + n) % n] = lane[i]
            pat.lanes[lid] = rot

            val off = pat.offsets[lid]
            if (off != null && off.size == n) {
                val offRot = FloatArray(n)
                for (i in 0 until n) offRot[((i + delta) % n + n) % n] = off[i]
                pat.offsets[lid] = offRot
            }
        }
    }

    fun scaleEditingPatternVelocityBy(delta: Int) {
        val pat = patterns[editingPatKey] ?: return
        pushPatternUndo()
        for (lane in pat.lanes.values) {
            for (i in lane.indices) {
                if (lane[i] > 0) lane[i] = (lane[i] + delta).coerceIn(15, 127)
            }
        }
    }

    fun quantizeEditingPattern() {
        val pat = patterns[editingPatKey] ?: return
        if (quantizeMode == QuantizeMode.OFF) return
        pushPatternUndo()
        if (quantizeMode == QuantizeMode.Q16) {
            pat.offsets.clear()
            return
        }
        val div = quantizeMode.div
        val n = pat.steps
        for (lid in pat.lanes.keys.toList()) {
            val lane = pat.lanes[lid] ?: continue
            val next = IntArray(n)
            for (i in 0 until min(n, lane.size)) {
                val v = lane[i]
                if (v > 0) {
                    val snapped = ((i.toDouble() / div).roundToInt() * div) % n
                    if (v > next[snapped]) next[snapped] = v
                }
            }
            pat.lanes[lid] = next
            pat.offsets.remove(lid)
        }
    }

    fun setEditingPatternSteps(steps: Int) {
        val newLen = when (steps) {
            64 -> 64
            32 -> 32
            else -> 16
        }
        val pat = patterns[editingPatKey] ?: return
        if (pat.steps == newLen) return
        pushPatternUndo()
        val oldLen = max(1, pat.steps)
        for (p in kitPieces) {
            val oldLane = pat.lanes[p.pieceId]
            val nextLane = IntArray(newLen) { i ->
                if (oldLane != null && oldLane.isNotEmpty()) oldLane[i % oldLen] else 0
            }
            pat.lanes[p.pieceId] = nextLane

            val oldOff = pat.offsets[p.pieceId]
            if (oldOff != null && oldOff.isNotEmpty()) {
                pat.offsets[p.pieceId] = FloatArray(newLen) { i -> oldOff[i % oldLen] }
            }
        }
        pat.steps = newLen
    }

    fun doubleEditingPattern(): Boolean {
        val pat = patterns[editingPatKey] ?: return false
        if (pat.steps >= 64) {
            notifyStatus("Pattern sudah maksimal 4 Bar (64 step).")
            return false
        }
        val next = if (pat.steps <= 16) 32 else 64
        setEditingPatternSteps(next)
        notifyStatus("Pattern '$editingPatKey' digandakan jadi $next step.")
        return true
    }

    fun clearEditingPattern() {
        val pat = patterns[editingPatKey] ?: return
        pushPatternUndo()
        for (p in kitPieces) {
            pat.lanes[p.pieceId] = IntArray(pat.steps)
        }
        pat.offsets.clear()
        notifyStatus("Semua not di '$editingPatKey' dihapus (Undo tersedia).")
    }

    fun resetEditingPattern() {
        pushPatternUndo()
        patterns[editingPatKey] = buildDefaultPatternForKey(editingPatKey)
    }

    fun copyEditingPattern() {
        val pat = patterns[editingPatKey] ?: return
        patternClipboard = pat.deepCopy()
        notifyStatus("Pattern '$editingPatKey' disalin.")
    }

    fun pasteToEditingPattern(): Boolean {
        val clip = patternClipboard ?: run {
            notifyStatus("Clipboard MIDI kosong — Copy pattern dulu.")
            return false
        }
        pushPatternUndo()
        val copy = clip.deepCopy()
        copy.patKey = editingPatKey
        patterns[editingPatKey] = copy
        notifyStatus("Pattern ditempel ke '$editingPatKey'.")
        return true
    }

    // ------------------------------------------------------------------------
    // Custom Kit WAV & Built-in Synth Kit
    // ------------------------------------------------------------------------
    fun addSynthKitPiece(synthType: String): KocretKitPiece {
        val used = kitPieces.map { it.midiNote }.toSet()
        var freeNote = 36
        while (used.contains(freeNote) && freeNote < 120) freeNote++
        val id = "synth_${UUID.randomUUID().toString().take(6)}"
        val color = KocretPalette.sectionColors[kitPieces.size % KocretPalette.sectionColors.size]
        val piece = KocretKitPiece(
            pieceId = id,
            name = synthType,
            color = color,
            midiNote = freeNote,
            isCustom = true,
            synthType = synthType,
            pcmData = synthesizePercussion(synthType)
        )
        kitPieces.add(piece)
        for (pat in patterns.values) pat.ensureLane(id)
        notifyStatus("Synth Kit '$synthType' ditambahkan (N$freeNote).")
        return piece
    }

    fun addCustomKitFromUri(uri: Uri, displayName: String): KocretKitPiece? {
        val stereo = decodeAudioUriToStereoFloat(uri) ?: return null
        val mono = FloatArray(stereo.size / 2) { i -> (stereo[i * 2] + stereo[i * 2 + 1]) * 0.5f }
        // Copy raw file into app internal storage so auto-load always finds it
        val sampleDir = File(context.filesDir, "custom_kits").apply { mkdirs() }
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val destFile = File(sampleDir, "${UUID.randomUUID().toString().take(6)}_$safeName")
        try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                FileOutputStream(destFile).use { outs -> ins.copyTo(outs) }
            }
        } catch (_: Throwable) {
        }
        val used = kitPieces.map { it.midiNote }.toSet()
        var freeNote = 36
        while (used.contains(freeNote) && freeNote < 120) freeNote++
        val id = "kit_${UUID.randomUUID().toString().take(6)}"
        val cleanTitle = displayName.substringBeforeLast('.')
        val piece = KocretKitPiece(
            pieceId = id,
            name = cleanTitle.take(18),
            color = KocretPalette.sectionColors[kitPieces.size % KocretPalette.sectionColors.size],
            midiNote = freeNote,
            isCustom = true,
            customPath = destFile.absolutePath,
            pcmData = mono
        )
        kitPieces.add(piece)
        for (pat in patterns.values) pat.ensureLane(id)
        notifyStatus("Sample '$cleanTitle' ditambahkan ke Groove (N$freeNote).")
        return piece
    }

    fun resetDefaultKit() {
        initDefaultKitAndPatterns()
        notifyStatus("Kit Groove di-reset ke bawaan.")
    }

    fun synthesizePercussion(type: String): FloatArray {
        val dur = when (type) {
            "Hi-Hat Open" -> 0.42
            "Kick Punch" -> 0.32
            "Snare Tight", "Clap Studio" -> 0.24
            else -> 0.16
        }
        val n = (SAMPLE_RATE * dur).toInt()
        val out = FloatArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val noise = Random.nextFloat() * 2f - 1f
            out[i] = when (type) {
                "Kick Punch" -> {
                    val f = 48.0 + 130.0 * exp(-t * 36.0)
                    (sin(2.0 * PI * f * t) * exp(-t * 11.0)).toFloat() * 0.95f
                }
                "Snare Tight" -> {
                    val body = sin(2.0 * PI * 185.0 * t) * exp(-t * 22.0)
                    val snap = noise * exp(-t * 28.0) * 0.75
                    (body * 0.6 + snap).toFloat()
                }
                "Hi-Hat Closed" -> (noise * exp(-t * 65.0) * 0.65).toFloat()
                "Hi-Hat Open" -> (noise * exp(-t * 9.5) * 0.62).toFloat()
                "Clap Studio" -> {
                    val burst = if (t < 0.03) sin(t * 260.0) else 1.0
                    (noise * exp(-t * 18.0) * burst * 0.85).toFloat()
                }
                "Shaker" -> (noise * sin(PI * min(1.0, t / 0.12)) * exp(-t * 16.0) * 0.55).toFloat()
                "Cowbell" -> ((sin(2.0 * PI * 540.0 * t) + 0.7 * sin(2.0 * PI * 805.0 * t)) * exp(-t * 18.0) * 0.55).toFloat()
                else -> (sin(2.0 * PI * 420.0 * t) * exp(-t * 45.0) * 0.9 + noise * exp(-t * 50.0) * 0.3).toFloat()
            }
        }
        return out
    }

    // ------------------------------------------------------------------------
    // Multitrack Audio Import & Native AudioRecord
    // ------------------------------------------------------------------------
    fun addAudioTrackFromPcm(
        displayName: String,
        stereo: FloatArray,
        filePath: String? = null,
        customColor: Int? = null
    ): KocretTrack {
        val dur = (stereo.size / 2).toDouble() / SAMPLE_RATE
        val tr = KocretTrack(
            name = displayName.substringBeforeLast('.').take(22),
            filePath = filePath,
            color = customColor ?: KocretPalette.sectionColors[currentSong.tracks.size % KocretPalette.sectionColors.size]
        )
        tr.pcmStereo = stereo
        tr.durationSec = dur
        tr.origBpm = currentSong.bpm
        tr.peaks = computeWaveformPeaks(stereo, 600)
        tr.clips.add(KocretClip(name = tr.name, startOffsetSec = 0.0, trimStartSec = 0.0, clipDurationSec = dur))
        currentSong.tracks.add(tr)
        if (dur + 8.0 > currentSong.durationSec) currentSong.durationSec = dur + 8.0
        notifyStatus("Stem '${tr.name}' dimuat (${String.format("%.1f", dur)} dtk).")
        return tr
    }

    fun addAudioTrackFromUri(uri: Uri, displayName: String): KocretTrack? {
        val stereo = decodeAudioUriToStereoFloat(uri) ?: return null
        val dur = (stereo.size / 2).toDouble() / SAMPLE_RATE
        val tr = KocretTrack(
            name = displayName.substringBeforeLast('.').take(22),
            filePath = uri.toString(),
            color = KocretPalette.sectionColors[currentSong.tracks.size % KocretPalette.sectionColors.size]
        )
        tr.pcmStereo = stereo
        tr.durationSec = dur
        tr.origBpm = currentSong.bpm
        tr.peaks = computeWaveformPeaks(stereo, 600)
        tr.clips.add(KocretClip(name = tr.name, startOffsetSec = 0.0, trimStartSec = 0.0, clipDurationSec = dur))
        currentSong.tracks.add(tr)
        if (dur + 8.0 > currentSong.durationSec) currentSong.durationSec = dur + 8.0
        notifyStatus("Audio '${tr.name}' dimuat (${String.format("%.1f", dur)} dtk).")
        return tr
    }

    fun splitTrackAtPlayhead(track: KocretTrack): Boolean {
        val ph = playheadSec
        val target = track.clips.firstOrNull { ph > it.startOffsetSec + 0.08 && ph < it.startOffsetSec + it.clipDurationSec - 0.08 }
            ?: return false
        val splitOffset = ph - target.startOffsetSec
        val rightClip = KocretClip(
            name = "${target.name} (R)",
            startOffsetSec = ph,
            trimStartSec = target.trimStartSec + splitOffset,
            clipDurationSec = target.clipDurationSec - splitOffset
        )
        target.clipDurationSec = splitOffset
        track.clips.add(rightClip)
        notifyStatus("Clip '${track.name}' dibelah di ${String.format("%.2f", ph)}s.")
        return true
    }

    fun duplicateTrack(track: KocretTrack): KocretTrack {
        val cp = KocretTrack(
            name = "${track.name} Copy",
            filePath = track.filePath,
            color = KocretPalette.sectionColors[currentSong.tracks.size % KocretPalette.sectionColors.size]
        )
        cp.volume = track.volume
        cp.pan = track.pan
        cp.pcmStereo = track.pcmStereo
        cp.durationSec = track.durationSec
        cp.peaks = track.peaks
        for (cl in track.clips) cp.clips.add(cl.copy(clipId = UUID.randomUUID().toString()))
        currentSong.tracks.add(cp)
        return cp
    }

    fun startRecording() {
        if (isRecording) return
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            notifyStatus("Mikrofon tidak tersedia.")
            return
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf * 2, 8192)
            )
        } catch (se: SecurityException) {
            notifyStatus("Izin mikrofon belum diberikan.")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            notifyStatus("Gagal inisialisasi rekaman audio.")
            return
        }
        isRecording = true
        stopRecFlag.set(false)
        val startOffset = playheadSec
        if (!isPlaying) togglePlay()

        recordThread = Thread {
            val shortBuf = ShortArray(2048)
            val chunks = ArrayList<ShortArray>()
            var totalSamples = 0
            rec.startRecording()
            val t0 = System.currentTimeMillis()
            while (!stopRecFlag.get()) {
                val read = rec.read(shortBuf, 0, shortBuf.size)
                if (read > 0) {
                    val copy = shortBuf.copyOf(read)
                    chunks.add(copy)
                    totalSamples += read
                    var pk = 0f
                    for (s in copy) {
                        val a = abs(s.toInt()) / 32768f
                        if (a > pk) pk = a
                    }
                    val elapsed = (System.currentTimeMillis() - t0) / 1000.0
                    mainHandler.post { listener?.onRecordingUpdate(pk, elapsed) }
                }
            }
            try {
                rec.stop()
                rec.release()
            } catch (_: Throwable) {
            }
            isRecording = false
            if (totalSamples > 0) {
                val stereo = FloatArray(totalSamples * 2)
                var w = 0
                for (c in chunks) {
                    for (s in c) {
                        val f = s / 32768f
                        stereo[w++] = f
                        stereo[w++] = f
                    }
                }
                val dur = totalSamples.toDouble() / SAMPLE_RATE
                val tr = KocretTrack(
                    name = "Rec ${currentSong.tracks.size + 1}",
                    color = Color.rgb(239, 68, 68)
                )
                tr.pcmStereo = stereo
                tr.durationSec = dur
                tr.origBpm = currentSong.bpm
                tr.peaks = computeWaveformPeaks(stereo, 500)
                tr.clips.add(KocretClip(name = tr.name, startOffsetSec = startOffset, trimStartSec = 0.0, clipDurationSec = dur))
                currentSong.tracks.add(tr)
                mainHandler.post { listener?.onRecordingFinished(tr) }
            }
        }.apply { start() }
    }

    fun stopRecording() {
        if (!isRecording) return
        stopRecFlag.set(true)
    }

    // ------------------------------------------------------------------------
    // Audio Decoding Helpers (Native WAV + MediaExtractor/MediaCodec)
    // ------------------------------------------------------------------------
    private fun decodeWavBytesToMonoFloat(bytes: ByteArray): FloatArray? {
        if (bytes.size < 44) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte()) return null
        val channels = bb.getShort(22).toInt().coerceAtLeast(1)
        val bitsPerSample = bb.getShort(34).toInt().coerceAtLeast(16)
        var pos = 12
        var dataStart = -1
        var dataSize = 0
        while (pos + 8 <= bytes.size) {
            val tag = String(bytes, pos, 4)
            val sz = bb.getInt(pos + 4)
            if (tag == "data") {
                dataStart = pos + 8
                dataSize = min(sz, bytes.size - dataStart)
                break
            }
            pos += 8 + max(0, sz)
        }
        if (dataStart < 0 || dataSize <= 0) return null
        val bytesPerSample = bitsPerSample / 8
        val frames = dataSize / (channels * bytesPerSample)
        val out = FloatArray(frames)
        var offset = dataStart
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += when (bitsPerSample) {
                    16 -> bb.getShort(offset) / 32768f
                    24 -> {
                        val b0 = bytes[offset].toInt() and 0xFF
                        val b1 = bytes[offset + 1].toInt() and 0xFF
                        val b2 = bytes[offset + 2].toInt()
                        ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
                    }
                    else -> bb.getShort(offset) / 32768f
                }
                offset += bytesPerSample
            }
            out[i] = sum / channels
        }
        return out
    }

    fun decodeAudioUriToStereoFloat(uri: Uri): FloatArray? {
        // Fast path for WAV files
        try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                val raw = ins.readBytes()
                if (raw.size > 44 && raw[0] == 'R'.code.toByte() && raw[1] == 'I'.code.toByte()) {
                    val mono = decodeWavBytesToMonoFloat(raw)
                    if (mono != null) {
                        val stereo = FloatArray(mono.size * 2)
                        for (i in mono.indices) {
                            stereo[i * 2] = mono[i]
                            stereo[i * 2 + 1] = mono[i]
                        }
                        return stereo
                    }
                }
            }
        } catch (_: Throwable) {
        }

        // Universal Android MediaExtractor + MediaCodec decoder (MP3, M4A, AAC, FLAC, OGG)
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var audioTrackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    format = f
                    break
                }
            }
            if (audioTrackIdx < 0 || format == null) return null
            extractor.selectTrack(audioTrackIdx)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 5000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        val chunk = ByteArray(info.size)
                        outBuf.position(info.offset)
                        outBuf.get(chunk)
                        pcmOut.write(chunk)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
            }
            codec.stop()
            codec.release()

            val bytes = pcmOut.toByteArray()
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val totalShorts = bytes.size / 2
            val frames = totalShorts / max(1, channels)
            val stereo = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val l = bb.getShort(i * channels * 2) / 32768f
                val r = if (channels >= 2) bb.getShort((i * channels + 1) * 2) / 32768f else l
                stereo[i * 2] = l
                stereo[i * 2 + 1] = r
            }
            stereo
        } catch (_: Throwable) {
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun computeWaveformPeaks(stereo: FloatArray, buckets: Int): FloatArray {
        val frames = stereo.size / 2
        if (frames <= 0) return FloatArray(0)
        val out = FloatArray(buckets)
        val step = max(1, frames / buckets)
        for (b in 0 until buckets) {
            var pk = 0f
            val start = b * step
            val end = min(frames, start + step)
            for (f in start until end) {
                val a = max(abs(stereo[f * 2]), abs(stereo[f * 2 + 1]))
                if (a > pk) pk = a
            }
            out[b] = pk
        }
        return out
    }

    // ------------------------------------------------------------------------
    // Save / Load Kit (.kocretkit), Pattern Bank (.kocretbank), & Project (.kocret)
    // ------------------------------------------------------------------------
    fun saveKitToFile(file: File, preserveName: Boolean = false): Boolean {
        return try {
            val arr = JSONArray()
            for (p in kitPieces) {
                val o = JSONObject().apply {
                    put("pieceId", p.pieceId)
                    put("name", p.name)
                    put("wavKey", p.wavKey)
                    put("midiNote", p.midiNote)
                    put("midiChannel", p.midiChannel)
                    put("volume", p.volume.toDouble())
                    put("pan", p.pan.toDouble())
                    put("muted", p.muted)
                    put("isCustom", p.isCustom)
                    put("color", p.color)
                    if (!p.synthType.isNullOrEmpty()) put("synthType", p.synthType)
                    if (!p.customPath.isNullOrEmpty()) {
                        put("customPath", p.customPath)
                        val f = File(p.customPath!!)
                        if (f.exists() && f.length() in 1..(12 * 1024 * 1024)) {
                            put("audioBase64", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
                        }
                    }
                }
                arr.put(o)
            }
            val title = if (preserveName) currentKitName else file.nameWithoutExtension
            if (!preserveName) currentKitName = title
            val root = JSONObject().apply {
                put("type", "kocret_kit")
                put("version", 1)
                put("kitName", title)
                put("pieces", arr)
            }
            file.writeText(root.toString(2))
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun loadKitFromFile(file: File): Boolean {
        return try {
            if (!file.exists()) return false
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("pieces") ?: return false
            val loaded = ArrayList<KocretKitPiece>()
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val pid = d.optString("pieceId", "pad_$i")
                val name = d.optString("name", pid)
                val wavKey = d.optString("wavKey", "")
                val synthType = d.optString("synthType", "").ifEmpty { null }
                val customPath = d.optString("customPath", "").ifEmpty { null }
                var pcm: FloatArray? = null
                if (synthType != null) {
                    pcm = synthesizePercussion(synthType)
                } else if (customPath != null && File(customPath).exists()) {
                    val st = decodeAudioUriToStereoFloat(Uri.fromFile(File(customPath)))
                    if (st != null) pcm = FloatArray(st.size / 2) { k -> (st[k * 2] + st[k * 2 + 1]) * 0.5f }
                } else {
                    val b64 = d.optString("audioBase64", "")
                    if (b64.isNotEmpty()) {
                        val raw = Base64.decode(b64, Base64.DEFAULT)
                        pcm = decodeWavBytesToMonoFloat(raw)
                    }
                }
                if (pcm == null && wavKey.isNotEmpty()) pcm = sampleCache[wavKey]
                if (pcm == null) pcm = sampleCache[pid] ?: sampleCache["sabet_$sabetKey"]

                loaded.add(
                    KocretKitPiece(
                        pieceId = pid,
                        name = name,
                        wavKey = wavKey,
                        color = d.optInt("color", KocretPalette.sectionColors[i % KocretPalette.sectionColors.size]),
                        volume = d.optDouble("volume", 0.9).toFloat(),
                        pan = d.optDouble("pan", 0.0).toFloat(),
                        muted = d.optBoolean("muted", false),
                        midiNote = d.optInt("midiNote", 36 + i),
                        midiChannel = d.optInt("midiChannel", 0),
                        isCustom = d.optBoolean("isCustom", false),
                        customPath = customPath,
                        synthType = synthType,
                        pcmData = pcm
                    )
                )
            }
            if (loaded.isEmpty()) return false
            currentKitName = root.optString("kitName", currentKitName)
            kitPieces.clear()
            kitPieces.addAll(loaded)
            for (pat in patterns.values) {
                for (p in kitPieces) pat.ensureLane(p.pieceId)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun saveAllPatternsBankToFile(file: File): Boolean {
        return try {
            val all = JSONObject()
            for ((k, p) in patterns) all.put(k, p.toJson())
            val root = JSONObject().apply {
                put("type", "kocret_pattern_bank")
                put("version", 1)
                put("bpm", currentSong.bpm)
                put("swing", swingPct)
                put("patterns", all)
            }
            file.writeText(root.toString(2))
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun loadPatternOrBankFromFile(file: File): Boolean {
        return try {
            if (!file.exists()) return false
            val root = JSONObject(file.readText())
            val type = root.optString("type", "")
            if (type == "kocret_pattern_bank") {
                val all = root.optJSONObject("patterns") ?: return false
                val it = all.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val po = all.optJSONObject(k) ?: continue
                    val pat = KocretPattern.fromJson(k, po)
                    for (p in kitPieces) pat.ensureLane(p.pieceId)
                    patterns[k] = pat
                }
                if (root.has("swing")) swingPct = root.optInt("swing", swingPct)
                return true
            }
            if (root.has("lanes")) {
                pushPatternUndo()
                val pat = KocretPattern.fromJson(editingPatKey, root)
                for (p in kitPieces) pat.ensureLane(p.pieceId)
                patterns[editingPatKey] = pat
                return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun saveProjectToFile(file: File): Boolean {
        return try {
            val s = currentSong
            val secArr = JSONArray()
            for (sec in s.sections) {
                secArr.put(JSONObject().apply {
                    put("name", sec.name)
                    put("startSec", sec.startSec)
                    put("repeatCount", sec.repeatCount)
                    put("isCueOnly", sec.isCueOnly)
                    put("color", sec.color)
                })
            }
            val root = JSONObject().apply {
                put("title", s.title)
                put("artist", s.artist)
                put("keyName", s.keyName)
                put("bpm", s.bpm)
                put("meter", s.meter)
                put("beat1Sec", s.beat1Sec)
                put("durationSec", s.durationSec)
                put("transposeSemitones", s.transposeSemitones)
                put("lyricsText", s.lyricsText)
                put("sections", secArr)
                put("grooveVolume", grooveVolume.toDouble())
                put("groovePan", groovePan.toDouble())
                put("grooveFX", grooveFX.toJson())
                put("masterPan", masterPan.toDouble())
                put("clickVolume", clickVolume.toDouble())
                put("clickEnabled", clickEnabled)
                put("clickPan", clickPan.toDouble())
                put("clickSolo", clickSolo)
                put("cueEnabled", cueEnabled)
                put("cueVolume", cueVolume.toDouble())
                put("cuePan", cuePan.toDouble())
                put("cueSolo", cueSolo)
                put("cueLeadInBeats", cueLeadInBeats)
                put("splitRouting", splitRouting.ordinal)
            }
            file.writeText(root.toString(2))
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun loadProjectFromFile(file: File): Boolean {
        return try {
            if (!file.exists()) return false
            val root = JSONObject(file.readText())
            val s = currentSong
            s.title = root.optString("title", s.title)
            s.artist = root.optString("artist", s.artist)
            s.keyName = root.optString("keyName", s.keyName)
            s.bpm = root.optDouble("bpm", s.bpm).coerceIn(40.0, 260.0)
            s.meter = root.optInt("meter", 4)
            s.beat1Sec = root.optDouble("beat1Sec", 0.0)
            s.durationSec = root.optDouble("durationSec", 240.0)
            s.transposeSemitones = root.optInt("transposeSemitones", 0)
            s.lyricsText = root.optString("lyricsText", s.lyricsText)
            val secArr = root.optJSONArray("sections")
            if (secArr != null && secArr.length() > 0) {
                s.sections.clear()
                for (i in 0 until secArr.length()) {
                    val o = secArr.optJSONObject(i) ?: continue
                    s.sections.add(
                        KocretSection(
                            name = o.optString("name", "Part ${i + 1}"),
                            startSec = o.optDouble("startSec", i * 24.0),
                            repeatCount = o.optInt("repeatCount", 1),
                            isCueOnly = o.optBoolean("isCueOnly", false),
                            color = o.optInt("color", KocretPalette.sectionColors[i % KocretPalette.sectionColors.size])
                        )
                    )
                }
            }
            grooveVolume = root.optDouble("grooveVolume", grooveVolume.toDouble()).toFloat()
            groovePan = root.optDouble("groovePan", groovePan.toDouble()).toFloat()
            grooveFX.loadFromJson(root.optJSONObject("grooveFX"))
            masterPan = root.optDouble("masterPan", masterPan.toDouble()).toFloat().coerceIn(-1f, 1f)
            clickVolume = root.optDouble("clickVolume", clickVolume.toDouble()).toFloat()
            clickEnabled = root.optBoolean("clickEnabled", clickEnabled)
            clickPan = root.optDouble("clickPan", clickPan.toDouble()).toFloat().coerceIn(-1f, 1f)
            clickSolo = root.optBoolean("clickSolo", clickSolo)
            cueEnabled = root.optBoolean("cueEnabled", cueEnabled)
            cueVolume = root.optDouble("cueVolume", cueVolume.toDouble()).toFloat()
            cuePan = root.optDouble("cuePan", cuePan.toDouble()).toFloat().coerceIn(-1f, 1f)
            cueSolo = root.optBoolean("cueSolo", cueSolo)
            cueLeadInBeats = root.optInt("cueLeadInBeats", cueLeadInBeats).coerceIn(1, 4)
            val sr = root.optInt("splitRouting", 0)
            splitRouting = SplitRoutingMode.values().getOrElse(sr) { SplitRoutingMode.STEREO }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun addNewSong(title: String): KocretSong {
        panicStopAll()
        val s = KocretSong(title = title.ifBlank { "Lagu ${songs.size + 1}" })
        songs.add(s)
        activeSongIndex = songs.size - 1
        notifyStatus("Lagu baru ditambahkan: ${s.title}")
        return s
    }

    fun selectSong(index: Int) {
        if (index !in songs.indices || index == activeSongIndex) return
        panicStopAll()
        activeSongIndex = index
        notifyStatus("Setlist #${index + 1}: ${currentSong.title} (${currentSong.bpm.toInt()} BPM)")
    }

    fun notifyStatus(msg: String) {
        mainHandler.post { listener?.onStatusMessage(msg) }
    }
}
