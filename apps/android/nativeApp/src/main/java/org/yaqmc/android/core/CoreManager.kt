package org.yaqmc.android.core

import android.content.Context
import androidx.annotation.Keep
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Process-wide bridge to the Rust Core. JSON stays opaque to the Android host. */
@OptIn(UnstableApi::class)
object CoreManager {
    enum class PlaybackEngine(val wireName: String) {
        RUST("rust"),
        NETEASE("netease"),
        KUGOU("kugou"),
    }

    data class EngineOwner(
        val engine: PlaybackEngine,
        val generation: Long,
    )

    interface Callback {
        fun onCoreResponse(id: Long, json: String)
        fun onCoreEvent(sequence: Long, channel: String, json: String)
    }

    private val initialized = AtomicBoolean(false)
    private val ids = AtomicLong(0)
    private val callbacks = CopyOnWriteArrayList<Callback>()
    private val oneShotResponses = ConcurrentHashMap<Long, (String) -> Unit>()
    private val lifecycleLock = Any()
    @Volatile private var handle = 0L
    private lateinit var credentials: CredentialStore
    @Volatile private var _audioBackend: org.yaqmc.android.media.ExoAudioBackend? = null
    val audioBackend: org.yaqmc.android.media.ExoAudioBackend? get() = _audioBackend
    private val engineGeneration = AtomicLong(1L)
    @Volatile var activeEngineOwner: EngineOwner = EngineOwner(PlaybackEngine.RUST, 1L)
        private set
    private val bgRustFilter = org.yaqmc.android.media.BackgroundRustEventFilter()

    fun switchPlaybackEngine(target: PlaybackEngine): EngineOwner {
        val next = EngineOwner(target, engineGeneration.incrementAndGet())
        activeEngineOwner = next
        bgRustFilter.reset()
        return next
    }

    @Volatile var externalCommandHandler: ((method: String, paramsJson: String, onResponse: ((String) -> Unit)?) -> Boolean)? = null
    @Volatile var externalPositionProvider: (() -> Long?)? = null
    @Volatile var isForeground: Boolean = true
        private set
    @Volatile var isRearDisplayVisible: Boolean = false
        private set
    /** True whenever either the main screen or the rear display is actively visible to the user. */
    val isUiVisible: Boolean get() = isForeground || isRearDisplayVisible
    @Volatile var onForegroundChanged: ((Boolean) -> Unit)? = null

    fun initialize(context: Context, buildJson: String, callback: Callback? = null) {
        callback?.let(::addCallback)
        if (initialized.get()) return
        synchronized(lifecycleLock) {
            if (initialized.get()) return
            System.loadLibrary("yaqmc_core")
            credentials = CredentialStore(context.applicationContext)
            _audioBackend = org.yaqmc.android.media.ExoAudioBackend(context.applicationContext)
            val nativeHandle = nativeInitialize(
                context.applicationContext,
                context.filesDir.absolutePath,
                context.cacheDir.absolutePath,
                buildJson,
                NativeCallbacks,
            )
            check(nativeHandle != 0L) { "Rust Core initialization returned a null handle" }
            handle = nativeHandle
            initialized.set(true)
        }
    }

    fun isReady(): Boolean = initialized.get() && handle != 0L

    fun addCallback(callback: Callback) {
        callbacks.addIfAbsent(callback)
    }

    fun removeCallback(callback: Callback) {
        callbacks.remove(callback)
    }

    fun invoke(
        method: String,
        paramsJson: String = "{}",
        origin: String = "main",
        listener: Callback? = null,
        onResponse: ((String) -> Unit)? = null,
    ): Long {
        listener?.let(::addCallback)
        require(method.length in 1..128) { "invalid Core method name" }
        require(origin == "main" || origin == "host") { "invalid Core origin" }
        val handler = externalCommandHandler
        if (handler != null) {
            val id = ids.incrementAndGet()
            val wrapped: ((String) -> Unit)? = onResponse?.let { cb ->
                { json ->
                    emitResponse(id, json)
                }
            }
            onResponse?.let { oneShotResponses[id] = it }
            if (handler(method, paramsJson, wrapped)) {
                return id
            }
            oneShotResponses.remove(id)
        }
        val activeHandle = handle
        check(initialized.get() && activeHandle != 0L) { "Rust Core is unavailable" }
        val id = ids.incrementAndGet()
        onResponse?.let { oneShotResponses[id] = it }
        try {
            nativeInvoke(activeHandle, id, origin, method, paramsJson)
        } catch (error: Throwable) {
            oneShotResponses.remove(id)
            throw error
        }
        return id
    }

    /** Drop a cancelled host request's response closure; the Core operation may still finish. */
    fun forgetResponse(id: Long) {
        oneShotResponses.remove(id)
    }

    fun setLifecycle(state: String) {
        val foreground = state == "foreground"
        val wasActive = isForeground || isRearDisplayVisible
        isForeground = foreground
        val nowActive = isForeground || isRearDisplayVisible
        if (wasActive != nowActive) {
            bgRustFilter.reset()
            if (nowActive) {
                _audioBackend?.resumeProgressUpdates()
            } else {
                _audioBackend?.syncPositionNow()
            }
            onForegroundChanged?.invoke(nowActive)
        }
        val activeHandle = handle
        if (initialized.get() && activeHandle != 0L) {
            nativeSetLifecycle(activeHandle, if (nowActive) "foreground" else state)
        }
    }

    fun setRearDisplayVisible(visible: Boolean) {
        if (visible == isRearDisplayVisible) return
        val wasActive = isForeground || isRearDisplayVisible
        isRearDisplayVisible = visible
        val nowActive = isForeground || isRearDisplayVisible
        if (wasActive != nowActive) {
            bgRustFilter.reset()
            if (nowActive) {
                _audioBackend?.resumeProgressUpdates()
            } else {
                _audioBackend?.syncPositionNow()
            }
            onForegroundChanged?.invoke(nowActive)
            val activeHandle = handle
            if (initialized.get() && activeHandle != 0L) {
                nativeSetLifecycle(activeHandle, if (nowActive) "foreground" else "background")
            }
        }
    }

    fun reportAudioState(
        streamId: Long,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        isEnded: Boolean,
        errorKind: String?,
        error: String?,
    ) {
        val activeHandle = handle
        if (initialized.get() && activeHandle != 0L) {
            nativeReportAudioState(
                activeHandle,
                streamId,
                positionMs,
                durationMs,
                isPlaying,
                isBuffering,
                isEnded,
                errorKind,
                error,
            )
        }
    }

    fun shutdown() {
        synchronized(lifecycleLock) {
            val activeHandle = handle
            handle = 0
            if (initialized.compareAndSet(true, false) && activeHandle != 0L) {
                nativeShutdown(activeHandle)
            }
            _audioBackend?.release()
            _audioBackend = null
            oneShotResponses.clear()
        }
    }

    private fun emitResponse(id: Long, json: String) {
        oneShotResponses.remove(id)?.invoke(json)
        callbacks.forEach { it.onCoreResponse(id, json) }
    }

    private fun emitEvent(sequence: Long, channel: String, json: String) {
        callbacks.forEach { it.onCoreEvent(sequence, channel, json) }
    }

    fun emitExternalEvent(channel: String, json: String) {
        emitEvent(ids.incrementAndGet(), channel, json)
    }

    /** Direct dispatch into Rust Core, bypassing [externalCommandHandler]. */
    fun invokeNativeDirect(
        method: String,
        paramsJson: String = "{}",
        origin: String = "main",
        onResponse: ((String) -> Unit)? = null,
    ): Long {
        require(method.length in 1..128) { "invalid Core method name" }
        require(origin == "main" || origin == "host") { "invalid Core origin" }
        val activeHandle = handle
        check(initialized.get() && activeHandle != 0L) { "Rust Core is unavailable" }
        val id = ids.incrementAndGet()
        onResponse?.let { oneShotResponses[id] = it }
        try {
            nativeInvoke(activeHandle, id, origin, method, paramsJson)
        } catch (error: Throwable) {
            oneShotResponses.remove(id)
            throw error
        }
        return id
    }

    @Keep
    private object NativeCallbacks {
        fun onCoreResponse(id: Long, json: String) = emitResponse(id, json)

        fun onCoreEvent(sequence: Long, channel: String, json: String) {
            if (!bgRustFilter.shouldDispatch(
                    isForeground = isForeground || isRearDisplayVisible,
                    activeEngine = activeEngineOwner.engine,
                    channel = channel,
                    json = json,
                    nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
                )
            ) {
                return
            }
            emitEvent(sequence, channel, json)
        }

        fun credentialLoad(account: String): String? = credentials.get(account)

        fun credentialSave(account: String, secret: String): Boolean =
            runCatching {
                credentials.put(account, secret)
                true
            }.getOrDefault(false)

        fun credentialDelete(account: String): Boolean =
            runCatching {
                credentials.remove(account)
                true
            }.getOrDefault(false)

        fun audioLoad(streamId: Long, localPath: String?, format: String): Boolean =
            _audioBackend?.load(streamId, localPath, format) ?: false

        fun audioLoadProtectedHls(
            streamId: Long,
            manifestUrl: String,
            licenseUrl: String,
            durationMs: Long,
        ): Boolean =
            _audioBackend?.loadProtectedHls(streamId, manifestUrl, licenseUrl, durationMs) ?: false

        fun audioPlay() {
            if (activeEngineOwner.engine != PlaybackEngine.RUST) return
            _audioBackend?.play()
        }

        fun audioPause() {
            _audioBackend?.pause()
        }

        fun audioStop() {
            _audioBackend?.stop()
        }

        fun audioSeek(positionMs: Long) {
            _audioBackend?.seek(positionMs)
        }

        fun audioSetVolume(volume: Float) {
            _audioBackend?.setVolume(volume)
        }
    }

    @JvmStatic
    private external fun nativeInitialize(
        context: Context,
        filesDir: String,
        cacheDir: String,
        buildJson: String,
        callback: Any,
    ): Long

    @JvmStatic
    private external fun nativeInvoke(
        handle: Long,
        id: Long,
        origin: String,
        method: String,
        paramsJson: String,
    )

    @JvmStatic
    private external fun nativeSetLifecycle(handle: Long, state: String)

    @JvmStatic
    private external fun nativeReportAudioState(
        handle: Long,
        streamId: Long,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        isEnded: Boolean,
        errorKind: String?,
        error: String?,
    )

    @JvmStatic
    private external fun nativeStreamOpen(streamId: Long, position: Long): Long

    @JvmStatic
    private external fun nativeStreamRead(
        streamId: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    @JvmStatic
    private external fun nativeStreamClose(streamId: Long)

    fun streamOpen(streamId: Long, position: Long): Long = nativeStreamOpen(streamId, position)

    fun streamRead(streamId: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        nativeStreamRead(streamId, buffer, offset, length)

    fun streamClose(streamId: Long) = nativeStreamClose(streamId)

    @JvmStatic
    private external fun nativeFlacCreate(
        streamInfo: ByteArray,
        allow32BitOutput: Boolean,
        outMeta: IntArray,
    ): Long

    @JvmStatic
    private external fun nativeFlacDecode(
        handle: Long,
        input: java.nio.ByteBuffer,
        inputOffset: Int,
        inputSize: Int,
        output: java.nio.ByteBuffer,
    ): Int

    @JvmStatic
    private external fun nativeFlacReset(handle: Long)

    @JvmStatic
    private external fun nativeFlacDestroy(handle: Long)

    @Volatile private var flacJniAvailable: Boolean? = null

    fun isFlacDecoderAvailable(): Boolean {
        if (!isReady()) return false
        flacJniAvailable?.let { return it }
        val available = try {
            nativeFlacDestroy(0L)
            true
        } catch (_: UnsatisfiedLinkError) {
            android.util.Log.w(
                "YAQMC.Core",
                "nativeFlac* symbols missing in libyaqmc_core.so; using system FLAC decoder",
            )
            false
        }
        flacJniAvailable = available
        return available
    }

    fun flacCreate(streamInfo: ByteArray, allow32BitOutput: Boolean, outMeta: IntArray): Long =
        if (isFlacDecoderAvailable()) {
            try {
                nativeFlacCreate(streamInfo, allow32BitOutput, outMeta)
            } catch (_: UnsatisfiedLinkError) {
                flacJniAvailable = false
                0L
            }
        } else {
            0L
        }

    fun flacDecode(
        handle: Long,
        input: java.nio.ByteBuffer,
        inputOffset: Int,
        inputSize: Int,
        output: java.nio.ByteBuffer,
    ): Int = nativeFlacDecode(handle, input, inputOffset, inputSize, output)

    fun flacReset(handle: Long) = nativeFlacReset(handle)

    fun flacDestroy(handle: Long) = nativeFlacDestroy(handle)

    @JvmStatic
    private external fun nativeShutdown(handle: Long)
}
