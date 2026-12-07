package org.thoughtcrime.securesms.coil

import android.content.res.AssetFileDescriptor
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import androidx.annotation.RequiresApi
import coil3.ImageLoader
import coil3.decode.ContentMetadata
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.gif.AnimatedImageDecoder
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
 * Android 9 has the same problem, but Coil only hands ImageDecoder a descriptor from Android 10 on.
 */
@RequiresApi(29)
class SharedMemoryAnimatedImageDecoder(
    private val source: ImageSource,
    private val options: Options,
) : Decoder {
    override suspend fun decode(): DecodeResult? {
        val bytes = source.source().use { it.readByteArray() }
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

            // Files and content URIs already reach ImageDecoder as file descriptors.
            if (result.source.fileOrNull() != null || result.source.metadata is ContentMetadata) {
                return decoder
            }

            return SharedMemoryAnimatedImageDecoder(result.source, options)
        }
    }

    private companion object {
        val SHARED_MEMORY_URI = "session-shared-memory:animated-image".toUri()
    }
}
