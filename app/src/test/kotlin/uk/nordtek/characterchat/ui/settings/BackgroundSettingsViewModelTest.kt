package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.background.BackgroundType
import uk.nordtek.characterchat.character.AssetError
import uk.nordtek.characterchat.character.AssetImportException
import uk.nordtek.characterchat.data.BackgroundSetting

private class FakeBgPort : BackgroundSettingsPort {
    val bg = MutableStateFlow<BackgroundSetting?>(null)
    override val background = bg
    val calls = mutableListOf<String>()
    var error: Exception? = null
    var gate: CompletableDeferred<Unit>? = null
    override suspend fun setFromUri(uri: Uri) {
        gate?.await(); calls += "set:$uri"; error?.let { throw it }
        bg.value = BackgroundSetting("/f/bg.png", BackgroundType.IMAGE)
    }
    override suspend fun reset() { calls += "reset"; error?.let { throw it }; bg.value = BackgroundSetting("/f/default.png", BackgroundType.IMAGE) }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BackgroundSettingsViewModelTest {
    private val port = FakeBgPort()
    private lateinit var vm: BackgroundSettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        vm = BackgroundSettingsViewModel(port, UnconfinedTestDispatcher())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun pickGoesThroughThePortAndShowsTheNewBackground() {
        assertTrue(vm.state.value.loaded); assertNull(vm.state.value.current)
        vm.pick(Uri.parse("content://x/1"))
        assertEquals(listOf("set:content://x/1"), port.calls)
        assertEquals("/f/bg.png", vm.state.value.current?.path)
        assertNull(vm.state.value.problem)
    }

    @Test fun resetGoesThroughThePort() {
        vm.reset()
        assertEquals(listOf("reset"), port.calls)
        assertEquals("/f/default.png", vm.state.value.current?.path)
    }

    @Test fun failuresAreFixedCategories() {
        fun problemFor(e: Exception): BackgroundProblem? { port.error = e; vm.pick(Uri.parse("content://x/1")); return vm.state.value.problem }
        assertEquals(BackgroundProblem.TOO_LARGE, problemFor(AssetImportException(AssetError.TOO_LARGE)))
        assertEquals(BackgroundProblem.UNSUPPORTED, problemFor(AssetImportException(AssetError.UNSUPPORTED)))
        assertEquals(BackgroundProblem.IO, problemFor(AssetImportException(AssetError.IO)))
        assertEquals(BackgroundProblem.IO, problemFor(IllegalStateException("/data/secret")))
        assertFalse(vm.state.value.busy)
        port.error = null
        vm.pick(Uri.parse("content://x/2"))
        assertNull(vm.state.value.problem) // a new attempt clears the error
    }

    @Test fun secondActionIsIgnoredWhileBusy() {
        port.gate = CompletableDeferred()
        vm.pick(Uri.parse("content://x/1"))
        assertTrue(vm.state.value.busy)
        vm.pick(Uri.parse("content://x/2")); vm.reset()
        port.gate!!.complete(Unit)
        assertEquals(listOf("set:content://x/1"), port.calls)
        assertFalse(vm.state.value.busy)
    }

    @Test fun anExternalChangeOfTheSettingIsReflected() {
        port.bg.value = BackgroundSetting("/f/v.mp4", BackgroundType.VIDEO)
        assertEquals(BackgroundType.VIDEO, vm.state.value.current?.type)
    }
}
