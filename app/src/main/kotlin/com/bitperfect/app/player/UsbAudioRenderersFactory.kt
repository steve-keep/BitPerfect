package com.bitperfect.app.player

import android.content.Context
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.decent.usbaudio.media3.UsbAudioSink
import com.decent.usbaudio.media3.UsbAudioSinkConfig

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class UsbAudioRenderersFactory(
    private val appContext: Context,
    private val bitPerfectEnabled: Boolean = true,
    private val onSinkCreated: ((UsbAudioSink) -> Unit)? = null
) : DefaultRenderersFactory(appContext) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink {
        val defaultSink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .build()

        val usbSink = UsbAudioSink(
            defaultSink,
            appContext,
            UsbAudioSinkConfig(
                bitPerfectEnabled = bitPerfectEnabled,
                forceRouteToSpeaker = false
            )
        )
        onSinkCreated?.invoke(usbSink)
        return usbSink
    }
}
