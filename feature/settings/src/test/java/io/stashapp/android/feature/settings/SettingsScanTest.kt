package io.stashapp.android.feature.settings

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.stashapp.android.core.common.AppError
import io.stashapp.android.core.common.AppResult
import io.stashapp.android.core.domain.ConnectionRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsScanTest {
    private val repo =
        mockk<ConnectionRepository> {
            every { activeServer() } returns flowOf(null)
        }

    private fun vm() =
        SettingsViewModel(
            connectionRepository = repo,
            playerPrefs = mockk(relaxed = true),
            uiPrefs =
                mockk(relaxed = true) {
                    every { savedFilterPresets } returns flowOf(emptyList())
                    every { accentPalette } returns flowOf("sage")
                },
            imageLoaderFactory = mockk(relaxed = true),
        )

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `scan reports the server job id`() {
        coEvery { repo.triggerScan() } returns AppResult.Success("42")
        val model = vm()
        model.triggerScan()
        assertEquals(ScanStatus.Started("42"), model.scanStatus.value)
    }

    @Test
    fun `scan failure is surfaced`() {
        coEvery { repo.triggerScan() } returns AppResult.Failure(AppError.Auth("API key rejected (HTTP 401)"))
        val model = vm()
        model.triggerScan()
        assertEquals("Couldn't start scan: API key rejected (HTTP 401)", model.scanStatus.value.hint)
    }

    @Test
    fun `repeat taps while a scan is starting send one request`() {
        val pending = CompletableDeferred<AppResult<String>>()
        coEvery { repo.triggerScan() } coAnswers { pending.await() }
        val model = vm()
        model.triggerScan()
        model.triggerScan()
        assertEquals(ScanStatus.Starting, model.scanStatus.value)
        pending.complete(AppResult.Success("7"))
        coVerify(exactly = 1) { repo.triggerScan() }
        assertEquals(ScanStatus.Started("7"), model.scanStatus.value)
    }
}
