package com.kocret.sequencer

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class QuantizeMode(val label: String, val div: Int) {
    OFF("Off", 1),
    Q4("1/4", 4),
    Q8("1/8", 2),
    Q8T("1/8T", 2),
    Q16("1/16", 1)
}

enum class SnapMode(val label: String) {
    BAR("Bar"),
    BEAT("Beat"),
    FREE("Free")
}

enum class SplitRoutingMode(val label: String) {
    STEREO("Out: Stereo"),
    LEFT_CLICK_RIGHT_MAIN("L: Click • R: Main"),
    LEFT_MAIN_RIGHT_CLICK("L: Main • R: Click")
}

data class KocretFX(
    var eqLowDb: Float = 0f,
    var eqMidDb: Float = 0f,
    var eqHighDb: Float = 0f,
    var compAmount: Float = 0f,
    var reverbMix: Float = 0f,
    var delayMix: Float = 0f,
    var delayTimeMs: Float = 260f
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("eqLowDb", eqLowDb.toDouble())
        put("eqMidDb", eqMidDb.toDouble())
        put("eqHighDb", eqHighDb.toDouble())
        put("compAmount", compAmount.toDouble())
        put("reverbMix", reverbMix.toDouble())
        put("delayMix", delayMix.toDouble())
        put("delayTimeMs", delayTimeMs.toDouble())
    }

    fun hasActiveFx(): Boolean =
        kotlin.math.abs(eqLowDb) > 0.25f ||
        kotlin.math.abs(eqMidDb) > 0.25f ||
        kotlin.math.abs(eqHighDb) > 0.25f ||
        compAmount > 0.02f ||
        reverbMix > 0.02f ||
        delayMix > 0.02f

    fun reset() {
        eqLowDb = 0f
        eqMidDb = 0f
        eqHighDb = 0f
        compAmount = 0f
        reverbMix = 0f
        delayMix = 0f
        delayTimeMs = 260f
    }

    fun loadFromJson(o: JSONObject?) {
        if (o == null) return
        eqLowDb = o.optDouble("eqLowDb", 0.0).toFloat()
        eqMidDb = o.optDouble("eqMidDb", 0.0).toFloat()
        eqHighDb = o.optDouble("eqHighDb", 0.0).toFloat()
        compAmount = o.optDouble("compAmount", 0.0).toFloat()
        reverbMix = o.optDouble("reverbMix", 0.0).toFloat()
        delayMix = o.optDouble("delayMix", 0.0).toFloat()
        delayTimeMs = o.optDouble("delayTimeMs", 260.0).toFloat()
    }
}

data class KocretKitPiece(
    val pieceId: String,
    var name: String,
    var wavKey: String = "",
    var color: Int = Color.rgb(64, 168, 242),
    var volume: Float = 0.90f,
    var pan: Float = 0f,
    var muted: Boolean = false,
    var chokeGroup: Int = 0,
    var midiNote: Int = 36,
    var midiChannel: Int = 0, // 0 = Any channel, 1..16 = exact channel
    var isCustom: Boolean = false,
    var customPath: String? = null,
    var synthType: String? = null,
    var pcmData: FloatArray? = null
)

class KocretPattern(
    var patKey: String,
    var steps: Int = 16
) {
    val lanes: MutableMap<String, IntArray> = LinkedHashMap()
    val offsets: MutableMap<String, FloatArray> = LinkedHashMap() // -0.48..+0.48 step fraction

    fun ensureLane(pieceId: String): IntArray {
        val cur = lanes[pieceId]
        if (cur != null && cur.size == steps) return cur
        val next = IntArray(steps)
        if (cur != null) {
            for (i in 0 until minOf(cur.size, steps)) next[i] = cur[i]
        }
        lanes[pieceId] = next
        return next
    }

    fun ensureOffsets(pieceId: String): FloatArray {
        val cur = offsets[pieceId]
        if (cur != null && cur.size == steps) return cur
        val next = FloatArray(steps)
        if (cur != null) {
            for (i in 0 until minOf(cur.size, steps)) next[i] = cur[i]
        }
        offsets[pieceId] = next
        return next
    }

    fun deepCopy(): KocretPattern {
        val cp = KocretPattern(patKey, steps)
        for ((k, v) in lanes) cp.lanes[k] = v.copyOf()
        for ((k, v) in offsets) cp.offsets[k] = v.copyOf()
        return cp
    }

    fun toJson(): JSONObject {
        val lanesObj = JSONObject()
        for ((k, arr) in lanes) {
            val ja = JSONArray()
            for (v in arr) ja.put(v)
            lanesObj.put(k, ja)
        }
        val offObj = JSONObject()
        for ((k, arr) in offsets) {
            val ja = JSONArray()
            for (v in arr) ja.put(v.toDouble())
            offObj.put(k, ja)
        }
        return JSONObject().apply {
            put("patKey", patKey)
            put("steps", steps)
            put("lanes", lanesObj)
            put("offsets", offObj)
        }
    }

    companion object {
        fun fromJson(patKey: String, obj: JSONObject): KocretPattern {
            val rawSteps = obj.optInt("steps", 16)
            val steps = when (rawSteps) {
                32 -> 32
                64 -> 64
                else -> 16
            }
            val pat = KocretPattern(patKey, steps)
            val lanesObj = obj.optJSONObject("lanes")
            if (lanesObj != null) {
                val it = lanesObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val ja = lanesObj.optJSONArray(k) ?: continue
                    val arr = IntArray(steps)
                    for (i in 0 until minOf(steps, ja.length())) arr[i] = ja.optInt(i, 0)
                    pat.lanes[k] = arr
                }
            }
            val offObj = obj.optJSONObject("offsets")
            if (offObj != null) {
                val it = offObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val ja = offObj.optJSONArray(k) ?: continue
                    val arr = FloatArray(steps)
                    for (i in 0 until minOf(steps, ja.length())) {
                        arr[i] = ja.optDouble(i, 0.0).toFloat().coerceIn(-0.48f, 0.48f)
                    }
                    pat.offsets[k] = arr
                }
            }
            return pat
        }
    }
}

data class KocretClip(
    val clipId: String = UUID.randomUUID().toString(),
    var name: String = "Clip",
    var startOffsetSec: Double = 0.0,
    var trimStartSec: Double = 0.0,
    var clipDurationSec: Double = 0.0
)

class KocretTrack(
    val trackId: String = UUID.randomUUID().toString(),
    var name: String = "Track",
    var filePath: String? = null,
    var color: Int = Color.rgb(64, 165, 255)
) {
    var volume: Float = 0.85f
    var pan: Float = 0f
    var muted: Boolean = false
    var solo: Boolean = false
    var recordArmed: Boolean = false
    var warpEnabled: Boolean = false
    var origBpm: Double = 120.0
    var pitchSemitones: Float = 0f
    var durationSec: Double = 0.0
    var sampleRate: Int = 44100
    var pcmStereo: FloatArray? = null // interleaved L,R stereo
    var peaks: FloatArray = FloatArray(0)
    val clips: MutableList<KocretClip> = ArrayList()
    val fx: KocretFX = KocretFX()
    // Transient real-time DSP filter states (audio thread only)
    var dspLowL: Float = 0f
    var dspLowR: Float = 0f
    var dspMidL: Float = 0f
    var dspMidR: Float = 0f
    var dspCompEnv: Float = 0f
}

data class KocretSection(
    var name: String,
    var startSec: Double,
    var repeatCount: Int = 1, // 0 = infinity, 1+ = times
    var isCueOnly: Boolean = false,
    var color: Int = Color.rgb(52, 211, 153)
)

class KocretSong(
    var title: String = "Lagu 1",
    var artist: String = "Live Band",
    var keyName: String = "G",
    var bpm: Double = 120.0,
    var meter: Int = 4,
    var beat1Sec: Double = 0.0,
    var durationSec: Double = 240.0,
    var transposeSemitones: Int = 0
) {
    var lyricsText: String =
        "[Intro]\nG   D   Em   C\n\n[Verse 1]\nG            D\nTulis lirik & chord lagu di sini\nEm           C\nSiap manggung live bareng Kocret Sequencer\n\n[Chorus]\nC            G\nBagian reff lagu\nD            G\nMasuk Groove & Fill 1–4!"

    val sections: MutableList<KocretSection> = mutableListOf(
        KocretSection("Verse 1", 28.0, 1, false, Color.rgb(34, 197, 94)),
        KocretSection("Chorus", 56.0, 1, false, Color.rgb(245, 158, 11)),
        KocretSection("Verse 2", 84.0, 1, false, Color.rgb(168, 85, 247)),
        KocretSection("Bridge", 112.0, 1, false, Color.rgb(236, 72, 153)),
        KocretSection("Outro", 140.0, 1, false, Color.rgb(56, 189, 248))
    )

    val tracks: MutableList<KocretTrack> = ArrayList()
}

object KocretPalette {
    val sectionColors = intArrayOf(
        Color.rgb(34, 197, 94),
        Color.rgb(245, 158, 11),
        Color.rgb(168, 85, 247),
        Color.rgb(236, 72, 153),
        Color.rgb(56, 189, 248),
        Color.rgb(239, 68, 68),
        Color.rgb(20, 184, 166)
    )

    val grooveKeys = listOf(
        "intro", "varA", "varB", "varC", "varD",
        "fill1", "fill2", "fill3", "fill4", "break", "ending"
    )

    val grooveTitles = listOf(
        "INTRO", "VAR A", "VAR B", "VAR C", "VAR D",
        "FILL 1", "FILL 2", "FILL 3", "FILL 4", "BREAK", "ENDING"
    )

    val grooveShortTitles = listOf(
        "Intro", "Var A", "Var B", "Var C", "Var D",
        "Fill 1", "Fill 2", "Fill 3", "Fill 4", "Break", "Ending"
    )

    fun isFillKey(key: String): Boolean =
        key == "fill1" || key == "fill2" || key == "fill3" || key == "fill4" || key == "break"
}

object KocretChordTransposer {
    private val sharps = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    private val noteMap = mapOf(
        "C" to 0, "B#" to 0,
        "C#" to 1, "Db" to 1,
        "D" to 2,
        "D#" to 3, "Eb" to 3,
        "E" to 4, "Fb" to 4,
        "F" to 5, "E#" to 5,
        "F#" to 6, "Gb" to 6,
        "G" to 7,
        "G#" to 8, "Ab" to 8,
        "A" to 9,
        "A#" to 10, "Bb" to 10,
        "B" to 11, "Cb" to 11
    )

    private val chordRegex = Regex("""(?<![A-Za-z0-9#])([A-G][#b]?)(m|maj|min|dim|aug|sus|add)?([0-9]{0,2})(/[A-G][#b]?)?(?![A-Za-z0-9#])""")

    fun transposeNote(root: String, steps: Int): String {
        val idx = noteMap[root] ?: return root
        val n = ((idx + steps) % 12 + 12) % 12
        return sharps[n]
    }

    fun transposeLyrics(text: String, steps: Int): String {
        if (steps == 0) return text
        return text.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("[")) {
                line
            } else {
                val tokens = trimmed.split(Regex("\\s+"))
                val chordHits = tokens.count { chordRegex.matches(it) }
                if (chordHits > 0 && chordHits * 2 >= tokens.size) {
                    chordRegex.replace(line) { m ->
                        val root = transposeNote(m.groupValues[1], steps)
                        val qual = m.groupValues[2]
                        val ext = m.groupValues[3]
                        val bassRaw = m.groupValues[4]
                        val bass = if (bassRaw.startsWith("/")) "/" + transposeNote(bassRaw.substring(1), steps) else ""
                        "$root$qual$ext$bass"
                    }
                } else {
                    line
                }
            }
        }
    }
}
