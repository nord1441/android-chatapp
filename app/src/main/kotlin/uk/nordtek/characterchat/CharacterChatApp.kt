package uk.nordtek.characterchat

import android.app.Application

/** Owns the process-wide [AppContainer]. */
class CharacterChatApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.start() // installs MemoryFlushHolder.runner before any worker of this process can need it
    }
}
