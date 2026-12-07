package org.thoughtcrime.securesms.coil

import android.content.res.AssetFileDescriptor
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import androidx.annotation.RequiresApi
import coil3.ImageLoader
import coil3.decode.ContentMetadata
import coil3.decode.DecodeResult
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.gif.AnimatedImageDecoder
import coil3.gif.isGif
import coil3.request.Options
import coil3.toUri
import okio.Buffer

/**
 * [AnimatedImageDecoder] for Android 10, without the crash it can cause there.
 *
 * Before Android 11, an AnimatedImageDrawable whose data came from a ByteBuffer, a byte array or an
 * InputStream needs a JNIEnv to release that data, and aborts the process when its last reference
 * goes on the frame-decoding thread, which has none. Data read from a seekable file descriptor is
 * released without one. Our images come from memory, which AnimatedImageDecoder would wrap in a
 * ByteBuffer, so this copies them into shared memory and gives it a descriptor for that instead.
 *
 * Below Android 14 AnimatedImageDecoder also rewrites short GIF frame delays, and the rewritten GIF
 * goes to ImageDecoder as a ByteBuffer even when it came from a file. So this does that rewrite
 * itself, before the copy, and has AnimatedImageDecoder skip it.
 *
 * Android 9 has the same problem, but Coil only hands ImageDecoder a descriptor from Android 10 on.
 */
@RequiresApi(29)
class SharedMemoryAnimatedImageDecoder(
    private val source: ImageSource,
    private val options: Options,
) : Decoder {
    override suspend fun decode(): DecodeResult? {
        val bytes = source.source().use { it.readByteArray() }
        if (hasGifHeader(bytes)) rewriteShortFrameDelays(bytes)
        val descriptor = AssetFileDescriptor(sharedMemoryDescriptor(bytes), 0, bytes.size.toLong())

        // ImageDecoder takes its own copy of the descriptor; this one is closed either way.
        return descriptor.use {
            AnimatedImageDecoder(
                source = ImageSource(
                    // Only read if Coil can't use the descriptor, in which case it decodes as before.
                    source = Buffer().write(bytes),
                    fileSystem = source.fileSystem,
                    metadata = ContentMetadata(SHARED_MEMORY_URI, it),
                ),
                options = options,
                // Done above; Coil's own rewrite would drop the descriptor.
                enforceMinimumFrameDelay = false,
            ).decode()
        }
    }

    private fun sharedMemoryDescriptor(bytes: ByteArray): ParcelFileDescriptor {
        return SharedMemory.create("animated-image", bytes.size).use { memory ->
            val mapped = memory.mapReadWrite()
            try {
                mapped.put(bytes)
            } finally {
                SharedMemory.unmap(mapped)
            }

            // SharedMemory has no public accessor for its descriptor, but parcelling it writes the
            // descriptor, and reading that back gives a duplicate that outlives the SharedMemory.
            val parcel = Parcel.obtain()
            try {
                memory.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                requireNotNull(parcel.readFileDescriptor()) { "No descriptor for shared memory" }
            } finally {
                parcel.recycle()
            }
        }
    }

    class Factory : Decoder.Factory {
        private val animatedImageDecoderFactory = AnimatedImageDecoder.Factory()

        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader
        ): Decoder? {
            // AnimatedImageDecoder decides which images are animated; it only creates the decoder here.
            val decoder = animatedImageDecoderFactory.create(result, options, imageLoader)
                ?: return null

            // Files and content URIs already reach ImageDecoder as file descriptors, except GIFs,
            // whose frame-delay rewrite turns them into a ByteBuffer.
            val isFileOrContent = result.source.fileOrNull() != null ||
                result.source.metadata is ContentMetadata
            if (isFileOrContent && !DecodeUtils.isGif(result.source.source())) {
                return decoder
            }

            return SharedMemoryAnimatedImageDecoder(result.source, options)
        }
    }

    private companion object {
        val SHARED_MEMORY_URI = "session-shared-memory:animated-image".toUri()

        // Graphic Control Extension: block terminator, extension introducer, label, block size.
        val FRAME_DELAY_MARKER = byteArrayOf(0x00, 0x21, 0xF9.toByte(), 0x04)
        const val MINIMUM_FRAME_DELAY = 2
        const val DEFAULT_FRAME_DELAY = 10

        fun hasGifHeader(bytes: ByteArray): Boolean {
            return bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte() &&
                (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
                bytes[5] == 'a'.code.toByte()
        }

        /**
         * Gives frames with a delay under [MINIMUM_FRAME_DELAY] hundredths of a second a delay of
         * [DEFAULT_FRAME_DELAY], as browsers do, the same rewrite Coil makes below Android 14.
         */
        fun rewriteShortFrameDelays(gif: ByteArray) {
            var i = 0
            while (i + FRAME_DELAY_MARKER.size + 5 <= gif.size) {
                if (!FRAME_DELAY_MARKER.indices.all { gif[i + it] == FRAME_DELAY_MARKER[it] }) {
                    i++
                    continue
                }
                // After the marker: packed fields, delay (2 bytes, little-endian), transparent
                // colour index, block terminator.
                val block = i + FRAME_DELAY_MARKER.size
                if (gif[block + 4] == 0.toByte()) {
                    val delay = (gif[block + 1].toInt() and 0xFF) or
                        ((gif[block + 2].toInt() and 0xFF) shl 8)
                    if (delay < MINIMUM_FRAME_DELAY) {
                        gif[block + 1] = DEFAULT_FRAME_DELAY.toByte()
                        gif[block + 2] = 0
                    }
                }
                i = block
            }
        }
    }
}
