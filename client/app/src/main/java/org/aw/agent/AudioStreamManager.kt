package org.aw.agent

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * 声音回传：PCM16 / 16kHz / 单声道，按 100ms 一块 base64 推给服务端，
 * 面板侧用 WebAudio 直接排期播放，不做文件落地。
 *
 * 两种采集源：
 * - system：Android 10+ 且已拿到录屏授权时，走 AudioPlaybackCapture 抓「手机自己放出来的声音」。
 *   这是真正在听手机里的音乐/视频，App 在后台也能听到，而且没有麦克风外录的回声和低频噪音。
 * - mic：老系统（Android 9 及以下）或没有录屏授权时，退回麦克风外录，只能听到扬声器外放的声音。
 */
class AudioStreamManager(
    private val context: Context,
    private val onChunk: (base64: String, level: Int) -> Unit,
    private val onState: (state: String, message: String) -> Unit,
    /** 采集通道彻底没数据时回调（例如个别机型麦克风被静音），由调用方决定是否改用内录重试 */
    private val onDeadChannel: (() -> Unit)? = null
) {

    companion object {
        private const val TAG = "AudioStream"
        const val SAMPLE_RATE = 16000
        const val CHUNK_MS = 100
        const val SOURCE_SYSTEM = "system"
        const val SOURCE_MIC = "mic"
    }

    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private val running = AtomicBoolean(false)
    private var source: String = SOURCE_MIC

    fun isRunning(): Boolean = running.get() && (thread?.isAlive == true)

    fun currentSource(): String = source

    @SuppressLint("MissingPermission")
    fun start(projection: MediaProjection? = null) {
        if (isRunning()) return

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onState("error", "这台设备的录音硬件不支持 16kHz 单声道")
            return
        }

        val chunkSamples = SAMPLE_RATE * CHUNK_MS / 1000
        val bufSize = maxOf(minBuf * 2, chunkSamples * 4)

        var rec: AudioRecord? = null
        var usedSystemAudio = false

        // 优先内录：只有 Android 10+ 且手上还有有效的录屏授权才能用
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && projection != null) {
            // 个别机型（三星等）在 VirtualDisplay 刚建立时创建内录音轨会偶发失败，
            // 这里短退避重试三次，避免直接退化成麦克风导致「面板一直 0 KB」。
            for (attempt in 0 until 3) {
                val candidate = try {
                    buildPlaybackRecord(projection, bufSize)
                } catch (e: Throwable) {
                    Log.w(TAG, "内录取音器创建失败（第 ${attempt + 1} 次）: ${e.message}")
                    null
                }
                if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                    rec = candidate
                    usedSystemAudio = true
                    break
                }
                runCatching { candidate?.release() }
                if (attempt < 2) {
                    try {
                        Thread.sleep(120)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }

        if (rec == null) {
            rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
            } catch (e: Exception) {
                Log.e(TAG, "创建录音器失败", e)
                onState("error", "系统不让我录音（权限被拒或后台录音被系统限制），请在手机上允许录音后重试")
                return
            }
        }

        val recorder = rec ?: run {
            onState("error", "录音器创建失败")
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onState("error", "系统不让我录音（权限被拒或后台录音被系统限制），请在手机上允许录音后重试")
            return
        }

        source = if (usedSystemAudio) SOURCE_SYSTEM else SOURCE_MIC
        record = recorder
        running.set(true)
        try {
            recorder.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "开始录音失败", e)
            running.set(false)
            recorder.release()
            record = null
            onState("error", "开始录音失败：${e.message ?: e.javaClass.simpleName}")
            return
        }

        val micMode = !usedSystemAudio
        // 外录是拿麦克风去听手机自己外放的声音：加上系统回声消除和降噪，
        // 能压掉「咚咚」的低频回声和持续底噪（内录本身干净，不加任何音效）。
        if (micMode) {
            echoCanceler = runCatching {
                if (AcousticEchoCanceler.isAvailable())
                    AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()
            noiseSuppressor = runCatching {
                if (NoiseSuppressor.isAvailable())
                    NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()
            Log.i(TAG, "外录音效：回声消除=${echoCanceler != null} 降噪=${noiseSuppressor != null}")
        }
        thread = Thread({
            val buf = ShortArray(chunkSamples)
            // 外录（麦克风）时加一阶高通（≈20Hz）：去掉直流偏置和低频嗡声，
            // 否则面板听到的是越积越响的噪音。内录本身干净，不做任何滤波。
            val hpAlpha = 0.974f
            var prevIn = 0f
            var prevOut = 0f
            // 麦克风外录时统计「连续没有有效样本」的块数：读返回负数或整块全 0 都算。
            // 正常麦克风哪怕环境很安静也有一点底噪，不可能连续 3 秒全是精确的 0。
            var deadBlocks = 0
            var deadExit = false
            try {
                while (running.get() && !deadExit) {
                    var filled = 0
                    while (filled < chunkSamples && running.get()) {
                        val n = recorder.read(buf, filled, chunkSamples - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled <= 0) {
                        if (micMode) {
                            deadBlocks++
                            if (deadBlocks >= 30) {
                                running.set(false)
                                deadExit = true
                                onState("error", "麦克风通道没有采到任何数据")
                                onDeadChannel?.invoke()
                                break
                            }
                        }
                        Thread.sleep(20)
                        continue
                    }
                    val bytes = ByteArray(filled * 2)
                    var peak = 0
                    var i = 0
                    while (i < filled) {
                        var v = buf[i] / 32768f
                        if (micMode) {
                            val hp = hpAlpha * (prevOut + v - prevIn)
                            prevIn = v
                            prevOut = hp
                            v = hp
                            // 软限幅：超过 0.9 的部分压回去，避免大音量时破音
                            val a = abs(v)
                            if (a > 0.9f) {
                                val sign = if (v < 0) -1f else 1f
                                v = sign * (0.9f + (a - 0.9f) * 0.1f)
                            }
                        }
                        val s = (v * 32767f).toInt().coerceIn(-32768, 32767)
                        bytes[i * 2] = (s and 0xFF).toByte()
                        bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                        val ab = abs(s)
                        if (ab > peak) peak = ab
                        i++
                    }
                    val level = (peak * 100 / 32767).coerceIn(0, 100)
                    if (micMode) {
                        // 有真实样本就清零；长时间整块静音也算通道死了（被系统静音的情况下常见）
                        if (peak > 0) {
                            deadBlocks = 0
                        } else {
                            deadBlocks++
                            if (deadBlocks >= 30) {
                                running.set(false)
                                deadExit = true
                                onState("error", "麦克风通道被静音，没有采到声音")
                                onDeadChannel?.invoke()
                                break
                            }
                        }
                    }
                    onChunk(Base64.encodeToString(bytes, Base64.NO_WRAP), level)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "采集线程异常", e)
            }
        }, "audio-stream").apply { isDaemon = true }

        thread?.start()
        onState(
            "running",
            if (usedSystemAudio) "正在回传手机内录声音" else "正在回传麦克风声音"
        )
    }

    /** Android 10+ 的系统内录：抓其他 App 正在播放的媒体声音，App 在后台也能工作 */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun buildPlaybackRecord(projection: MediaProjection, bufSize: Int): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufSize)
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    fun stop(reason: String = "已停止声音回传") {
        val wasRunning = running.get()
        running.set(false)
        runCatching { echoCanceler?.enabled = false; echoCanceler?.release() }
        runCatching { noiseSuppressor?.enabled = false; noiseSuppressor?.release() }
        echoCanceler = null
        noiseSuppressor = null
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        try {
            record?.release()
        } catch (_: Exception) {
        }
        record = null
        try {
            thread?.join(300)
        } catch (_: Exception) {
        }
        thread = null
        if (wasRunning) onState("stopped", reason)
    }
}
