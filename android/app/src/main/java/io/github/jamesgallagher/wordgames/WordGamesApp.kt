package io.github.jamesgallagher.wordgames

import android.app.Application
import io.github.jamesgallagher.wordgames.di.AppContainer

/**
 * Application entry point: builds the manual DI graph ([AppContainer]) and
 * registers the periodic background refresh (decision D7/D29).
 */
class WordGamesApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.schedulePeriodicRefresh()
    }
}
