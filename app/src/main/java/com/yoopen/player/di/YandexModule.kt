package com.yoopen.player.di

import android.content.Context
import com.yoopen.yandex.YandexMusicApi
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Wires the independent Yandex Music backend module (:yandex) into the app.
 * The app only depends on the module's public [YandexMusicApi] interface;
 * no YoPlayer code lives in the module and no module internals leak out.
 * Yandex sign-in/search UI lives in presentation/screens/search
 * (YandexSearchSection) and presentation/viewmodel (YandexViewModel);
 * the playback side is [com.yoopen.player.data.yandex.YandexPlaybackResolver].
 */
@Module
@InstallIn(SingletonComponent::class)
object YandexModule {

    @Provides
    @Singleton
    fun provideYandexMusicApi(
        @ApplicationContext context: Context,
    ): YandexMusicApi = YandexMusicApi.create(context)
}
