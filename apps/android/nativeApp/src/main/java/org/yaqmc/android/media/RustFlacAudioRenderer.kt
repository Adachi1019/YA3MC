package org.yaqmc.android.media

import android.content.Context
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import org.yaqmc.android.core.CoreManager

/**
 * Shared Media3 renderers factory for both QQ Music ([ExoAudioBackend]) and NetEase
 * ([org.yaqmc.android.netease.NeteaseAudioPlayer]):
 * 1. Inserts [RustFlacAudioRenderer] ahead of `MediaCodecAudioRenderer` so lossless/Hi-Res FLAC
 *    decodes in-process inside `libyaqmc_core.so` with zero `media.swcodec` Binder IPC.
 * 2. Configures a 1.0–2.0s deep PCM AudioTrack buffer so `ExoPlayer:Playback` wakes far less
 *    frequently during steady-state playback while flush/pause/seek remain instant.
 */
@OptIn(UnstableApi::class)
internal class OptimizedAudioRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        val bufferSizeProvider = DefaultAudioTrackBufferSizeProvider.Builder()
            .setMinPcmBufferDurationUs(1_500_000)
            .setMaxPcmBufferDurationUs(2_500_000)
            .setPcmBufferMultiplicationFactor(4)
            .build()
        return DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(true)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioTrackBufferSizeProvider(bufferSizeProvider)
            .build()
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        val insertIndex = out.size
        super.buildAudioRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            audioSink,
            eventHandler,
            eventListener,
            out,
        )
        out.add(insertIndex, RustFlacAudioRenderer(eventHandler, eventListener, audioSink))
    }
}

@OptIn(UnstableApi::class)
internal class RustFlacDecoderException(message: String, cause: Throwable? = null) :
    DecoderException(message, cause)

@OptIn(UnstableApi::class)
internal class RustFlacAudioRenderer(
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink,
) : DecoderAudioRenderer<RustFlacDecoder>(eventHandler, eventListener, audioSink) {

    override fun getName(): String = "RustFlacAudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        if (!CoreManager.isFlacDecoderAvailable()) return C.FORMAT_UNSUPPORTED_TYPE
        if (format.sampleMimeType != MimeTypes.AUDIO_FLAC) return C.FORMAT_UNSUPPORTED_TYPE
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) return C.FORMAT_UNSUPPORTED_TYPE
        val initData = format.initializationData.firstOrNull() ?: return C.FORMAT_UNSUPPORTED_TYPE
        val header = parseFlacStreamInfo(initData) ?: return C.FORMAT_UNSUPPORTED_TYPE
        if (header.channelCount !in 1..2 || header.sampleRate <= 0) return C.FORMAT_UNSUPPORTED_TYPE
        val preferredEncoding = selectPcmEncoding(header.bitsPerSample)
        val preferredFormat = buildRawFormat(header.channelCount, header.sampleRate, preferredEncoding)
        if (sinkSupportsFormat(preferredFormat)) {
            return C.FORMAT_HANDLED
        }
        if (preferredEncoding != C.ENCODING_PCM_16BIT) {
            val fallbackFormat = buildRawFormat(header.channelCount, header.sampleRate, C.ENCODING_PCM_16BIT)
            if (sinkSupportsFormat(fallbackFormat)) {
                return C.FORMAT_HANDLED
            }
        }
        return C.FORMAT_UNSUPPORTED_SUBTYPE
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): RustFlacDecoder {
        val initData = format.initializationData.firstOrNull()
            ?: throw RustFlacDecoderException("Missing FLAC STREAMINFO initialization data")
        val header = parseFlacStreamInfo(initData)
        val useFloat = header != null &&
            header.bitsPerSample > 16 &&
            sinkSupportsFormat(buildRawFormat(header.channelCount, header.sampleRate, C.ENCODING_PCM_FLOAT))
        return RustFlacDecoder(initData, format, allowFloatOutput = useFloat)
    }

    override fun getOutputFormat(decoder: RustFlacDecoder): Format = decoder.outputFormat

    private fun buildRawFormat(channelCount: Int, sampleRate: Int, pcmEncoding: Int): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(channelCount)
            .setSampleRate(sampleRate)
            .setPcmEncoding(pcmEncoding)
            .build()

    private data class FlacHeaderInfo(
        val sampleRate: Int,
        val channelCount: Int,
        val bitsPerSample: Int,
    )

    companion object {
        internal fun selectPcmEncoding(bitsPerSample: Int): Int =
            if (bitsPerSample > 16) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_16BIT

        private fun parseFlacStreamInfo(raw: ByteArray): FlacHeaderInfo? {
            val off = when {
                raw.size == 34 -> 0
                raw.size >= 42 &&
                    raw[0] == 'f'.code.toByte() &&
                    raw[1] == 'L'.code.toByte() &&
                    raw[2] == 'a'.code.toByte() &&
                    raw[3] == 'C'.code.toByte() -> 8
                raw.size >= 38 && (raw[0].toInt() and 0x7F) == 0 -> 4
                else -> return null
            }
            if (off + 34 > raw.size) return null
            val b10 = raw[off + 10].toInt() and 0xFF
            val b11 = raw[off + 11].toInt() and 0xFF
            val b12 = raw[off + 12].toInt() and 0xFF
            val b13 = raw[off + 13].toInt() and 0xFF
            val sampleRate = (b10 shl 12) or (b11 shl 4) or (b12 ushr 4)
            val channelCount = ((b12 ushr 1) and 0x07) + 1
            val bitsPerSample = (((b12 and 0x01) shl 4) or (b13 ushr 4)) + 1
            if (sampleRate <= 0 || channelCount <= 0 || bitsPerSample <= 0) return null
            return FlacHeaderInfo(sampleRate, channelCount, bitsPerSample)
        }
    }
}

@OptIn(UnstableApi::class)
@Suppress("UNCHECKED_CAST")
internal class RustFlacDecoder(
    streamInfo: ByteArray,
    inputFormat: Format,
    allowFloatOutput: Boolean,
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, RustFlacDecoderException>(
    arrayOfNulls<DecoderInputBuffer>(NUM_BUFFERS) as Array<DecoderInputBuffer>,
    arrayOfNulls<SimpleDecoderOutputBuffer>(NUM_BUFFERS) as Array<SimpleDecoderOutputBuffer>,
) {
    private val nativeHandle = AtomicLong(0L)
    private val maxOutputBytes: Int
    private var scratchDirectInput: ByteBuffer? = null
    val outputFormat: Format

    init {
        val meta = IntArray(5)
        val handle = CoreManager.flacCreate(streamInfo, allowFloatOutput, meta)
        if (handle <= 0L) {
            throw RustFlacDecoderException("Failed to initialize native Rust FLAC decoder")
        }
        nativeHandle.set(handle)
        val sampleRate = meta[0]
        val channels = meta[1]
        val bitsPerSample = meta[2]
        val maxBlockSamples = meta[3].coerceAtLeast(4_096)
        val bytesPerSample = if (meta[4] == 4) 4 else 2
        maxOutputBytes = maxBlockSamples * channels * bytesPerSample
        val pcmEncoding = if (bytesPerSample == 4) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_16BIT
        outputFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(channels)
            .setSampleRate(sampleRate)
            .setPcmEncoding(pcmEncoding)
            .setEncoderDelay(inputFormat.encoderDelay)
            .setEncoderPadding(inputFormat.encoderPadding)
            .build()
        setInitialInputBufferSize(INITIAL_INPUT_BUFFER_BYTES)
        android.util.Log.i(
            "YAQMC.RustFlac",
            "in-process FLAC ready sr=$sampleRate ch=$channels bps=$bitsPerSample pcmBytes=$bytesPerSample maxBlock=$maxBlockSamples",
        )
    }

    override fun getName(): String = "RustFlacDecoder"

    override fun createInputBuffer(): DecoderInputBuffer =
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)

    override fun createOutputBuffer(): SimpleDecoderOutputBuffer =
        SimpleDecoderOutputBuffer(::releaseOutputBuffer)

    override fun createUnexpectedDecodeException(error: Throwable): RustFlacDecoderException =
        RustFlacDecoderException("Unexpected Rust FLAC decode error", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: SimpleDecoderOutputBuffer,
        reset: Boolean,
    ): RustFlacDecoderException? {
        val handle = nativeHandle.get()
        if (handle <= 0L) return RustFlacDecoderException("Native FLAC decoder already released")
        if (reset) CoreManager.flacReset(handle)
        val inData = inputBuffer.data
        val size = inData?.remaining() ?: 0
        if (inData == null || size <= 0) {
            outputBuffer.init(inputBuffer.timeUs, 0)
            return null
        }
        val directIn: ByteBuffer
        val offset: Int
        if (inData.isDirect) {
            directIn = inData
            offset = inData.position()
        } else {
            val scratch = scratchDirectInput?.takeIf { it.capacity() >= size }
                ?: ByteBuffer.allocateDirect(size.coerceAtLeast(INITIAL_INPUT_BUFFER_BYTES)).also {
                    scratchDirectInput = it
                }
            scratch.clear()
            val dup = inData.duplicate()
            scratch.put(dup)
            scratch.flip()
            directIn = scratch
            offset = 0
        }
        val outBuf = outputBuffer.init(inputBuffer.timeUs, maxOutputBytes)
        val written = CoreManager.flacDecode(handle, directIn, offset, size, outBuf)
        if (written < 0) {
            return RustFlacDecoderException("Native FLAC frame decode failed (code=$written)")
        }
        outBuf.position(0)
        outBuf.limit(written)
        return null
    }

    override fun release() {
        super.release()
        val handle = nativeHandle.getAndSet(0L)
        if (handle > 0L) {
            CoreManager.flacDestroy(handle)
        }
        scratchDirectInput = null
    }

    private companion object {
        const val NUM_BUFFERS = 8
        const val INITIAL_INPUT_BUFFER_BYTES = 32 * 1024
    }
}
