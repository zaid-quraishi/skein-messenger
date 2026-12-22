package chat.skein.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking

/**
 * The end of a screen's life, for the ViewModel tests that open one.
 *
 * Every one of these classes installs `Dispatchers.setMain(Dispatchers.Default)` in
 * `@BeforeTest` and resets it in `@AfterTest`, because `viewModelScope` is `Main.immediate` and
 * a JVM has no main dispatcher. A ViewModel a passing test simply drops does not stop when the
 * test method returns: `init` has already launched into that scope, and every
 * `stateIn(WhileSubscribed(STOP_TIMEOUT))` on it schedules its stop five seconds after the last
 * collector leaves — which is several test methods, and often a different test class, later.
 */
class TestScreens {
    private val store = ViewModelStore()

    /** Registers [screen] and returns it, so a call site can wrap a constructor in place. */
    fun <T : ViewModel> open(screen: T): T = screen.also { store.put("screen-${store.keys().size}", it) }

    /**
     * Closes every screen opened here and waits for each to finish. Call before `resetMain()`.
     */
    fun closeAll() = runBlocking {
        val closing = store.keys().mapNotNull { store[it]?.viewModelScope?.coroutineContext?.job }
        store.clear()
        closing.forEach { it.join() }
    }
}
