package com.bitperfect.app.usb

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

data class AudioAnalysis(
    val bpm: Float,
    val initialKey: String,
    val replayGainDb: Float,
    val replayGainPeak: Float,
    val energy: Float
)

class AudioAnalyser {
    private val stftWindowSize = 4096
    private val stftHopSize = 2048
    private val stftBuffer = FloatArray(stftWindowSize)
    private var stftBufferPos = 0

    private val bpmWindowSize = 512
    private val bpmHopSize = 256
    private val bpmBuffer = FloatArray(bpmWindowSize)
    private var bpmBufferPos = 0

    // Reusable FFT scratch buffers (avoids per-window FloatArray allocations)
    private val bpmComplex = FloatArray(bpmWindowSize * 2)
    private val stftComplex = FloatArray(stftWindowSize * 2)

    // FFT trigonometric caching
    private val maxFftSize = maxOf(stftWindowSize, bpmWindowSize)
    private val wReTable = FloatArray(maxFftSize / 2)
    private val wImTable = FloatArray(maxFftSize / 2)

    // BPM variables
    private var prevMag = FloatArray(bpmWindowSize / 2)
    private val onsetEnvelope = mutableListOf<Float>()

    // Chroma variables
    private val chromaBins = FloatArray(12)

    // ReplayGain variables
    private val rgBlockSize = 2205 // 50ms at 44.1kHz
    private val rgBuffer = FloatArray(rgBlockSize)
    private var rgBufferPos = 0
    private val rgRmsBlocks = mutableListOf<Float>()
    private var maxPeak = 0f

    // Energy variables
    private var totalSquareSum = 0.0
    private var totalSamples = 0L

    // ReplayGain 1.0 Filter State (for 44100 Hz)
    // Filter 1: Yule-Walker
    private val a1 = doubleArrayOf(1.0, -3.846646171180674, 7.820698287537330, -11.33642596489436, 13.06173003049179, -12.21323321528641, 9.255476344243616, -5.513567439537243, 2.378943033503254, -0.6698188166946022)
    private val b1 = doubleArrayOf(1.111812497678129, -4.568430737475149, 9.537549040842513, -13.56064041796537, 14.62955437877997, -12.63750036616091, 8.847551061919864, -4.847525368305711, 1.884570086202422, -0.4704381282914101)
    // Filter 2: Butterworth High Pass
    private val a2 = doubleArrayOf(1.0, -1.986820541740925, 0.986877894371497)
    private val b2 = doubleArrayOf(0.993444007823528, -1.986888015647055, 0.993444007823528)

    private val x1 = DoubleArray(10)
    private val y1 = DoubleArray(10)
    private val x2 = DoubleArray(3)
    private val y2 = DoubleArray(3)
    private var filterIdx1 = 0
    private var filterIdx2 = 0

    // Krumhansl-Schmuckler profiles
    private val majorProfile = floatArrayOf(6.35f, 2.23f, 3.48f, 2.33f, 4.38f, 4.09f, 2.52f, 5.19f, 2.39f, 3.66f, 2.29f, 2.88f)
    private val minorProfile = floatArrayOf(6.33f, 2.68f, 3.52f, 5.38f, 2.60f, 3.53f, 2.54f, 4.75f, 3.98f, 2.69f, 3.34f, 3.17f)

    // Camelot Wheel Mapping (Major, Minor) for C, C#, D, D#, E, F, F#, G, G#, A, A#, B
    private val camelotMajor = arrayOf("8B", "3B", "10B", "5B", "12B", "7B", "2B", "9B", "4B", "11B", "6B", "1B")
    private val camelotMinor = arrayOf("5A", "12A", "7A", "2A", "9A", "4A", "11A", "6A", "1A", "8A", "3A", "10A")

    companion object {
        private const val BPM_WINDOW_SIZE = 512
        private const val STFT_WINDOW_SIZE = 4096

        private val BPM_HANN_WINDOW = FloatArray(BPM_WINDOW_SIZE) { i ->
            0.5f * (1f - cos(2f * PI.toFloat() * i / (BPM_WINDOW_SIZE - 1)))
        }

        private val STFT_HANN_WINDOW = FloatArray(STFT_WINDOW_SIZE) { i ->
            0.5f * (1f - cos(2f * PI.toFloat() * i / (STFT_WINDOW_SIZE - 1)))
        }

        private class FftPlan(val n: Int) {
            val bitRev = IntArray(n)
            val stageWRe: Array<FloatArray>
            val stageWIm: Array<FloatArray>

            init {
                var j = 0
                for (i in 0 until n) {
                    bitRev[i] = j
                    var k = n ushr 1
                    while (k > 0 && k <= j) {
                        j -= k
                        k = k ushr 1
                    }
                    j += k
                }

                val stages = Integer.numberOfTrailingZeros(n)
                stageWRe = Array(stages) { FloatArray(0) }
                stageWIm = Array(stages) { FloatArray(0) }
                var mMax = 1
                for (stage in 0 until stages) {
                    val wReArr = FloatArray(mMax)
                    val wImArr = FloatArray(mMax)
                    val theta = (-PI / mMax).toFloat()
                    val wPr = cos(theta)
                    val wPi = sin(theta)
                    var wRe = 1f
                    var wIm = 0f
                    for (m in 0 until mMax) {
                        wReArr[m] = wRe
                        wImArr[m] = wIm
                        val t = wRe
                        wRe = wRe * wPr - wIm * wPi
                        wIm = wIm * wPr + t * wPi
                    }
                    stageWRe[stage] = wReArr
                    stageWIm[stage] = wImArr
                    mMax = mMax shl 1
                }
            }
        }

        private val BPM_FFT_PLAN = FftPlan(BPM_WINDOW_SIZE)
        private val STFT_FFT_PLAN = FftPlan(STFT_WINDOW_SIZE)

        private val CHROMA_BIN_LUT = IntArray(STFT_WINDOW_SIZE / 2) { i ->
            if (i == 0) {
                -1
            } else {
                val freq = i * 44100.0f / STFT_WINDOW_SIZE
                if (freq > 0f) {
                    val note = 69 + 12 * (log10(freq / 440.0f) / log10(2.0f))
                    val bin = (kotlin.math.round(note) % 12).toInt()
                    if (bin in 0..11) bin else -1
                } else {
                    -1
                }
            }
        }
    }

    fun feed(chunk: ByteArray) {
        val samples = chunk.size / 4 // 16-bit stereo = 4 bytes per sample frame
        for (i in 0 until samples) {
            val idx = i * 4
            // Little-endian parsing
            val left = (chunk[idx].toInt() and 0xFF) or (chunk[idx + 1].toInt() shl 8)
            val right = (chunk[idx + 2].toInt() and 0xFF) or (chunk[idx + 3].toInt() shl 8)

            // Sign extend 16-bit
            val lShort = left.toShort()
            val rShort = right.toShort()

            // Normalised -1.0 to 1.0 mono mix
            val mono = ((lShort + rShort) * 0.5f) * (1.0f / 32768.0f)

            // Peak tracking (absolute maximum sample value)
            val lAbs = kotlin.math.abs(lShort.toFloat() * (1.0f / 32768.0f))
            val rAbs = kotlin.math.abs(rShort.toFloat() * (1.0f / 32768.0f))
            if (lAbs > maxPeak) maxPeak = lAbs
            if (rAbs > maxPeak) maxPeak = rAbs

            // Energy tracking
            totalSquareSum += (mono * mono).toDouble()
            totalSamples++

            // ReplayGain filtering and blocking
            val filteredMono = applyReplayGainFilter(mono.toDouble()).toFloat()
            rgBuffer[rgBufferPos++] = filteredMono
            if (rgBufferPos == rgBlockSize) {
                var blockSum = 0.0
                for (j in 0 until rgBlockSize) {
                    blockSum += rgBuffer[j] * rgBuffer[j]
                }
                rgRmsBlocks.add(sqrt(blockSum / rgBlockSize).toFloat())
                rgBufferPos = 0
            }

            // BPM STFT (512 window, 256 hop)
            bpmBuffer[bpmBufferPos++] = mono
            if (bpmBufferPos == bpmWindowSize) {
                processBpmWindow()
                // Shift down by hop size
                System.arraycopy(bpmBuffer, bpmHopSize, bpmBuffer, 0, bpmWindowSize - bpmHopSize)
                bpmBufferPos -= bpmHopSize
            }

            // Chroma STFT (4096 window, 2048 hop)
            stftBuffer[stftBufferPos++] = mono
            if (stftBufferPos == stftWindowSize) {
                processChromaWindow()
                // Shift down by hop size
                System.arraycopy(stftBuffer, stftHopSize, stftBuffer, 0, stftWindowSize - stftHopSize)
                stftBufferPos -= stftHopSize
            }
        }
    }

    private fun applyReplayGainFilter(sample: Double): Double {
        // Filter 1: Yule-Walker
        val f1 = filterIdx1
        x1[f1] = sample
        var y1Val = b1[0] * sample
        var idx1 = f1
        for (i in 1..9) {
            idx1 = if (idx1 == 0) 9 else idx1 - 1
            y1Val += b1[i] * x1[idx1] - a1[i] * y1[idx1]
        }
        y1[f1] = y1Val
        filterIdx1 = if (f1 == 9) 0 else f1 + 1

        // Filter 2: Butterworth
        val f2 = filterIdx2
        x2[f2] = y1Val
        val prev1 = if (f2 == 0) 2 else f2 - 1
        val prev2 = if (prev1 == 0) 2 else prev1 - 1
        val y2Val = b2[0] * y1Val +
            b2[1] * x2[prev1] - a2[1] * y2[prev1] +
            b2[2] * x2[prev2] - a2[2] * y2[prev2]
        y2[f2] = y2Val
        filterIdx2 = if (f2 == 2) 0 else f2 + 1

        return y2Val
    }

    private fun processBpmWindow() {
        for (i in 0 until bpmWindowSize) {
            bpmComplex[2 * i] = bpmBuffer[i] * BPM_HANN_WINDOW[i]
            bpmComplex[2 * i + 1] = 0f
        }

        fftWithPlan(bpmComplex, BPM_FFT_PLAN)

        var flux = 0f
        for (i in 0 until bpmWindowSize / 2) {
            val re = bpmComplex[2 * i]
            val im = bpmComplex[2 * i + 1]
            val mag = sqrt(re * re + im * im)
            val diff = mag - prevMag[i]
            if (diff > 0) flux += diff
            prevMag[i] = mag
        }
        onsetEnvelope.add(flux)
    }

    private fun processChromaWindow() {
        for (i in 0 until stftWindowSize) {
            stftComplex[2 * i] = stftBuffer[i] * STFT_HANN_WINDOW[i]
            stftComplex[2 * i + 1] = 0f
        }

        fftWithPlan(stftComplex, STFT_FFT_PLAN)

        for (i in 1 until stftWindowSize / 2) { // Skip DC
            val bin = CHROMA_BIN_LUT[i]
            if (bin >= 0) {
                val re = stftComplex[2 * i]
                val im = stftComplex[2 * i + 1]
                chromaBins[bin] += sqrt(re * re + im * im)
            }
        }
    }

    private fun fftWithPlan(data: FloatArray, plan: FftPlan) {
        val n = plan.n
        val bitRev = plan.bitRev
        for (i in 0 until n - 1) {
            val j = bitRev[i]
            if (i < j) {
                val i2 = i shl 1
                val j2 = j shl 1
                var temp = data[i2]
                data[i2] = data[j2]
                data[j2] = temp
                temp = data[i2 + 1]
                data[i2 + 1] = data[j2 + 1]
                data[j2 + 1] = temp
            }
        }

        var mMax = 1
        var stage = 0
        while (n > mMax) {
            val step = mMax shl 1
            val wReArr = plan.stageWRe[stage]
            val wImArr = plan.stageWIm[stage]
            for (i in 0 until n step step) {
                for (m in 0 until mMax) {
                    val idx1 = (i + m) shl 1
                    val idx2 = (i + m + mMax) shl 1
                    val wr = wReArr[m]
                    val wi = wImArr[m]

                    val d2r = data[idx2]
                    val d2i = data[idx2 + 1]
                    val d1r = data[idx1]
                    val d1i = data[idx1 + 1]

                    val tr = wr * d2r - wi * d2i
                    val ti = wr * d2i + wi * d2r

                    data[idx2] = d1r - tr
                    data[idx2 + 1] = d1i - ti
                    data[idx1] = d1r + tr
                    data[idx1 + 1] = d1i + ti
                }
            }
            mMax = step
            stage++
        }
    }

    fun analyse(): AudioAnalysis {
        // --- 1. BPM ---
        var bpm = 0f
        if (onsetEnvelope.size >= 8 && onsetEnvelope.sum() > 0.001f) {
            // Autocorrelation over range 60-200 BPM
            // hopSize = 256 samples @ 44100 = 5.8ms per envelope point
            // 60 BPM = 1 beat per sec = 44100 / 256 = 172.26 points
            // 200 BPM = 3.33 beats per sec = 44100 / (200/60) / 256 = 51.68 points
            val minLag = (44100.0f / (200.0f / 60.0f) / bpmHopSize).toInt()
            val maxLag = (44100.0f / (60.0f / 60.0f) / bpmHopSize).toInt()

            var bestLag = -1
            var bestAutocorr = -1f

            for (lag in minLag..maxLag) {
                var sum = 0f
                for (i in 0 until onsetEnvelope.size - lag) {
                    sum += onsetEnvelope[i] * onsetEnvelope[i + lag]
                }
                sum /= (onsetEnvelope.size - lag)
                if (sum > bestAutocorr) {
                    bestAutocorr = sum
                    bestLag = lag
                }
            }

            if (bestLag > 0) {
                val beatsPerSecond = (44100.0f / bpmHopSize) / bestLag
                bpm = beatsPerSecond * 60f
            }
        }

        // --- 2. Initial Key ---
        var bestKey = "C"
        var bestScore = -Float.MAX_VALUE

        // Normalise chroma bins
        val maxChroma = chromaBins.maxOrNull() ?: 1f
        if (maxChroma > 0) {
            for (i in 0..11) {
                chromaBins[i] /= maxChroma
            }
        }

        if (maxChroma > 0f && chromaBins.sum() > 0.001f) {
            for (i in 0..11) {
                // Major
                var scoreMajor = 0f
                for (j in 0..11) {
                    scoreMajor += chromaBins[(i + j) % 12] * majorProfile[j]
                }
                if (scoreMajor > bestScore) {
                    bestScore = scoreMajor
                    bestKey = camelotMajor[i]
                }

                // Minor
                var scoreMinor = 0f
                for (j in 0..11) {
                    scoreMinor += chromaBins[(i + j) % 12] * minorProfile[j]
                }
                if (scoreMinor > bestScore) {
                    bestScore = scoreMinor
                    bestKey = camelotMinor[i]
                }
            }
        } else {
            bestKey = ""
        }

        // --- 3. ReplayGain ---
        var replayGainDb = 0f
        if (rgRmsBlocks.isNotEmpty()) {
            rgRmsBlocks.sort()
            val percentile95Idx = (rgRmsBlocks.size * 0.95).toInt()
            val loudnessRms95 = rgRmsBlocks[kotlin.math.min(percentile95Idx, rgRmsBlocks.size - 1)]
            // ReplayGain spec: 89 - 20*log10(RMS_16bit) where RMS_16bit is scaled to 32768
            val rms16bit = loudnessRms95 * 32768.0
            if (rms16bit > 0) {
                replayGainDb = (89.0 - 20.0 * log10(rms16bit)).toFloat()
            }
        }

        // --- 4. Energy ---
        var energy = 0f
        if (totalSamples > 0) {
            val rms = sqrt(totalSquareSum / totalSamples).toFloat()
            // 0.15 ≈ typical RMS of a moderately loud signal; maps ~0.05→0.32, ~0.15→0.76, ~0.30→0.97
            energy = tanh(rms / 0.15f)
        }

        return AudioAnalysis(
            bpm = bpm,
            initialKey = bestKey,
            replayGainDb = replayGainDb,
            replayGainPeak = maxPeak,
            energy = energy
        )
    }
}
