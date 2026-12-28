package io.stashapp.android.feature.connection

import androidx.lifecycle.SavedStateHandle
import io.stashapp.android.core.common.AppError
import io.stashapp.android.core.common.AppResult
import io.stashapp.android.core.domain.ConnectionRepository
import io.stashapp.android.core.model.ServerInfo
import io.stashapp.android.core.model.StashServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionViewModelTest {
    private val current = StashServer(baseUrl = "http://nas:9999", apiKey = "old-key", displayName = "NAS")
    private val info = ServerInfo("0.27.0", null, 1, 2, 3, 4)

    private class FakeRepo(
        initial: StashServer?,
        var testResult: AppResult<ServerInfo>,
    ) : ConnectionRepository {
        val active = MutableStateFlow(initial)
        val tested = mutableListOf<StashServer>()

        override fun activeServer(): StateFlow<StashServer?> = active

        override suspend fun test(server: StashServer): AppResult<ServerInfo> {
            tested += server
            return testResult
        }

        override suspend fun setActive(server: StashServer) {
            active.value = server
        }

        override suspend fun disconnect() {
            active.value = null
        }

        override suspend fun triggerScan(): AppResult<String> = AppResult.Success("1")
    }

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(
        mode: ConnectionMode,
        repo: FakeRepo,
    ) = ConnectionViewModel(repo, SavedStateHandle(mapOf(ConnectionMode.ARG to mode.name)))

    @Test
    fun `setup starts blank even when a server is active`() {
        val state = vm(ConnectionMode.Setup, FakeRepo(current, AppResult.Success(info))).state.value
        assertEquals("", state.baseUrl)
        assertEquals("", state.apiKey)
        assertEquals(ConnectionMode.Setup, state.mode)
    }

    @Test
    fun `edit is seeded from the active server`() {
        val state = vm(ConnectionMode.Edit, FakeRepo(current, AppResult.Success(info))).state.value
        assertEquals("http://nas:9999", state.baseUrl)
        assertEquals("old-key", state.apiKey)
        assertEquals("NAS", state.displayName)
    }

    @Test
    fun `edit does not echo the url back as the display name`() {
        val repo = FakeRepo(current.copy(displayName = current.baseUrl), AppResult.Success(info))
        assertEquals("", vm(ConnectionMode.Edit, repo).state.value.displayName)
    }

    @Test
    fun `switch starts blank`() {
        val state = vm(ConnectionMode.Switch, FakeRepo(current, AppResult.Success(info))).state.value
        assertEquals("", state.baseUrl)
    }

    @Test
    fun `editing a field after a successful test requires testing again`() {
        val model = vm(ConnectionMode.Edit, FakeRepo(current, AppResult.Success(info)))
        model.test()
        assertNotNull(model.state.value.serverInfo)
        model.setApiKey("new-key")
        assertNull(model.state.value.serverInfo)
        model.test()
        model.setUrl("http://other:9999")
        assertNull(model.state.value.serverInfo)
    }

    @Test
    fun `a failed test keeps the active server untouched`() {
        val repo = FakeRepo(current, AppResult.Failure(AppError.Auth("API key rejected (HTTP 401)")))
        val model = vm(ConnectionMode.Edit, repo)
        model.setApiKey("bad-key")
        model.test()
        assertEquals("API key rejected (HTTP 401)", model.state.value.error)
        assertNull(model.state.value.serverInfo)
        assertEquals(current, repo.active.value)
    }

    @Test
    fun `saving only a new key reports the same server`() {
        val repo = FakeRepo(current, AppResult.Success(info))
        val model = vm(ConnectionMode.Edit, repo)
        model.setApiKey("new-key")
        model.test()
        var changed: Boolean? = null
        model.connect { changed = it }
        assertEquals(false, changed)
        assertEquals("new-key", repo.active.value?.apiKey)
    }

    @Test
    fun `saving a different url reports a server change`() {
        val repo = FakeRepo(current, AppResult.Success(info))
        val model = vm(ConnectionMode.Switch, repo)
        model.setUrl("http://other:9999")
        model.test()
        var changed: Boolean? = null
        model.connect { changed = it }
        assertEquals(true, changed)
        assertEquals("http://other:9999", repo.active.value?.baseUrl)
    }

    @Test
    fun `connect is refused until a test has passed`() {
        val repo = FakeRepo(current, AppResult.Success(info))
        val model = vm(ConnectionMode.Switch, repo)
        model.setUrl("http://other:9999")
        var called = false
        model.connect { called = true }
        assertFalse(called)
        assertEquals(current, repo.active.value)
    }

    @Test
    fun `first-run setup reports a server change`() {
        val repo = FakeRepo(null, AppResult.Success(info))
        val model = vm(ConnectionMode.Setup, repo)
        model.setUrl("http://nas:9999")
        model.test()
        var changed: Boolean? = null
        model.connect { changed = it }
        assertTrue(changed == true)
    }
}
