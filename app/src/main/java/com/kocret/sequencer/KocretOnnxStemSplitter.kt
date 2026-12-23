package com.kocret.sequencer

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Kocret Sequencer — Offline AI Stem Splitter (ONNX Runtime On-Demand + RAM Guard)
 *
 * Studio-grade MDX-Net neural source separation using Microsoft ONNX Runtime (`onnxruntime-android`).
 * - Zero APK bloat: models are downloaded on-demand (or imported locally from .onnx files) into app storage.
 * - RAM Guard: checks device total RAM via ActivityManager.MemoryInfo (recommended >= 6 GB RAM)
 *   so 3 GB / 4 GB phones stay fast and crash-free while 6 GB+ phones get clean, zero-bleed offline splits.
 * - Exact Mixed-Radix FFT (factors 2, 3, 5) supports n_fft = 4096, 6144, 7680, 8192 natively.
 */
object KocretOnnxStemSplitter {

    data class RamInfo(
        val totalGb: Float,
        val availGb: Float,
        val isRecommended: Boolean
    )

    data class ModelSpec(
        val id: String,
        val displayName: String,
        val fileName: String,
        val url: String,
        val approxMb: Int,
        val nFft: Int,
        val hopLength: Int,
        val compensation: Float,
        val stemLabel: String,
        val stemColor: Int
    )

    data class SplitStemResult(
        val name: String,
        val pcmStereo: FloatArray,
        val wavFile: File,
        val color: Int
    )

    // Official public UVR MDX-Net ONNX models (studio-grade, zero-bleed neural separation)
    val MODEL_VOCALS = ModelSpec(
        id = "vocals",
        displayName = "Vocals HQ (UVR-MDX-NET Voc FT)",
        fileName = "UVR-MDX-NET-Voc_FT.onnx",
        url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR-MDX-NET-Voc_FT.onnx",
        approxMb = 66,
        nFft = 6144,
        hopLength = 1024,
        compensation = 1.021f,
        stemLabel = "Vocals",
        stemColor = Color.rgb(244, 114, 182)
    )

    val MODEL_DRUMS = ModelSpec(
        id = "drums",
        displayName = "Drums HQ (KuieLab MDX-Net)",
        fileName = "kuielab_a_drums.onnx",
        url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/kuielab_a_drums.onnx",
        approxMb = 29,
        nFft = 7680,
        hopLength = 1024,
        compensation = 1.020f,
        stemLabel = "Drums",
        stemColor = Color.rgb(245, 158, 11)
    )

    val MODEL_BASS = ModelSpec(
        id = "bass",
        displayName = "Bass HQ (KuieLab MDX-Net)",
        fileName = "kuielab_a_bass.onnx",
        url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/kuielab_a_bass.onnx",
        approxMb = 29,
        nFft = 7680,
        hopLength = 1024,
        compensation = 1.020f,
        stemLabel = "Bass",
        stemColor = Color.rgb(56, 189, 248)
    )

    val ALL_MODELS = listOf(MODEL_VOCALS, MODEL_DRUMS, MODEL_BASS)

    fun checkRam(context: Context): RamInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalGb = mi.totalMem.toFloat() / (1024f * 1024f * 1024f)
        val availGb = mi.availMem.toFloat() / (1024f * 1024f * 1024f)
        // 6 GB devices typically report ~5.3–5.8 GB usable totalMem in Android
        return RamInfo(totalGb = totalGb, availGb = availGb, isRecommended = totalGb >= 5.2f)
    }

    fun modelsDir(context: Context): File = File(context.filesDir, "ai_models").apply { mkdirs() }
    fun stemsDir(context: Context): File = File(context.filesDir, "stems").apply { mkdirs() }

    fun getModelFile(context: Context, spec: ModelSpec): File = File(modelsDir(context), spec.fileName)

    fun isModelReady(context: Context, spec: ModelSpec): Boolean {
        val f = getModelFile(context, spec)
        return f.exists() && f.length() > 5_000_000L
    }

    fun downloadedModelsSummary(context: Context): String {
        val ready = ALL_MODELS.filter { isModelReady(context, it) }
        if (ready.isEmpty()) return "Belum ada model ONNX terunduh (APK tetap ringan)."
        val totalMb = ready.sumOf { getModelFile(context, it).length() } / (1024L * 1024L)
        val names = ready.joinToString(", ") { it.stemLabel }
        return "Model siap offline: $names ($totalMb MB)"
    }

    fun clearDownloadedModels(context: Context): Int {
        var count = 0
        modelsDir(context).listFiles()?.forEach {
            if (it.isFile && it.delete()) count++
        }
        return count
    }

    fun importLocalModel(context: Context, uri: Uri, spec: ModelSpec): Boolean {
        val target = getModelFile(context, spec)
        val tmp = File(modelsDir(context), "${spec.fileName}.tmp")
        return try {
            context.contentResolver.openInputStream(uri)?.use { inp ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val r = inp.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                    }
                }
            } ?: return false
            if (tmp.length() < 1_000_000L) {
                tmp.delete()
                return false
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (_: Throwable) {
            tmp.delete()
            false
        }
    }

    fun downloadModel(
        context: Context,
        spec: ModelSpec,
        cancelFlag: AtomicBoolean,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        if (isModelReady(context, spec)) {
            onProgress(100, "${spec.stemLabel} sudah siap.")
            return true
        }
        val target = getModelFile(context, spec)
        val tmp = File(modelsDir(context), "${spec.fileName}.tmp")
        var conn: HttpURLConnection? = null
        return try {
            var currentUrl = spec.url
            var redirects = 0
            while (redirects < 6) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "KocretSequencer-Android/1.0")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    currentUrl = loc
                    redirects++
                } else {
                    break
                }
            }
            val activeConn = conn ?: return false
            if (activeConn.responseCode !in 200..299) {
                activeConn.disconnect()
                return false
            }
            val totalBytes = activeConn.contentLengthLong.coerceAtLeast(spec.approxMb * 1024L * 1024L)
            activeConn.inputStream.use { inp ->
                BufferedOutputStream(FileOutputStream(tmp), 65536).use { out ->
                    val buf = ByteArray(32768)
                    var downloaded = 0L
                    var lastPct = -1
                    while (true) {
                        if (cancelFlag.get()) {
                            tmp.delete()
                            return false
                        }
                        val r = inp.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                        downloaded += r
                        val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                        if (pct != lastPct) {
                            lastPct = pct
                            val mbDone = downloaded / (1024 * 1024)
                            val mbTot = totalBytes / (1024 * 1024)
                            onProgress(pct, "Mengunduh ${spec.displayName}: ${mbDone}/${mbTot} MB ($pct%)")
                        }
                    }
                }
            }
            if (tmp.length() < 5_000_000L) {
                tmp.delete()
                return false
            }
            if (target.exists()) target.delete()
            val ok = tmp.renameTo(target)
            if (ok) onProgress(100, "${spec.stemLabel} selesai diunduh.")
            ok
        } catch (_: Throwable) {
            tmp.delete()
            false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Runs 2-Stem (Vocals + Instrumental) or 4-Stem (Vocals + Drums + Bass + Other)
     * offline neural separation using ONNX Runtime, loading only 1 model into RAM at a time.
     */
    fun splitAudioOffline(
        context: Context,
        baseName: String,
        mixStereo: FloatArray,
        fourStem: Boolean,
        cancelFlag: AtomicBoolean,
        onProgress: (Int, String) -> Unit
    ): List<SplitStemResult> {
        val requiredModels = if (fourStem) listOf(MODEL_VOCALS, MODEL_DRUMS, MODEL_BASS) else listOf(MODEL_VOCALS)
        val totalPasses = requiredModels.size
        val results = ArrayList<SplitStemResult>()
        val extractedPcms = ArrayList<FloatArray>()
        val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24).ifBlank { "Track" }

        for ((passIdx, spec) in requiredModels.withIndex()) {
            if (cancelFlag.get()) return emptyList()
            val modelFile = getModelFile(context, spec)
            if (!modelFile.exists()) {
                throw IllegalStateException("Model ${spec.fileName} belum terunduh.")
            }
            val basePct = (passIdx * 90) / totalPasses
            val spanPct = 90 / totalPasses
            onProgress(basePct, "Memuat model AI ${spec.stemLabel} (${passIdx + 1}/$totalPasses)...")

            val stemPcm = runSingleMdxModel(
                modelFile = modelFile,
                spec = spec,
                mixStereo = mixStereo,
                cancelFlag = cancelFlag
            ) { localPct ->
                val overall = (basePct + (localPct * spanPct) / 100).coerceIn(0, 95)
                onProgress(overall, "Memisahkan ${spec.stemLabel} (${passIdx + 1}/$totalPasses): $localPct%")
            }
            if (cancelFlag.get()) return emptyList()

            val wavFile = File(stemsDir(context), "${safeBase}_${spec.stemLabel}.wav")
            writeStereoWav16(wavFile, stemPcm, KocretAudioEngine.SAMPLE_RATE)
            extractedPcms.add(stemPcm)
            results.add(SplitStemResult(
                name = "${baseName.take(12)} - ${spec.stemLabel}",
                pcmStereo = stemPcm,
                wavFile = wavFile,
                color = spec.stemColor
            ))
            System.gc()
        }

        if (cancelFlag.get()) return emptyList()

        // Phase-exact residual stem: Instrumental (for 2-stem) or Other (for 4-stem)
        val residualLabel = if (fourStem) "Other" else "Instrumental"
        val residualColor = if (fourStem) Color.rgb(52, 211, 153) else Color.rgb(168, 85, 247)
        onProgress(96, "Menyusun stem $residualLabel (phase-exact)...")
        val residual = FloatArray(mixStereo.size)
        for (i in mixStereo.indices) {
            var sum = 0f
            for (p in extractedPcms) sum += p[i]
            residual[i] = (mixStereo[i] - sum).coerceIn(-1f, 1f)
        }
        val resWav = File(stemsDir(context), "${safeBase}_${residualLabel}.wav")
        writeStereoWav16(resWav, residual, KocretAudioEngine.SAMPLE_RATE)
        results.add(SplitStemResult(
            name = "${baseName.take(12)} - $residualLabel",
            pcmStereo = residual,
            wavFile = resWav,
            color = residualColor
        ))
        onProgress(100, "Split offline selesai (${results.size} stem)!")
        return results
    }

    private fun runSingleMdxModel(
        modelFile: File,
        spec: ModelSpec,
        mixStereo: FloatArray,
        cancelFlag: AtomicBoolean,
        onChunkProgress: (Int) -> Unit
    ): FloatArray {
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            val threads = max(1, min(4, Runtime.getRuntime().availableProcessors() / 2))
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        }
        val session = env.createSession(modelFile.absolutePath, opts)
        try {
            val inputName = session.inputNames.first()
            val inputInfo = session.inputInfo[inputName]?.info as? TensorInfo
            val shape = inputInfo?.shape ?: longArrayOf(1, 4, 3072, 256)
            val dimF = if (shape.size >= 4 && shape[2] > 0) shape[2].toInt() else 3072
            val dimT = if (shape.size >= 4 && shape[3] > 0) shape[3].toInt() else 256
            val nFft = spec.nFft
            val hop = spec.hopLength
            val nBinsFull = nFft / 2 + 1
            val useF = min(dimF, nBinsFull)

            val numFrames = mixStereo.size / 2
            val pad = nFft / 2
            val paddedLen = numFrames + pad * 2
            val padL = FloatArray(paddedLen)
            val padR = FloatArray(paddedLen)
            for (i in 0 until numFrames) {
                padL[pad + i] = mixStereo[i * 2]
                padR[pad + i] = mixStereo[i * 2 + 1]
            }

            val totalSpecFrames = max(1, (paddedLen - nFft) / hop + 1)
            val window = FloatArray(nFft) { n ->
                (0.5 * (1.0 - cos(2.0 * PI * n / nFft))).toFloat()
            }
            val fftEngine = MixedRadixFft(nFft)

            // Precompute STFT frames for Left & Right channels? No — stream per chunk to save RAM!
            val outPadL = FloatArray(paddedLen)
            val outPadR = FloatArray(paddedLen)
            val outWeight = FloatArray(paddedLen)

            val strideFrames = max(1, dimT / 2)
            val chunkStarts = ArrayList<Int>()
            var st = 0
            while (st < totalSpecFrames) {
                chunkStarts.add(st)
                if (st + dimT >= totalSpecFrames) break
                st += strideFrames
            }
            if (chunkStarts.isEmpty()) chunkStarts.add(0)

            val tensorBuf = FloatArray(4 * dimF * dimT)
            val frameRe = FloatArray(nFft)
            val frameIm = FloatArray(nFft)
            val chunkOutL = FloatArray((dimT - 1) * hop + nFft)
            val chunkOutR = FloatArray((dimT - 1) * hop + nFft)
            val chunkWinSum = FloatArray((dimT - 1) * hop + nFft)
            val chunkSamples = (dimT - 1) * hop + nFft

            for ((cIdx, startFrame) in chunkStarts.withIndex()) {
                if (cancelFlag.get()) return FloatArray(mixStereo.size)
                tensorBuf.fill(0f)

                // 1. Forward STFT for this [dimT] chunk -> fill [1, 4, dimF, dimT]
                for (t in 0 until dimT) {
                    val fIdx = startFrame + t
                    val sampleStart = fIdx * hop
                    if (sampleStart + nFft <= paddedLen) {
                        // Left channel FFT
                        for (n in 0 until nFft) {
                            frameRe[n] = padL[sampleStart + n] * window[n]
                            frameIm[n] = 0f
                        }
                        fftEngine.fft(frameRe, frameIm, false)
                        for (f in 0 until useF) {
                            val idx0 = (0 * dimF + f) * dimT + t
                            val idx1 = (1 * dimF + f) * dimT + t
                            tensorBuf[idx0] = frameRe[f]
                            tensorBuf[idx1] = frameIm[f]
                        }
                        // Right channel FFT
                        for (n in 0 until nFft) {
                            frameRe[n] = padR[sampleStart + n] * window[n]
                            frameIm[n] = 0f
                        }
                        fftEngine.fft(frameRe, frameIm, false)
                        for (f in 0 until useF) {
                            val idx2 = (2 * dimF + f) * dimT + t
                            val idx3 = (3 * dimF + f) * dimT + t
                            tensorBuf[idx2] = frameRe[f]
                            tensorBuf[idx3] = frameIm[f]
                        }
                    }
                }

                // 2. Run ONNX neural inference
                val tensorShape = longArrayOf(1L, 4L, dimF.toLong(), dimT.toLong())
                val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(tensorBuf), tensorShape)
                val outFlat: FloatArray
                try {
                    val res = session.run(mapOf(inputName to inputTensor))
                    try {
                        val outTensor = res[0] as OnnxTensor
                        val fb = outTensor.floatBuffer
                        outFlat = FloatArray(fb.remaining())
                        fb.get(outFlat)
                    } finally {
                        res.close()
                    }
                } finally {
                    inputTensor.close()
                }

                // 3. Inverse STFT for this chunk
                chunkOutL.fill(0f)
                chunkOutR.fill(0f)
                chunkWinSum.fill(0f)
                for (t in 0 until dimT) {
                    val dstStart = t * hop
                    // Left channel IFFT
                    frameRe.fill(0f)
                    frameIm.fill(0f)
                    for (f in 0 until useF) {
                        val re = outFlat[(0 * dimF + f) * dimT + t]
                        val im = outFlat[(1 * dimF + f) * dimT + t]
                        frameRe[f] = re
                        frameIm[f] = im
                        if (f > 0 && f < nFft / 2) {
                            frameRe[nFft - f] = re
                            frameIm[nFft - f] = -im
                        }
                    }
                    fftEngine.fft(frameRe, frameIm, true)
                    for (n in 0 until nFft) {
                        val w = window[n]
                        chunkOutL[dstStart + n] += frameRe[n] * w
                        chunkWinSum[dstStart + n] += w * w
                    }

                    // Right channel IFFT
                    frameRe.fill(0f)
                    frameIm.fill(0f)
                    for (f in 0 until useF) {
                        val re = outFlat[(2 * dimF + f) * dimT + t]
                        val im = outFlat[(3 * dimF + f) * dimT + t]
                        frameRe[f] = re
                        frameIm[f] = im
                        if (f > 0 && f < nFft / 2) {
                            frameRe[nFft - f] = re
                            frameIm[nFft - f] = -im
                        }
                    }
                    fftEngine.fft(frameRe, frameIm, true)
                    for (n in 0 until nFft) {
                        chunkOutR[dstStart + n] += frameRe[n] * window[n]
                    }
                }

                // 4. Overlap-add chunk into full output with raised-cosine crossfade
                val baseSample = startFrame * hop
                val isFirst = (cIdx == 0)
                val isLast = (cIdx == chunkStarts.lastIndex)
                for (n in 0 until chunkSamples) {
                    val dst = baseSample + n
                    if (dst >= paddedLen) break
                    val ws = chunkWinSum[n]
                    if (ws <= 1e-6f) continue
                    val sl = chunkOutL[n] / ws
                    val sr = chunkOutR[n] / ws
                    // Smooth triangular/hann chunk blend weight
                    val frac = n.toFloat() / max(1, chunkSamples - 1)
                    val blend = when {
                        isFirst && isLast -> 1f
                        isFirst -> if (frac > 0.5f) (1f - (frac - 0.5f) * 2f).coerceIn(0.01f, 1f) else 1f
                        isLast -> if (frac < 0.5f) (frac * 2f).coerceIn(0.01f, 1f) else 1f
                        else -> (1f - abs(frac - 0.5f) * 2f).coerceIn(0.01f, 1f)
                    }
                    outPadL[dst] += sl * blend
                    outPadR[dst] += sr * blend
                    outWeight[dst] += blend
                }

                onChunkProgress((((cIdx + 1) * 100) / chunkStarts.size).coerceIn(1, 99))
            }

            // Unpad & apply model compensation
            val comp = spec.compensation
            val outStereo = FloatArray(mixStereo.size)
            for (i in 0 until numFrames) {
                val w = outWeight[pad + i]
                if (w > 1e-6f) {
                    outStereo[i * 2] = ((outPadL[pad + i] / w) * comp).coerceIn(-1f, 1f)
                    outStereo[i * 2 + 1] = ((outPadR[pad + i] / w) * comp).coerceIn(-1f, 1f)
                }
            }
            onChunkProgress(100)
            return outStereo
        } finally {
            session.close()
            opts.close()
        }
    }

    private fun writeStereoWav16(file: File, stereo: FloatArray, sampleRate: Int) {
        val dataSize = stereo.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(2) // Stereo
        header.putInt(sampleRate)
        header.putInt(sampleRate * 4)
        header.putShort(4)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)

        BufferedOutputStream(FileOutputStream(file), 65536).use { out ->
            out.write(header.array())
            val buf = ByteArray(16384)
            var bPos = 0
            for (s in stereo) {
                val v = (s.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                buf[bPos++] = (v.toInt() and 0xFF).toByte()
                buf[bPos++] = ((v.toInt() shr 8) and 0xFF).toByte()
                if (bPos >= buf.size) {
                    out.write(buf, 0, bPos)
                    bPos = 0
                }
            }
            if (bPos > 0) out.write(buf, 0, bPos)
        }
    }

    /**
     * Exact Mixed-Radix Cooley-Tukey FFT supporting composite sizes 2^a * 3^b * 5^c
     * (handles 4096, 6144 = 3*2048, 7680 = 15*512, 8192 = 2^13 natively in O(N log N)).
     */
    private class MixedRadixFft(private val n: Int) {
        private val scratchRe = FloatArray(n)
        private val scratchIm = FloatArray(n)

        fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
            val sign = if (inverse) 1.0 else -1.0
            compute(re, im, 0, 1, n, sign)
            if (inverse) {
                val invN = 1f / n.toFloat()
                for (i in 0 until n) {
                    re[i] *= invN
                    im[i] *= invN
                }
            }
        }

        private fun compute(re: FloatArray, im: FloatArray, offset: Int, stride: Int, len: Int, sign: Double) {
            if (len <= 1) return
            // Fast path: pure power of 2 -> iterative radix-2
            if ((len and (len - 1)) == 0) {
                radix2(re, im, offset, stride, len, sign)
                return
            }
            val factor = when {
                len % 3 == 0 -> 3
                len % 5 == 0 -> 5
                len % 2 == 0 -> 2
                else -> len
            }
            val subLen = len / factor
            for (r in 0 until factor) {
                compute(re, im, offset + r * stride, stride * factor, subLen, sign)
            }

            // Combine sub-DFTs into scratch and copy back
            val twoPiOverLen = sign * 2.0 * PI / len.toDouble()
            for (k in 0 until subLen) {
                for (m in 0 until factor) {
                    val outIdx = k + m * subLen
                    var sumRe = 0.0
                    var sumIm = 0.0
                    for (r in 0 until factor) {
                        val srcIdx = offset + (r + k * factor) * stride
                        val angle = twoPiOverLen * r * outIdx
                        val wr = cos(angle)
                        val wi = sin(angle)
                        val xr = re[srcIdx].toDouble()
                        val xi = im[srcIdx].toDouble()
                        sumRe += xr * wr - xi * wi
                        sumIm += xr * wi + xi * wr
                    }
                    scratchRe[outIdx] = sumRe.toFloat()
                    scratchIm[outIdx] = sumIm.toFloat()
                }
            }
            for (i in 0 until len) {
                re[offset + i * stride] = scratchRe[i]
                im[offset + i * stride] = scratchIm[i]
            }
        }

        private fun radix2(re: FloatArray, im: FloatArray, offset: Int, stride: Int, len: Int, sign: Double) {
            // Bit-reversal copy into scratch if strided, or in-place
            for (i in 0 until len) {
                scratchRe[i] = re[offset + i * stride]
                scratchIm[i] = im[offset + i * stride]
            }
            var j = 0
            for (i in 1 until len) {
                var bit = len shr 1
                while ((j and bit) != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    val tr = scratchRe[i]; scratchRe[i] = scratchRe[j]; scratchRe[j] = tr
                    val ti = scratchIm[i]; scratchIm[i] = scratchIm[j]; scratchIm[j] = ti
                }
            }
            var step = 2
            while (step <= len) {
                val half = step shr 1
                val ang = sign * 2.0 * PI / step.toDouble()
                val wStepRe = cos(ang)
                val wStepIm = sin(ang)
                var start = 0
                while (start < len) {
                    var wr = 1.0
                    var wi = 0.0
                    for (k in 0 until half) {
                        val i1 = start + k
                        val i2 = i1 + half
                        val tr = wr * scratchRe[i2] - wi * scratchIm[i2]
                        val ti = wr * scratchIm[i2] + wi * scratchRe[i2]
                        scratchRe[i2] = (scratchRe[i1] - tr).toFloat()
                        scratchIm[i2] = (scratchIm[i1] - ti).toFloat()
                        scratchRe[i1] = (scratchRe[i1] + tr).toFloat()
                        scratchIm[i1] = (scratchIm[i1] + ti).toFloat()
                        val nextWr = wr * wStepRe - wi * wStepIm
                        wi = wr * wStepIm + wi * wStepRe
                        wr = nextWr
                    }
                    start += step
                }
                step = step shl 1
            }
            for (i in 0 until len) {
                re[offset + i * stride] = scratchRe[i]
                im[offset + i * stride] = scratchIm[i]
            }
        }
    }
}
