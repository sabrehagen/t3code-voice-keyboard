package com.t3code.voicekeyboard

import android.app.Application
import com.t3code.voicekeyboard.protocol.PostProcessingPipeline
import com.t3code.voicekeyboard.protocol.T3VoiceClient
import com.t3code.voicekeyboard.storage.SettingsStore

class T3VoiceApplication : Application() {
    lateinit var settingsStore: SettingsStore
        private set

    lateinit var voiceClient: T3VoiceClient
        private set

    lateinit var postProcessingPipeline: PostProcessingPipeline
        private set

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
        voiceClient = T3VoiceClient(
            dpopKeyProvider = { settingsStore.getOrCreateDpopKey() },
            onCredentialsUpdated = { serverId, credentials ->
                settingsStore.updateServerCredentials(serverId, credentials)
            },
        )
        postProcessingPipeline = PostProcessingPipeline()
    }
}
