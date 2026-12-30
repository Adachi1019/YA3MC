package org.yaqmc.android.media

import android.net.Uri
import androidx.media3.common.C
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import org.yaqmc.android.core.CoreManager

@OptIn(UnstableApi::class)
class NativeAudioDataSource(private val streamId: Long) : BaseDataSource(/* isNetwork = */ false) {
    private var dataSpec: DataSpec? = null
    private var bytesRemaining: Long = 0
    private var opened = false
    // Coalesce ExoPlayer's small reads into 256 KB JNI chunks matching Rust's nativeStreamRead cap.
    private val readBuffer = ByteArray(READ_BUFFER_BYTES)
    private var bufPos = 0
    private var bufLimit = 0

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        bufPos = 0
        bufLimit = 0
        transferInitializing(dataSpec)
        val remaining = CoreManager.streamOpen(streamId, dataSpec.position)
        if (remaining < 0) {
            throw NativeStreamError.failure("open", remaining, streamId, dataSpec.position)
        }
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            remaining
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val bytesToRead = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            length.toLong().coerceAtMost(bytesRemaining).toInt()
        } else {
            length
        }

        val bytesRead = if (bufPos < bufLimit) {
            val copyLen = minOf(bytesToRead, bufLimit - bufPos)
            System.arraycopy(readBuffer, bufPos, buffer, offset, copyLen)
            bufPos += copyLen
            copyLen
        } else if (bytesToRead >= readBuffer.size) {
            readNative(buffer, offset, bytesToRead)
        } else {
            val fillTarget = if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                readBuffer.size.toLong().coerceAtMost(bytesRemaining).toInt()
            } else {
                readBuffer.size
            }
            val filled = readNative(readBuffer, 0, fillTarget)
            if (filled == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
            bufPos = 0
            bufLimit = filled
            val copyLen = minOf(bytesToRead, bufLimit)
            System.arraycopy(readBuffer, 0, buffer, offset, copyLen)
            bufPos = copyLen
            copyLen
        }
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            return C.RESULT_END_OF_INPUT
        }
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= bytesRead
        }
        bytesTransferred(bytesRead)
        return bytesRead
    }

    private fun readNative(target: ByteArray, offset: Int, length: Int): Int {
        val bytesRead = CoreManager.streamRead(streamId, target, offset, length)
        if (bytesRead == 0) return C.RESULT_END_OF_INPUT
        if (bytesRead < 0) {
            // A negative code is a real failure. Treating it as end-of-input
            // silently truncated playback and suppressed quality fallback.
            throw NativeStreamError.failure(
                "read",
                bytesRead.toLong(),
                streamId,
                dataSpec?.position ?: 0L,
            )
        }
        return bytesRead
    }

    override fun getUri(): Uri? = dataSpec?.uri

    override fun close() {
        bufPos = 0
        bufLimit = 0
        if (opened) {
            opened = false
            CoreManager.streamClose(streamId)
            transferEnded()
        }
    }

    private companion object {
        const val READ_BUFFER_BYTES = 256 * 1024
    }
}

@OptIn(UnstableApi::class)
class NativeAudioDataSourceFactory(
    private val defaultFactory: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource {
        return object : DataSource {
            private var activeDelegate: DataSource? = null

            override fun addTransferListener(transferListener: TransferListener) {
                defaultFactory.createDataSource().addTransferListener(transferListener)
            }

            override fun open(dataSpec: DataSpec): Long {
                val uri = dataSpec.uri
                val dataSource = if (uri.scheme == "yaqmc-stream") {
                    val streamId = uri.lastPathSegment?.toLongOrNull()
                        ?: uri.host?.toLongOrNull()
                        ?: throw IOException("Invalid yaqmc-stream URI: $uri")
                    NativeAudioDataSource(streamId)
                } else {
                    defaultFactory.createDataSource()
                }
                activeDelegate = dataSource
                return dataSource.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                return activeDelegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
            }

            override fun getUri(): Uri? = activeDelegate?.uri

            override fun close() {
                try {
                    activeDelegate?.close()
                } finally {
                    activeDelegate = null
                }
            }
        }
    }
}
