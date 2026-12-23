package net.sn.fetchplayer.service

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions

/**
 * Configures Google Cast with the Default Media Receiver and hands off
 * MediaSession ownership to Media3's MediaSession + System Output Switcher.
 */
class SnCastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions {
        val castMediaOptions = CastMediaOptions.Builder()
            .setMediaSessionEnabled(false)
            .build()

        return CastOptions.Builder()
            .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setEnableReconnectionService(true)
            .setCastMediaOptions(castMediaOptions)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
