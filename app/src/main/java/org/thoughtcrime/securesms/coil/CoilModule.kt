package org.thoughtcrime.securesms.coil

import android.content.Context
import android.os.Build
import coil3.ImageLoader
import coil3.decode.BitmapFactoryDecoder
import coil3.decode.StaticImageDecoder
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import coil3.request.crossfade
import coil3.video.VideoFrameDecoder
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
class CoilModule {
    @Provides
    fun provideImageLoader(
        @ApplicationContext context: Context,
        fetcherFactory: RemoteFileFetcher.Factory,
        keyer: RemoteFileKeyer,
        interceptor: PermanentErrorCacheInterceptor,
    ): ImageLoader {
        return ImageLoader.Builder(context)
            .crossfade(false)
            .diskCache(null)
            .memoryCache(
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25)
                    .build()
            )
            .components {
                add(interceptor)
                add(keyer)
                add(fetcherFactory)

                // AnimatedImageDecoder also supports Gif and it's faster than GifDecoder.
                // On Android 10 it gets our images through shared memory, as freeing them can
                // crash there otherwise (see SharedMemoryAnimatedImageDecoder).
                if (Build.VERSION.SDK_INT == 29) {
                    add(SharedMemoryAnimatedImageDecoder.Factory())
                } else if (Build.VERSION.SDK_INT >= 28) {
                    add(AnimatedImageDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }

                if (Build.VERSION.SDK_INT >= 29) {
                    add(StaticImageDecoder.Factory())
                }

                add(BitmapFactoryDecoder.Factory())
                add(VideoFrameDecoder.Factory())
            }
            .build()
    }
}