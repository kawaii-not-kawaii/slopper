package io.stashapp.android.core.domain

import io.stashapp.android.core.common.AppResult
import io.stashapp.android.core.model.ServerInfo
import io.stashapp.android.core.model.StashServer
import kotlinx.coroutines.flow.Flow

interface ConnectionRepository {
    fun activeServer(): Flow<StashServer?>

    /**
     * Probe the server, returning success + server info on reachable + authed.
     * Never changes which server the app talks to; only [setActive] does that.
     */
    suspend fun test(server: StashServer): AppResult<ServerInfo>

    /** Persist as the active server. Caller should [test] first. */
    suspend fun setActive(server: StashServer)

    suspend fun disconnect()

    /** Ask the active server to scan its library paths. Returns the server's job id. */
    suspend fun triggerScan(): AppResult<String>
}
