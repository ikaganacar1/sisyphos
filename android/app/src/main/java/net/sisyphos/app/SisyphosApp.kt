package net.sisyphos.app

import android.app.Application
import net.sisyphos.app.service.Channels
import net.sisyphos.app.service.ConnectionController

class SisyphosApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        Channels.create(this)
        container.foreground.install()
        ConnectionController(this, container).install(container.appScope)
    }
}
