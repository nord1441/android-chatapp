package uk.nordtek.characterchat.ui.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class LicensesViewModelTest {
    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private fun port(version: String? = "1.2", text: () -> String? = { "MIT License" }) = object : LicensesPort {
        override suspend fun appVersion() = version
        override suspend fun licenseText() = text()
    }

    @Test fun loadsVersionAndText() {
        val s = LicensesViewModel(port(), UnconfinedTestDispatcher()).state.value
        assertFalse(s.loading); assertEquals("1.2", s.version); assertEquals("MIT License", s.text)
    }

    @Test fun missingOrBlankTextIsNull() {
        assertNull(LicensesViewModel(port { null }, UnconfinedTestDispatcher()).state.value.text)
        assertNull(LicensesViewModel(port { "  \n" }, UnconfinedTestDispatcher()).state.value.text)
    }

    @Test fun aThrowingPortIsFailSoft() {
        val s = LicensesViewModel(port { throw IOException("x") }, UnconfinedTestDispatcher()).state.value
        assertFalse(s.loading); assertNull(s.text)
    }
}
