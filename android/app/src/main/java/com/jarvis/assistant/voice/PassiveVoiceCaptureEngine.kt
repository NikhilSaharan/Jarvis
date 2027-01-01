package com.jarvis.assistant.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.gson.JsonParser
import com.jarvis.assistant.debug.JarvisLogStore
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Passive, 100% Zero-AudioFocus continuous speech capture & speaker-verification engine.
 *
 * Key properties:
 * 1. NEVER calls AudioManager.requestAudioFocus() and NEVER launches Android SpeechRecognizer,
 *    so Hotstar, Instagram Reels, YouTube, and music keep playing cleanly without pauses or muting.
 * 2. Requires NO mandatory "Jarvis" wake word — uses adaptive Voice Activity Detection (VAD)
 *    with a 384ms pre-roll ring buffer to capture spoken commands naturally.
 * 3. Runs offline Vosk + SpeakerModel (128-dim x-vectors) ON-DEVICE before triggering Gemini,
 *    ignoring strangers and movie/Reel dialogue when Voice Lock is trained.
 */
class PassiveVoiceCaptureEngine(
    context: Context,
    private val onUtteranceReady: (CapturedUtterance) -> Unit,
    private val onStatusUpdate: (State, String) -> Unit,
    private val onInterruptRequested: (() -> Unit)? = null,
    private val onWakeWordWindowOpened: (() -> Unit)? = null
) {

    enum class State {
        INITIALIZING,
        DOWNLOADING,
        LISTENING,
        PAUSED,
        WAITING_NETWORK,
        WAITING_PERMISSION,
        STOPPED
    }

    data class CapturedUtterance(
        val wavBytes: ByteArray,
        val voskHint: String,
        val verification: VoiceprintManager.VerificationResult,
        val durationMs: Long,
        val isMediaPlaying: Boolean,
        val rawPcm: ByteArray = ByteArray(0),
        val isInActiveCall: Boolean = false
    )

    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHUNK_BYTES = 1024 // 32ms @ 16kHz PCM16 mono
        private const val PRE_ROLL_FRAMES = 10 // ~320ms pre-roll so starting consonants never clip
        private const val BYTES_PER_MS = 32 // 16000 * 2 / 1000

        /**
         * Computes voice-bandpass (4-tap FIR: 0.25 * (x[n] + x[n-1] - x[n-2] - x[n-3])) RMS.
         * Attenuates <150Hz fan/wind rumble (-28dB), >6kHz mic hiss, and broadband white noise (-6dB),
         * while preserving 1kHz-4.5kHz human speech formants & consonants.
         */
        private fun computeSpeechBandRms(pcmBytes: ByteArray, length: Int): Double {
            val count = length / 2
            if (count <= 3) return 0.0
            fun sampleAt(byteIdx: Int): Double =
                ((pcmBytes[byteIdx + 1].toInt() shl 8) or (pcmBytes[byteIdx].toInt() and 0xFF)).toShort().toDouble()
            var p1 = sampleAt(4)
            var p2 = sampleAt(2)
            var p3 = sampleAt(0)
            var sumSq = 0.0
            var idx = 6
            while (idx + 1 < length) {
                val sample = sampleAt(idx)
                val bp = 0.25 * (sample + p1 - p2 - p3)
                p3 = p2
                p2 = p1
                p1 = sample
                sumSq += bp * bp
                idx += 2
            }
            return kotlin.math.sqrt(sumSq / (count - 3).coerceAtLeast(1))
        }

        private const val ASR_DIR_NAME = "vosk-model-en-in"
        private const val ASR_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
        private const val ASR_MARKER = ".ready_en_in_0_4"

        private const val SPK_DIR_NAME = "vosk-model-spk"
        private const val SPK_URL = "https://alphacephei.com/vosk/models/vosk-model-spk-0.4.zip"
        private const val SPK_MARKER = ".ready_spk_0_4"

        private val sharedHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        fun areModelsDownloaded(context: Context): Boolean {
            val filesDir = context.applicationContext.filesDir
            val asrDir = File(filesDir, ASR_DIR_NAME)
            val spkDir = File(filesDir, SPK_DIR_NAME)
            return isAsrModelValid(asrDir) && isSpkModelValid(spkDir)
        }

        private fun isAsrModelValid(dir: File): Boolean {
            return dir.isDirectory &&
                File(dir, ASR_MARKER).exists() &&
                File(dir, "conf/model.conf").exists() &&
                File(dir, "am/final.mdl").exists()
        }

        private fun isSpkModelValid(dir: File): Boolean {
            return dir.isDirectory &&
                File(dir, SPK_MARKER).exists() &&
                File(dir, "final.ext.raw").exists()
        }

        fun ensureModelsDownloadedSync(
            context: Context,
            isCancelled: () -> Boolean,
            onProgress: (String) -> Unit,
            onActiveCallChange: (Call?) -> Unit = {}
        ): Pair<File, File>? {
            val appCtx = context.applicationContext
            // Clean up legacy en-us model directory from v1.3.1 if present to save phone storage
            try {
                val legacyDir = File(appCtx.filesDir, "vosk-model")
                if (legacyDir.exists()) legacyDir.deleteRecursively()
            } catch (_: Exception) {
            }

            val asrDir = File(appCtx.filesDir, ASR_DIR_NAME)
            if (!isAsrModelValid(asrDir)) {
                val ok = downloadAndInstallZip(
                    cacheDir = appCtx.cacheDir,
                    filesDir = appCtx.filesDir,
                    url = ASR_URL,
                    zipName = "vosk-en-in.zip",
                    targetDir = asrDir,
                    markerName = ASR_MARKER,
                    requiredFiles = listOf("conf/model.conf", "am/final.mdl"),
                    label = "Voice engine",
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                    onActiveCallChange = onActiveCallChange
                )
                if (!ok) return null
            }

            val spkDir = File(appCtx.filesDir, SPK_DIR_NAME)
            if (!isSpkModelValid(spkDir)) {
                val ok = downloadAndInstallZip(
                    cacheDir = appCtx.cacheDir,
                    filesDir = appCtx.filesDir,
                    url = SPK_URL,
                    zipName = "vosk-spk.zip",
                    targetDir = spkDir,
                    markerName = SPK_MARKER,
                    requiredFiles = listOf("final.ext.raw"),
                    label = "Voice Lock model",
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                    onActiveCallChange = onActiveCallChange
                )
                if (!ok) return null
            }

            return asrDir to spkDir
        }

        private fun downloadAndInstallZip(
            cacheDir: File,
            filesDir: File,
            url: String,
            zipName: String,
            targetDir: File,
            markerName: String,
            requiredFiles: List<String>,
            label: String,
            isCancelled: () -> Boolean,
            onProgress: (String) -> Unit,
            onActiveCallChange: (Call?) -> Unit
        ): Boolean {
            val zipFile = File(cacheDir, zipName)
            val stagingDir = File(filesDir, "${targetDir.name}-staging")
            return try {
                if (zipFile.exists()) zipFile.delete()
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                onProgress("$label download ho raha hai (0%)...")
                JarvisLogStore.log("VOICE_ENGINE", "Downloading $label: $url")

                val request = Request.Builder().url(url).build()
                val call = sharedHttpClient.newCall(request)
                onActiveCallChange(call)

                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("Empty body")
                    val total = body.contentLength()
                    var downloaded = 0L
                    var lastPct = -1

                    body.byteStream().use { input ->
                        FileOutputStream(zipFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (isCancelled()) throw IOException("Cancelled")
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (total > 0) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct && (pct % 15 == 0 || pct == 100)) {
                                        lastPct = pct
                                        onProgress("$label download ho raha hai ($pct%)...")
                                    }
                                }
                            }
                        }
                    }
                }
                onActiveCallChange(null)

                onProgress("$label extract ho raha hai...")
                unzipSafely(zipFile, stagingDir)

                val resolved = resolveExtractedRoot(stagingDir, requiredFiles)
                for (req in requiredFiles) {
                    if (!File(resolved, req).exists()) {
                        throw IOException("Missing extracted model file: $req")
                    }
                }

                if (targetDir.exists()) targetDir.deleteRecursively()
                if (!resolved.renameTo(targetDir)) {
                    resolved.copyRecursively(targetDir, overwrite = true)
                }
                File(targetDir, markerName).writeText("ready\n")
                JarvisLogStore.log("VOICE_ENGINE", "$label ready at ${targetDir.absolutePath}")
                true
            } catch (e: Exception) {
                JarvisLogStore.log("VOICE_ENGINE_WARN", "$label download error: ${e.message}")
                false
            } finally {
                onActiveCallChange(null)
                try {
                    if (zipFile.exists()) zipFile.delete()
                } catch (_: Exception) {
                }
                try {
                    if (stagingDir.exists()) stagingDir.deleteRecursively()
                } catch (_: Exception) {
                }
            }
        }

        private fun unzipSafely(zipFile: File, destDir: File) {
            val canonicalDest = destDir.canonicalPath
            ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val outFile = File(destDir, entry.name)
                    val outCanonical = outFile.canonicalPath
                    if (!outCanonical.startsWith(canonicalDest + File.separator) && outCanonical != canonicalDest) {
                        throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val len = zis.read(buf)
                                if (len <= 0) break
                                fos.write(buf, 0, len)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }

        private fun resolveExtractedRoot(stagingDir: File, requiredFiles: List<String>): File {
            if (requiredFiles.all { File(stagingDir, it).exists() }) return stagingDir
            val subDirs = stagingDir.listFiles()?.filter { it.isDirectory }.orEmpty()
            if (subDirs.size == 1) return subDirs[0]
            return stagingDir
        }

        fun createPassiveAudioRecord(
            bufferSize: Int,
            preferredSource: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION
        ): AudioRecord? {
            val sources = linkedSetOf(
                preferredSource,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
            for (src in sources) {
                try {
                    val ar = AudioRecord(
                        src,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize
                    )
                    if (ar.state == AudioRecord.STATE_INITIALIZED) return ar
                    ar.release()
                } catch (_: Exception) {
                }
            }
            return null
        }

        /**
         * Runs a ~10 second ambient noise calibration (M2) and persists personalized VAD floors.
         */
        fun calibrateAmbientFloor(
            context: Context,
            durationMs: Long = 10_000L,
            isCancelled: () -> Boolean = { false },
            onProgress: (progressPct: Int) -> Unit = {}
        ): Result<Pair<Double, Double>> {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val route = MicAudioRouter.prepareRoute(appCtx, am)
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return Result.failure(IOException("AudioRecord buffer invalid."))
            val ar = createPassiveAudioRecord(maxOf(minBuf * 2, 8192), route.audioSource)
                ?: return Result.failure(IOException("Microphone busy hai, thodi der baad try karein."))
            MicAudioRouter.applyPreferredDevice(ar, route)

            val chunk = ByteArray(CHUNK_BYTES)
            val rmsSamples = mutableListOf<Double>()
            val bandSamples = mutableListOf<Double>()
            return try {
                ar.startRecording()
                val startMs = System.currentTimeMillis()
                while (!isCancelled()) {
                    val elapsed = System.currentTimeMillis() - startMs
                    if (elapsed >= durationMs) break
                    val read = ar.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        rmsSamples.add(VoiceprintManager.computePcmRms(chunk, read))
                        bandSamples.add(computeSpeechBandRms(chunk, read))
                    }
                    onProgress(((elapsed * 100L) / durationMs).toInt().coerceIn(0, 100))
                }
                if (isCancelled()) return Result.failure(IOException("Calibration cancelled"))
                val (ambient, band) = VoiceConfig.calibrateFromSamples(rmsSamples, bandSamples)
                VoiceConfig.saveCalibration(appCtx, ambient, band)
                JarvisLogStore.log("VOICE_CAL", "Calibrated ambient=${ambient.toInt()} band=${band.toInt()} route='${route.deviceLabel}'")
                Result.success(ambient to band)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                try {
                    if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) ar.stop()
                } catch (_: Exception) {
                }
                try { ar.release() } catch (_: Exception) {}
                MicAudioRouter.releaseRoute(am)
            }
        }

        fun parseVoskJson(jsonStr: String?): Triple<String, FloatArray?, Int> {
            if (jsonStr.isNullOrBlank()) return Triple("", null, 0)
            return try {
                val obj = JsonParser.parseString(jsonStr).asJsonObject
                val text = obj.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                val spkFrames = obj.get("spk_frames")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                val spkArr = obj.get("spk")?.takeIf { it.isJsonArray }?.asJsonArray
                val spkVec = if (spkArr != null && spkArr.size() > 0) {
                    FloatArray(spkArr.size()) { i -> spkArr.get(i).asFloat }
                } else null
                Triple(text, spkVec, spkFrames)
            } catch (_: Exception) {
                Triple("", null, 0)
            }
        }

        class SpkAccumulator {
            private var sumVec: DoubleArray? = null
            private var totalFrames = 0
            private val texts = mutableListOf<String>()

            fun consume(jsonStr: String?) {
                val (text, spkVec, frames) = parseVoskJson(jsonStr)
                if (text.isNotBlank()) texts.add(text)
                if (spkVec != null && spkVec.isNotEmpty() && frames > 0) {
                    val acc = sumVec ?: DoubleArray(spkVec.size).also { sumVec = it }
                    if (acc.size == spkVec.size) {
                        val w = frames.toDouble()
                        for (i in spkVec.indices) {
                            acc[i] += spkVec[i] * w
                        }
                        totalFrames += frames
                    }
                }
            }

            fun hasFrames(): Int = totalFrames

            fun build(): Triple<String, FloatArray?, Int> {
                val joinedText = texts.joinToString(" ").trim()
                val acc = sumVec
                if (acc == null || totalFrames <= 0) return Triple(joinedText, null, 0)
                val out = FloatArray(acc.size) { i -> (acc[i] / totalFrames.toDouble()).toFloat() }
                return Triple(joinedText, out, totalFrames)
            }
        }

        private fun feedRecognizerChunk(
            recognizer: Recognizer,
            bytes: ByteArray,
            len: Int,
            accumulator: SpkAccumulator
        ): Boolean {
            val hitEndpoint = recognizer.acceptWaveForm(bytes, len)
            if (hitEndpoint) {
                accumulator.consume(recognizer.result)
            }
            return hitEndpoint
        }

        /**
         * Collapses long silent pauses (>96ms) inside an utterance so Vosk doesn't fragment
         * a multi-pause sentence into <50-frame pieces when computing the final x-vector.
         */
        private fun extractDenseSpkFallback(
            recognizer: Recognizer,
            rawPcm: ByteArray,
            noiseFloorHint: Double
        ): Triple<String, FloatArray?, Int> {
            return try {
                recognizer.reset()
                val acc = SpkAccumulator()
                val gateThr = (noiseFloorHint * 1.18).coerceIn(190.0, 420.0)
                var pos = 0
                var quietRun = 0
                val step = CHUNK_BYTES
                var fedAny = false
                while (pos + step <= rawPcm.size) {
                    val slice = rawPcm.copyOfRange(pos, pos + step)
                    val rms = VoiceprintManager.computePcmRms(slice, step)
                    if (rms >= gateThr) {
                        quietRun = 0
                        feedRecognizerChunk(recognizer, slice, step, acc)
                        fedAny = true
                    } else if (quietRun < 2) { // preserve max 64ms pause cushion for phoneme transitions
                        quietRun++
                        feedRecognizerChunk(recognizer, slice, step, acc)
                        fedAny = true
                    }
                    pos += step
                }
                if (pos < rawPcm.size) {
                    val rem = rawPcm.copyOfRange(pos, rawPcm.size)
                    feedRecognizerChunk(recognizer, rem, rem.size, acc)
                    fedAny = true
                }
                if (fedAny) {
                    acc.consume(recognizer.finalResult)
                }
                recognizer.reset()
                acc.build()
            } catch (_: Exception) {
                Triple("", null, 0)
            }
        }

        data class EnrollmentRecording(
            val sample: VoiceprintManager.EnrollmentSample,
            val wavBytes: ByteArray,
            val voskText: String
        )

        /**
         * Records one natural enrollment phrase (~1s..7s) from the device mic and extracts
         * its 128-dim Vosk speaker x-vector, pitch (F0), WAV audio, and phonetic hint.
         */
        fun recordEnrollmentPhrase(
            context: Context,
            isCancelled: () -> Boolean,
            finishRequested: () -> Boolean = { false },
            onProgress: (status: String, levelPct: Int, startedSpeech: Boolean) -> Unit,
            minSpkFrames: Int = 55,
            minSpokenMs: Long = 1800L
        ): Result<EnrollmentRecording> {
            val appCtx = context.applicationContext
            val dirs = ensureModelsDownloadedSync(
                context = appCtx,
                isCancelled = isCancelled,
                onProgress = { msg -> onProgress(msg, 0, false) }
            ) ?: return Result.failure(IOException("Offline voice models download nahi ho sake (internet check karein)."))

            val (asrDir, spkDir) = dirs
            var model: Model? = null
            var spkModel: SpeakerModel? = null
            var recognizer: Recognizer? = null
            var audioRecord: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null

            return try {
                onProgress("Engine ready ho raha hai...", 0, false)
                model = Model(asrDir.absolutePath)
                spkModel = SpeakerModel(spkDir.absolutePath)
                recognizer = Recognizer(model, SAMPLE_RATE.toFloat()).apply {
                    setSpeakerModel(spkModel)
                }

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val audioBufSize = maxOf(minBuf * 2, 8192)
                var retryAttempt = 0
                while (audioRecord == null && retryAttempt < 4 && !isCancelled()) {
                    audioRecord = createPassiveAudioRecord(audioBufSize)
                    if (audioRecord == null) {
                        retryAttempt++
                        try { Thread.sleep(160L) } catch (_: InterruptedException) {}
                    }
                }
                val activeRecord = audioRecord ?: return Result.failure(
                    IOException("Microphone busy hai, thodi der baad try karein.")
                )

                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(activeRecord.audioSessionId)?.apply { enabled = true }
                    }
                } catch (_: Exception) {
                }

                val chunk = ByteArray(CHUNK_BYTES)
                val preRoll = ArrayDeque<ByteArray>()
                val pcmOut = ByteArrayOutputStream()
                val spkAccumulator = SpkAccumulator()
                var startedSpeech = false
                var speechStartMs = 0L
                var lastVoiceMs = 0L
                val loopStartMs = System.currentTimeMillis()
                var noiseFloor = 260.0
                var onsetCount = 0

                activeRecord.startRecording()
                onProgress("Ab bolein (2-4 second)...", 0, false)

                while (!isCancelled()) {
                    val now = System.currentTimeMillis()
                    if (!startedSpeech && (now - loopStartMs) > 10_000L) {
                        return Result.failure(IOException("Koi aawaz nahi sunai di — kripya mic ke paas bolein."))
                    }
                    if (startedSpeech && ((now - speechStartMs) > 7500L || (finishRequested() && (now - speechStartMs) >= 900L))) {
                        break
                    }

                    val read = activeRecord.read(chunk, 0, chunk.size)
                    if (read <= 0) break

                    val rms = VoiceprintManager.computePcmRms(chunk, read)
                    val levelPct = ((rms / 3200.0) * 100.0).toInt().coerceIn(0, 100)

                    if (!startedSpeech) {
                        noiseFloor = (noiseFloor * 0.94 + rms * 0.06).coerceIn(140.0, 540.0)
                        val onsetThr = maxOf(380.0, noiseFloor * 1.85)
                        preRoll.addLast(chunk.copyOf(read))
                        while (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()

                        if (rms >= onsetThr) {
                            onsetCount++
                            if (onsetCount >= 3) {
                                startedSpeech = true
                                speechStartMs = now
                                lastVoiceMs = now
                                for (pf in preRoll) {
                                    pcmOut.write(pf)
                                    feedRecognizerChunk(recognizer, pf, pf.size, spkAccumulator)
                                }
                                preRoll.clear()
                                onProgress("Sun raha hoon...", levelPct, true)
                            }
                        } else {
                            onsetCount = 0
                            onProgress("Ab bolein...", levelPct, false)
                        }
                    } else {
                        pcmOut.write(chunk, 0, read)
                        feedRecognizerChunk(recognizer, chunk, read, spkAccumulator)
                        val offsetThr = maxOf(220.0, minOf(noiseFloor * 1.25, 420.0))
                        if (rms >= offsetThr) {
                            lastVoiceMs = now
                        }
                        val secStr = "%.1f".format((now - speechStartMs) / 1000.0)
                        onProgress("Recording (${secStr}s)...", levelPct, true)
                        val spokenSoFar = now - speechStartMs
                        if (spokenSoFar >= minSpokenMs && (now - lastVoiceMs) >= 1350L) {
                            break
                        }
                    }
                }

                if (isCancelled()) return Result.failure(IOException("Cancelled"))

                spkAccumulator.consume(recognizer.finalResult)
                var (voskText, spkVec, spkFrames) = spkAccumulator.build()
                val rawPcm = pcmOut.toByteArray()
                val cleanPcm = VoiceprintManager.trimTrailingSilencePcm(rawPcm)
                val acFeatures = VoiceprintManager.extractAcousticFeatures(cleanPcm)

                if ((spkVec == null || spkVec.isEmpty() || spkFrames < minSpkFrames) && acFeatures.voicedFrames < 14) {
                    val (denseText, denseVec, denseFrames) = extractDenseSpkFallback(recognizer, rawPcm, noiseFloor)
                    if (denseVec != null && denseVec.isNotEmpty() && denseFrames > spkFrames) {
                        spkVec = denseVec
                        spkFrames = denseFrames
                        if (voskText.isBlank()) voskText = denseText
                    }
                }

                val hasUsableAcoustic = acFeatures.voicedFrames >= 14 && acFeatures.vector.isNotEmpty()
                val hasUsableVosk = spkVec != null && spkVec.isNotEmpty() && spkFrames >= minSpkFrames
                if (!hasUsableAcoustic && !hasUsableVosk) {
                    return Result.failure(
                        IOException("Sample bahut chhota ya unclear tha (voice=${acFeatures.voicedFrames}). Thoda clear 2 sec bolein.")
                    )
                }

                val wav = VoiceprintManager.pcm16ToWav(cleanPcm, SAMPLE_RATE)
                Result.success(
                    EnrollmentRecording(
                        sample = VoiceprintManager.EnrollmentSample(
                            spkVector = spkVec ?: FloatArray(0),
                            spkFrames = maxOf(spkFrames, acFeatures.voicedFrames),
                            pitchHz = acFeatures.pitchHz,
                            acousticVector = acFeatures.vector,
                            voicedFrames = acFeatures.voicedFrames
                        ),
                        wavBytes = wav,
                        voskText = voskText
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                try {
                    if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) audioRecord?.stop()
                } catch (_: Exception) {
                }
                try { aec?.release() } catch (_: Exception) {}
                try { audioRecord?.release() } catch (_: Exception) {}
                try { recognizer?.close() } catch (_: Exception) {}
                try { spkModel?.close() } catch (_: Exception) {}
                try { model?.close() } catch (_: Exception) {}
            }
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val workerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "JarvisPassiveAudioWorker").apply { isDaemon = true }
    }

    @Volatile
    private var desiredListening = false

    @Volatile
    private var captureActive = false

    @Volatile
    private var pausedForExecution = false

    @Volatile
    private var dispatchInFlight = false

    @Volatile
    private var restartRequested = false

    @Volatile
    var forceForwardForChallenge = false

    private val commandWindow = WakeWordDetector.CommandWindow()

    fun setDispatchInFlight(inFlight: Boolean) {
        dispatchInFlight = inFlight
    }

    fun requestRecorderRestart() {
        restartRequested = true
        captureActive = false
    }

    @Volatile
    private var released = false

    @Volatile
    private var workerScheduled = false

    @Volatile
    private var activeDownloadCall: Call? = null

    private var voskModel: Model? = null
    private var voskSpkModel: SpeakerModel? = null
    private var voskRecognizer: Recognizer? = null
    private var currentState: State = State.PAUSED
    private var lastAudioInitWarnAtMs = 0L
    private var lastRejectForwardMs = 0L

    fun startListening() {
        if (released) return
        pausedForExecution = false
        desiredListening = true
        scheduleWorkerPump()
    }

    fun pauseForProcessing(reason: String = "paused") {
        pausedForExecution = true
        desiredListening = false
        captureActive = false
        if (!released && currentState != State.STOPPED) {
            notifyState(State.PAUSED, reason)
        }
    }

    fun resumeListening() {
        if (released) return
        pausedForExecution = false
        desiredListening = true
        scheduleWorkerPump()
    }

    fun release() {
        released = true
        desiredListening = false
        captureActive = false
        try {
            activeDownloadCall?.cancel()
        } catch (_: Exception) {
        }
        activeDownloadCall = null
        notifyState(State.STOPPED, "Stopped")
        try {
            workerExecutor.execute { cleanupNativeResources() }
            workerExecutor.shutdown()
        } catch (_: Exception) {
        }
    }

    private fun scheduleWorkerPump() {
        synchronized(this) {
            if (released || workerScheduled) return
            workerScheduled = true
        }
        try {
            workerExecutor.execute {
                try {
                    runWorkerPump()
                } finally {
                    synchronized(this@PassiveVoiceCaptureEngine) {
                        workerScheduled = false
                        if (desiredListening && !pausedForExecution && !released) {
                            mainHandler.postDelayed({
                                if (desiredListening && !pausedForExecution && !released) {
                                    scheduleWorkerPump()
                                }
                            }, 250L)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            synchronized(this) { workerScheduled = false }
        }
    }

    private fun runWorkerPump() {
        while (desiredListening && !pausedForExecution && !released) {
            val hasPerm = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPerm) {
                notifyState(State.WAITING_PERMISSION, "Mic permission chahiye Sir")
                sleepQuietly(3000L)
                continue
            }

            if (!ensureNativeModelsLoaded()) {
                if (!desiredListening || released) break
                notifyState(State.WAITING_NETWORK, "Offline voice engine ke liye internet wait...")
                sleepQuietly(8000L)
                continue
            }

            if (!desiredListening || pausedForExecution || released) break

            val inActiveCall = MicAudioRouter.isRealPhoneCallActive(audioManager)
            val canConcurrentInCall = com.jarvis.assistant.JarvisAccessibilityService.isServiceRunning
            if (inActiveCall && !canConcurrentInCall) {
                notifyState(State.PAUSED, "Call chal rahi hai — mic paused")
                sleepQuietly(1200L)
                continue
            }

            val hitZeroMute = runContinuousVadLoop()

            if (restartRequested) {
                restartRequested = false
                sleepQuietly(180L)
                continue
            }

            if (desiredListening && !pausedForExecution && !released) {
                sleepQuietly(if (inActiveCall && hitZeroMute) 3500L else 600L)
            }
        }
    }

    private fun ensureNativeModelsLoaded(): Boolean {
        if (voskModel != null && voskRecognizer != null) return true

        notifyState(State.INITIALIZING, "Offline Voice Lock model check ho raha hai...")
        val dirs = ensureModelsDownloadedSync(
            context = appContext,
            isCancelled = { !desiredListening || released },
            onProgress = { msg -> notifyState(State.DOWNLOADING, msg) },
            onActiveCallChange = { call -> activeDownloadCall = call }
        ) ?: return false

        val (asrDir, spkDir) = dirs
        return try {
            notifyState(State.INITIALIZING, "Voice + Speaker engine load ho raha hai...")
            val model = Model(asrDir.absolutePath)
            val spkModel = SpeakerModel(spkDir.absolutePath)
            val recognizer = Recognizer(model, SAMPLE_RATE.toFloat()).apply {
                setSpeakerModel(spkModel)
            }
            voskModel = model
            voskSpkModel = spkModel
            voskRecognizer = recognizer
            JarvisLogStore.log("VOICE_ENGINE", "Continuous Zero-AudioFocus Voice+Speaker engine loaded.")
            true
        } catch (e: Exception) {
            JarvisLogStore.log("VOICE_ENGINE_ERR", "Native model load failed: ${e.message}")
            cleanupNativeResources()
            false
        }
    }

    private fun runContinuousVadLoop(): Boolean {
        val recognizer = voskRecognizer ?: return false
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false

        val audioBufSize = maxOf(minBuf * 2, 8192)
        val voiceCfg = VoiceConfig.load(appContext)
        val route = MicAudioRouter.prepareRoute(appContext, audioManager)
        val audioRecord = createPassiveAudioRecord(audioBufSize, route.audioSource)
        if (audioRecord == null) {
            MicAudioRouter.releaseRoute(audioManager)
            val now = System.currentTimeMillis()
            if (now - lastAudioInitWarnAtMs >= 30_000L) {
                lastAudioInitWarnAtMs = now
                JarvisLogStore.log("VOICE_ENGINE_WARN", "AudioRecord busy/awaiting unlock; retrying gently.")
            }
            return false
        }
        MicAudioRouter.applyPreferredDevice(audioRecord, route)

        var aec: AcousticEchoCanceler? = null
        // Avoid double-AEC over Bluetooth SCO (headsets already apply DSP; Android AEC can mute soft voice)
        if (!route.useBluetooth) {
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Exception) {
            }
        }

        val chunk = ByteArray(CHUNK_BYTES)
        val preRoll = ArrayDeque<ByteArray>()
        val utterancePcm = ByteArrayOutputStream()
        var spkAccumulator = SpkAccumulator()

        var inSpeech = false
        var onsetFrames = 0
        var lastVoiceMs = 0L
        var activeSpeechMs = 0L
        var continuousActiveMs = 0L
        var lastContinuousPitchCheckMs = 0L
        var utteranceStartBandFloor = voiceCfg.bandFloor
        var peakRms = 0.0
        var peakSpeechBandRms = 0.0
        var ambientRmsFloor = voiceCfg.ambientFloor
        var bandFloorRms = voiceCfg.bandFloor
        var consecutiveZeroFrames = 0
        var exitedDueToZeroMute = false

        try {
            recognizer.reset()
            audioRecord.startRecording()
            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return false
            }

            captureActive = true
            restartRequested = false
            val listeningMode = WakeWordDetector.getListeningMode(appContext)
            val modeLabel = if (listeningMode == WakeWordDetector.ListeningMode.WAKE_WORD) "Wake \"Jarvis\"" else "Continuous"
            val lockLabel = if (VoiceprintManager.isLockActive(appContext)) "Voice Lock ON" else "Direct"
            notifyState(State.LISTENING, "${route.deviceLabel} • $modeLabel • $lockLabel")
            JarvisLogStore.log("VOICE_ENGINE", "Recorder started route='${route.deviceLabel}' src=${route.audioSource} mode=$modeLabel ambient=${ambientRmsFloor.toInt()} band=${bandFloorRms.toInt()}")

            while (desiredListening && captureActive && !pausedForExecution && !released && !restartRequested) {
                val isInCallNow = MicAudioRouter.isRealPhoneCallActive(audioManager)
                if (isInCallNow && !com.jarvis.assistant.JarvisAccessibilityService.isServiceRunning) {
                    break
                }

                val readBytes = audioRecord.read(chunk, 0, chunk.size)
                if (readBytes < 0) break
                if (readBytes == 0) continue

                // M6: Keep listening for "ruko/stop" interrupts even while TTS is speaking!
                if (SpeakerHelper.isAnySpeaking()) {
                    try {
                        val hitEnd = recognizer.acceptWaveForm(chunk, readBytes)
                        val heard = if (hitEnd) {
                            parseVoskJson(recognizer.result).first
                        } else {
                            parseVoskPartial(recognizer.partialResult)
                        }
                        if (WakeWordDetector.isInterruptPhrase(heard)) {
                            JarvisLogStore.log("VOICE_INTERRUPT", "Interrupt heard while speaking: '$heard'")
                            recognizer.reset()
                            onInterruptRequested?.invoke()
                        }
                    } catch (_: Exception) {
                    }
                    if (inSpeech) {
                        inSpeech = false
                        onsetFrames = 0
                        activeSpeechMs = 0L
                        utterancePcm.reset()
                        spkAccumulator = SpkAccumulator()
                    }
                    preRoll.clear()
                    continue
                }

                val now = System.currentTimeMillis()
                val rms = VoiceprintManager.computePcmRms(chunk, readBytes)
                val speechRms = computeSpeechBandRms(chunk, readBytes)
                if (rms < 0.5) {
                    consecutiveZeroFrames++
                    val maxZeros = if (isInCallNow) 45 else 120
                    if (consecutiveZeroFrames >= maxZeros) {
                        if (!isInCallNow) {
                            if (route.useBluetooth) {
                                MicAudioRouter.notifyBluetoothMuted(audioManager)
                                restartRequested = true
                            } else {
                                JarvisLogStore.log("VOICE_ENGINE_WARN", "Mic stream muted (digital zero); restarting AudioRecord.")
                            }
                        }
                        exitedDueToZeroMute = true
                        break
                    }
                } else {
                    consecutiveZeroFrames = 0
                }

                if (!inSpeech) {
                    // Adapt uncapped ambient & voice-band floors dynamically so fan/room hiss never locks VAD
                    ambientRmsFloor = if (rms < ambientRmsFloor * 1.40) {
                        (ambientRmsFloor * 0.86 + rms * 0.14).coerceIn(55.0, 1800.0)
                    } else {
                        (ambientRmsFloor * 0.990 + minOf(rms, ambientRmsFloor * 2.5) * 0.010).coerceIn(55.0, 1800.0)
                    }
                    bandFloorRms = if (speechRms < bandFloorRms * 1.40) {
                        (bandFloorRms * 0.86 + speechRms * 0.14).coerceIn(28.0, 800.0)
                    } else {
                        (bandFloorRms * 0.990 + minOf(speechRms, bandFloorRms * 2.5) * 0.010).coerceIn(28.0, 800.0)
                    }

                    val onsetBandThreshold = voiceCfg.computeOnsetBandThreshold(bandFloorRms)
                    val onsetRmsThreshold = voiceCfg.computeOnsetRmsThreshold(ambientRmsFloor)

                    preRoll.addLast(chunk.copyOf(readBytes))
                    while (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()

                    if (speechRms >= onsetBandThreshold && rms >= onsetRmsThreshold) {
                        onsetFrames++
                        if (rms > peakRms) peakRms = rms
                        if (speechRms > peakSpeechBandRms) peakSpeechBandRms = speechRms
                        if (onsetFrames >= voiceCfg.onsetFramesRequired) {
                            inSpeech = true
                            lastVoiceMs = now
                            activeSpeechMs = (onsetFrames * 32L)
                            continuousActiveMs = activeSpeechMs
                            lastContinuousPitchCheckMs = 0L
                            utteranceStartBandFloor = bandFloorRms
                            utterancePcm.reset()
                            spkAccumulator = SpkAccumulator()
                            recognizer.reset()
                            for (pf in preRoll) {
                                utterancePcm.write(pf)
                                feedRecognizerChunk(recognizer, pf, pf.size, spkAccumulator)
                            }
                            preRoll.clear()
                        }
                    } else {
                        onsetFrames = 0
                        peakRms = 0.0
                        peakSpeechBandRms = 0.0
                    }
                    continue
                }

                // Inside active speech utterance
                utterancePcm.write(chunk, 0, readBytes)
                val voskFinal = feedRecognizerChunk(recognizer, chunk, readBytes, spkAccumulator)
                if (rms > peakRms) peakRms = rms
                if (speechRms > peakSpeechBandRms) peakSpeechBandRms = speechRms

                // Peak-proportional offset hysteresis ensures speech returns cleanly to silence
                val offsetBandThreshold = maxOf(58.0, utteranceStartBandFloor * 1.35, peakSpeechBandRms * 0.22)
                if (speechRms >= offsetBandThreshold) {
                    lastVoiceMs = now
                    val chunkMs = (readBytes / BYTES_PER_MS).toLong()
                    activeSpeechMs += chunkMs
                    continuousActiveMs += chunkMs
                } else {
                    continuousActiveMs = 0L
                }

                // Self-healing bailout: if steady ambient noise keeps offset pinned for >1.8s without vocal pitch,
                // exit immediately and lift noise floors instead of locking until maxUtteranceMs.
                var stuckNoiseBailout = false
                if (continuousActiveMs >= 1800L && (now - lastContinuousPitchCheckMs) >= 500L) {
                    lastContinuousPitchCheckMs = now
                    val curBytes = utterancePcm.toByteArray()
                    val tailBytes = if (curBytes.size > 19200) {
                        curBytes.copyOfRange(curBytes.size - 19200, curBytes.size)
                    } else {
                        curBytes
                    }
                    if (!VoiceprintManager.hasHumanSpeechActivity(tailBytes)) {
                        stuckNoiseBailout = true
                        ambientRmsFloor = maxOf(ambientRmsFloor, rms * 0.95).coerceIn(55.0, 1800.0)
                        bandFloorRms = maxOf(bandFloorRms, speechRms * 0.95).coerceIn(28.0, 800.0)
                    }
                }

                val isMediaNow = try {
                    audioManager.isMusicActive
                } catch (_: Exception) {
                    false
                }
                val maxCapMs = if (isMediaNow) voiceCfg.maxUtteranceMediaMs else voiceCfg.maxUtteranceMs
                val totalMs = (utterancePcm.size() / BYTES_PER_MS).toLong()
                val silenceMs = now - lastVoiceMs
                val endDetected = stuckNoiseBailout ||
                    (totalMs >= (voiceCfg.minUtteranceMs + 110L) && silenceMs >= voiceCfg.endSilenceMs) ||
                    (voskFinal && totalMs >= 500L && silenceMs >= 320L) ||
                    totalMs >= maxCapMs

                if (endDetected) {
                    val rawAllPcm = utterancePcm.toByteArray()
                    val rawPcm = VoiceprintManager.trimSilenceEdgesPcm(rawAllPcm)
                    spkAccumulator.consume(recognizer.finalResult)
                    recognizer.reset()
                    var (voskText, spkVec, spkFrames) = spkAccumulator.build()
                    spkAccumulator = SpkAccumulator()
                    utterancePcm.reset()
                    inSpeech = false
                    onsetFrames = 0
                    continuousActiveMs = 0L
                    val capturedActiveMs = activeSpeechMs
                    activeSpeechMs = 0L

                    val capturedMs = (rawPcm.size / BYTES_PER_MS).toLong()
                    val isMediaPlaying = try {
                        audioManager.isMusicActive
                    } catch (_: Exception) {
                        false
                    }

                    val clipPeakRms = peakRms
                    val clipPeakBandRms = peakSpeechBandRms
                    peakRms = 0.0
                    peakSpeechBandRms = 0.0
                    val hadMeaningfulSignal = capturedMs >= voiceCfg.minUtteranceMs &&
                        capturedActiveMs >= voiceCfg.minCapturedActiveMs &&
                        clipPeakBandRms >= voiceCfg.minPeakBandRms &&
                        clipPeakRms >= voiceCfg.minPeakRms
                    if (!hadMeaningfulSignal) continue

                    // Pre-dispatch human-voice periodicity check (never bypassed by Vosk noise hallucinations)
                    if (!forceForwardForChallenge && !VoiceprintManager.hasHumanSpeechActivity(rawPcm)) {
                        JarvisLogStore.log(
                            "VOICE_LOCK",
                            "Ignored non-speech ambient buffer dur=${capturedMs}ms peak=${clipPeakRms.toInt()} band=${clipPeakBandRms.toInt()} vosk='$voskText'"
                        )
                        continue
                    }

                    // M3: On-device wake-word gate (in WAKE_WORD mode, skip cloud unless "Jarvis" or active 7s window)
                    val curMode = WakeWordDetector.getListeningMode(appContext)
                    val gate = WakeWordDetector.evaluateGate(
                        voskHint = voskText,
                        mode = curMode,
                        commandWindow = commandWindow,
                        forceForward = forceForwardForChallenge
                    )
                    if (gate.openWindow) {
                        playWakeBeep()
                        JarvisLogStore.log("VOICE_WAKE", "Wake word heard ('$voskText') — 7s command window OPEN.")
                        mainHandler.post { onWakeWordWindowOpened?.invoke() }
                        continue
                    }
                    if (!gate.shouldForward) {
                        JarvisLogStore.log("VOICE_WAKE", "Dropped (${gate.reason}) dur=${capturedMs}ms vosk='$voskText'")
                        continue
                    }
                    if (gate.wakeWordDetected && gate.strippedHint.isNotBlank()) {
                        playWakeBeep()
                        voskText = gate.strippedHint
                    }
                    if (gate.isInterrupt && dispatchInFlight) {
                        JarvisLogStore.log("VOICE_INTERRUPT", "Interrupt heard during dispatch: '$voskText'")
                        onInterruptRequested?.invoke()
                    }

                    // Only re-run slow CPU Vosk pass if Acoustic profile is absent (legacy v1.3.6 enrollment)
                    if (!VoiceprintManager.hasAcousticProfile(appContext) &&
                        (spkVec == null || spkFrames < 50) && capturedActiveMs >= 480L
                    ) {
                        val (denseText, denseVec, denseFrames) = extractDenseSpkFallback(recognizer, rawPcm, bandFloorRms)
                        if (denseVec != null && denseVec.isNotEmpty() && denseFrames > spkFrames) {
                            spkVec = denseVec
                            spkFrames = denseFrames
                            if (voskText.isBlank()) voskText = denseText
                        }
                    }

                    val verification = VoiceprintManager.verifySpeaker(
                        context = appContext,
                        spkVector = spkVec,
                        spkFrames = spkFrames,
                        pcmBytes = rawPcm,
                        isMediaPlaying = isMediaPlaying
                    )

                    val nowDispatchMs = System.currentTimeMillis()
                    val shouldForward = when {
                        forceForwardForChallenge -> true
                        verification.tier == VoiceprintManager.MatchTier.TRUSTED -> true
                        verification.tier == VoiceprintManager.MatchTier.DOUBT -> {
                            !isMediaPlaying || capturedMs >= 550L
                        }
                        else -> {
                            !isMediaPlaying &&
                                capturedMs >= 700L &&
                                (nowDispatchMs - lastRejectForwardMs) >= 8000L &&
                                verification.spkFrames >= 12
                        }
                    }

                    if (!shouldForward) {
                        JarvisLogStore.log(
                            "VOICE_LOCK",
                            "Ignored (${verification.reason}) dur=${capturedMs}ms frames=${verification.spkFrames} pitch=${verification.detectedPitchHz?.toInt() ?: -1}Hz vosk='$voskText'"
                        )
                        continue
                    }

                    if (verification.tier == VoiceprintManager.MatchTier.REJECTED && !forceForwardForChallenge) {
                        lastRejectForwardMs = nowDispatchMs
                    }

                    val sttPcm = VoiceprintManager.normalizeSoftSpeechPcm(rawPcm)
                    val wavBytes = VoiceprintManager.pcm16ToWav(sttPcm, SAMPLE_RATE)
                    JarvisLogStore.log(
                        "VOICE_CAPTURE",
                        "Forward tier=${verification.tier} (${verification.reason}) sim=${"%.2f".format(verification.similarity)} dur=${capturedMs}ms wav=${wavBytes.size / 1024}KB media=$isMediaPlaying inCall=$isInCallNow vosk='$voskText'"
                    )

                    // Non-blocking enqueue so AudioRecord keeps listening while LLM/tool executes (M6)
                    val captured = CapturedUtterance(
                        wavBytes = wavBytes,
                        voskHint = voskText,
                        verification = verification,
                        durationMs = capturedMs,
                        isMediaPlaying = isMediaPlaying,
                        rawPcm = rawPcm,
                        isInActiveCall = isInCallNow
                    )
                    onUtteranceReady(captured)
                }
            }
        } catch (e: Exception) {
            JarvisLogStore.log("VOICE_ENGINE_WARN", "Passive capture interrupted: ${e.message}")
        } finally {
            captureActive = false
            try {
                if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) audioRecord.stop()
            } catch (_: Exception) {
            }
            try { aec?.release() } catch (_: Exception) {}
            try { audioRecord.release() } catch (_: Exception) {}
            MicAudioRouter.releaseRoute(audioManager)
        }
        return exitedDueToZeroMute
    }

    private fun parseVoskPartial(jsonStr: String?): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            val obj = JsonParser.parseString(jsonStr).asJsonObject
            obj.get("partial")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun playWakeBeep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 45)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
            mainHandler.postDelayed({
                try { tg.release() } catch (_: Exception) {}
            }, 180L)
        } catch (_: Exception) {
        }
    }

    private fun cleanupNativeResources() {
        try { voskRecognizer?.close() } catch (_: Exception) {}
        voskRecognizer = null
        try { voskSpkModel?.close() } catch (_: Exception) {}
        voskSpkModel = null
        try { voskModel?.close() } catch (_: Exception) {}
        voskModel = null
    }

    private fun notifyState(state: State, message: String) {
        currentState = state
        mainHandler.post {
            if (!released) {
                onStatusUpdate(state, message)
            }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
