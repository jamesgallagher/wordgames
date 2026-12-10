package io.github.jamesgallagher.wordgames.di

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.testing.FakeWorkEnqueuer
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * The DI graph's launch/periodic wiring against a fake WorkManager enqueue
 * boundary (AGENTS.md D26). No network is touched: constructing the container
 * only builds Retrofit/Room objects.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppContainerLaunchTest {

    @Test
    fun `launch schedules the periodic refresh and a one-time launch refresh`() {
        val enqueuer = FakeWorkEnqueuer()
        val container = AppContainer(
            context = ApplicationProvider.getApplicationContext(),
            clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")),
            enqueuer = enqueuer,
        )

        container.schedulePeriodicRefresh()
        container.triggerLaunchRefresh()

        assertEquals(1, enqueuer.periodicCalls)
        assertEquals(1, enqueuer.launchCalls)
    }

    @Test
    fun `container exposes the injected clock`() {
        val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
        val container = AppContainer(
            context = ApplicationProvider.getApplicationContext(),
            clock = clock,
            enqueuer = FakeWorkEnqueuer(),
        )
        assertSame(clock, container.clock)
        assertEquals(Instant.parse("2026-12-08T23:00:00Z"), container.clock.now())
    }
}
