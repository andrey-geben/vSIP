package ru.andreygeben.vsip.rtc

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Общий WebRTC-контур приложения. Инициализируется один раз и живёт
 * столько же, сколько процесс. PeerConnection создаётся на сессию.
 */
object WebRtcEnv {
    @Volatile
    private var factory: PeerConnectionFactory? = null
    @Volatile
    private var eglBase: EglBase? = null
    @Volatile
    private var audioModule: JavaAudioDeviceModule? = null
    private var initialized = false

    @Synchronized
    fun get(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        val appContext = context.applicationContext

        if (!initialized) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions
                    .builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            initialized = true
        }

        val egl = EglBase.create()
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val adm = JavaAudioDeviceModule.builder(appContext)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(audioAttributes)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()

        val created = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(
                DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
            )
            .setVideoDecoderFactory(
                DefaultVideoDecoderFactory(egl.eglBaseContext)
            )
            .createPeerConnectionFactory()

        eglBase = egl
        audioModule = adm
        factory = created
        return created
    }

    @Synchronized
    fun eglBase(): EglBase? = eglBase

    @Synchronized
    fun audioModule(): JavaAudioDeviceModule? = audioModule
}
