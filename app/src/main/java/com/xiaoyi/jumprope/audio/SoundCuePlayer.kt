package com.xiaoyi.jumprope.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/**
 * 纯本地离线提示音播放器。
 * 直接在内存中合成清晰的高穿透力音频脉冲：
 * - 跳绳计数提示音：清脆高频正弦滴声（1175 Hz）
 * - 节拍器节律音：低中频木鱼/敲击式短促「笃」声（480 Hz / 每10拍重音 640 Hz），独立音频线程零阻塞，与计数音听感截然不同
 * - 倒数/开始/完成和弦与出画提醒
 * 不依赖在线 TTS 或外部语音服务，首次启动在飞行模式下即可 100% 正常工作。
 */
class SoundCuePlayer {
    private val audioExecutor = Executors.newSingleThreadExecutor()
    private val metronomeExecutor = Executors.newSingleThreadExecutor()
    private val pendingCues = AtomicInteger(0)
    private val isMetronomeBusy = AtomicBoolean(false)
    private val metronomeGeneration = AtomicInteger(0)

    private val metronomeNormalPcm: ShortArray = buildWoodblockPcm(baseFreqHz = 820.0, volume = 1.0)
    private val metronomeAccentPcm: ShortArray = buildWoodblockPcm(baseFreqHz = 1080.0, volume = 1.0)

    @Volatile
    var isMuted: Boolean = false

    /** 倒数 3、2、1 短提示音 */
    fun playCountdownTick() {
        if (isMuted) return
        enqueue(highPriority = true) {
            playToneSequence(listOf(ToneSpec(freqHz = 880.0, durationMs = 95, volume = 0.75)))
        }
    }

    /** 倒数结束（t0 开始起跳）高音口令 */
    fun playStartGo() {
        if (isMuted) return
        enqueue(highPriority = true) {
            playToneSequence(
                listOf(
                    ToneSpec(freqHz = 1318.5, durationMs = 180, volume = 0.90),
                    ToneSpec(freqHz = 1760.0, durationMs = 220, volume = 0.95),
                )
            )
        }
    }

    /** 每完成一次跳跃的轻快短促滴声（音量调轻更柔和，不刺耳；开启节拍器时由 SessionController 自动避让普通滴声） */
    fun playJumpTick(count: Int) {
        if (isMuted) return
        val isMilestone = count > 0 && count % 50 == 0
        enqueue(highPriority = isMilestone) {
            if (isMilestone) {
                // 每 50 / 100 次里程碑双音激励
                playToneSequence(
                    listOf(
                        ToneSpec(freqHz = 1046.5, durationMs = 65, volume = 0.55),
                        ToneSpec(freqHz = 1567.98, durationMs = 100, volume = 0.60),
                    )
                )
            } else {
                playToneSequence(listOf(ToneSpec(freqHz = 1174.66, durationMs = 24, volume = 0.24)))
            }
        }
    }

    /** 训练正常完成（计时到点或达到目标次数）和弦提示音 */
    fun playSessionComplete() {
        if (isMuted) return
        enqueue(highPriority = true) {
            playToneSequence(
                listOf(
                    ToneSpec(freqHz = 1046.50, durationMs = 130, volume = 0.90), // C6
                    ToneSpec(freqHz = 1318.51, durationMs = 130, volume = 0.90), // E6
                    ToneSpec(freqHz = 1567.98, durationMs = 150, volume = 0.92), // G6
                    ToneSpec(freqHz = 2093.00, durationMs = 340, volume = 0.98), // C7
                )
            )
        }
    }

    /** 识别缺口（出画/多人干扰）轻柔低音提醒 */
    fun playTrackingGapWarning() {
        if (isMuted) return
        enqueue(highPriority = false) {
            playToneSequence(
                listOf(
                    ToneSpec(freqHz = 380.0, durationMs = 90, volume = 0.35),
                    ToneSpec(freqHz = 290.0, durationMs = 110, volume = 0.35),
                )
            )
        }
    }

    /**
     * 计时跳节拍器木鱼式「笃」声（独立线程播放，不与跳绳计数音互相阻塞）。
     * @param isAccent 是否为重音拍（如每第 10 拍略微提亮，方便掌握节奏）
     */
    fun playMetronomeBeat(isAccent: Boolean = false) {
        if (isMuted) return
        if (metronomeExecutor.isShutdown || !isMetronomeBusy.compareAndSet(false, true)) return
        val generation = metronomeGeneration.get()
        runCatching {
            metronomeExecutor.execute {
                try {
                    if (!isMuted && metronomeGeneration.get() == generation) {
                        playPrebuiltPcm(
                            pcm = if (isAccent) metronomeAccentPcm else metronomeNormalPcm,
                            sampleRate = METRONOME_SAMPLE_RATE,
                            sleepDurationMs = 50L,
                        )
                    }
                } finally {
                    isMetronomeBusy.set(false)
                }
            }
        }.onFailure { isMetronomeBusy.set(false) }
    }

    fun cancelMetronomeBeats() {
        metronomeGeneration.incrementAndGet()
    }

    fun release() {
        audioExecutor.shutdownNow()
        metronomeExecutor.shutdownNow()
    }

    private fun enqueue(highPriority: Boolean, block: () -> Unit) {
        if (audioExecutor.isShutdown) return
        if (highPriority) {
            pendingCues.incrementAndGet()
        } else if (!pendingCues.compareAndSet(0, 1)) {
            return
        }
        runCatching {
            audioExecutor.execute {
                try {
                    if (!isMuted) block()
                } finally {
                    pendingCues.decrementAndGet()
                }
            }
        }.onFailure { pendingCues.decrementAndGet() }
    }

    private data class ToneSpec(
        val freqHz: Double,
        val durationMs: Int,
        val volume: Double,
    )

    private fun playToneSequence(specs: List<ToneSpec>) {
        runCatching {
            val sampleRate = 24000
            val totalSamples = specs.sumOf { (it.durationMs * sampleRate) / 1000 }
            if (totalSamples <= 0) return

            val pcm = ShortArray(totalSamples)
            var offset = 0
            for (spec in specs) {
                val count = (spec.durationMs * sampleRate) / 1000
                val attackSamples = (count * 0.08).toInt().coerceAtLeast(1)
                val releaseSamples = (count * 0.18).toInt().coerceAtLeast(1)
                for (i in 0 until count) {
                    val envelope = when {
                        i < attackSamples -> i.toDouble() / attackSamples
                        i > count - releaseSamples -> (count - i).toDouble() / releaseSamples
                        else -> 1.0
                    }.coerceIn(0.0, 1.0)
                    val angle = 2.0 * PI * spec.freqHz * i / sampleRate
                    val sample = (sin(angle) * spec.volume * envelope * Short.MAX_VALUE).toInt()
                    pcm[offset + i] = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                offset += count
            }

            val rawByteCount = pcm.size * 2
            val minBufBytes = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(rawByteCount)
            val finalPcm = if (minBufBytes > rawByteCount) {
                val paddedSize = (minBufBytes + 1) / 2
                pcm.copyOf(paddedSize)
            } else {
                pcm
            }
            val finalByteCount = finalPcm.size * 2

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(finalByteCount)
                .build()

            try {
                track.write(finalPcm, 0, finalPcm.size)
                track.play()
                val totalDurationMs = specs.sumOf { it.durationMs }.toLong()
                Thread.sleep(totalDurationMs + 35L)
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    private fun buildWoodblockPcm(baseFreqHz: Double, volume: Double): ShortArray {
        val sampleRate = METRONOME_SAMPLE_RATE
        val durationMs = 46
        val count = (durationMs * sampleRate) / 1000
        val minBufBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(count * 2)
        val paddedSamples = maxOf(count, (minBufBytes + 1) / 2)
        val pcm = ShortArray(paddedSamples)

        // 针对手机外放扬声器调音的高穿透木鱼「笃」声：
        // 820Hz/1080Hz 落在手机喇叭最响亮的黄金频段，配合 2.1x 木质泛音与 tanh 软限幅大幅提升响度而不破音
        val attackSamples = (sampleRate * 0.0010).toInt().coerceAtLeast(1)
        for (i in 0 until count) {
            val tSec = i.toDouble() / sampleRate
            val env = if (i < attackSamples) {
                i.toDouble() / attackSamples
            } else {
                exp(-tSec / 0.013)
            }
            val fundamental = sin(2.0 * PI * baseFreqHz * tSec)
            val overtone = 0.42 * sin(2.0 * PI * (baseFreqHz * 2.12) * tSec) * exp(-tSec / 0.0055)
            val clickTransient = 0.30 * sin(2.0 * PI * (baseFreqHz * 3.4) * tSec) * exp(-tSec / 0.0020)
            val boosted = tanh((fundamental + overtone + clickTransient) * 1.65)
            val mixed = boosted * volume * env * Short.MAX_VALUE
            pcm[i] = mixed.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return pcm
    }

    private fun playPrebuiltPcm(pcm: ShortArray, sampleRate: Int, sleepDurationMs: Long) {
        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            try {
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(sleepDurationMs)
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    companion object {
        private const val METRONOME_SAMPLE_RATE = 24000
    }
}
