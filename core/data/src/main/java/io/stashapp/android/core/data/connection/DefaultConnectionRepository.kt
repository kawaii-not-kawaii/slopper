package io.stashapp.android.core.data.connection

import com.apollographql.apollo.ApolloClient
import com.apollographql.apollo.exception.ApolloHttpException
import com.apollographql.apollo.exception.ApolloNetworkException
import io.stashapp.android.core.common.AppError
import io.stashapp.android.core.common.AppResult
import io.stashapp.android.core.data.prefs.ConnectionStore
import io.stashapp.android.core.domain.ConnectionRepository
import io.stashapp.android.core.model.ServerInfo
import io.stashapp.android.core.model.StashServer
import io.stashapp.android.core.network.StashEndpoint
import io.stashapp.android.graphql.MetadataScanMutation
import io.stashapp.android.graphql.ServerInfoQuery
import io.stashapp.android.graphql.type.ScanMetadataInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DefaultConnectionRepository
    @Inject
    constructor(
        private val store: ConnectionStore,
        private val endpointState: EndpointStateHolder,
        private val apollo: ApolloClient,
    ) : ConnectionRepository {
        private val active = MutableStateFlow(store.currentServer())

        override fun activeServer(): Flow<StashServer?> = active.asStateFlow()

        override suspend fun test(server: StashServer): AppResult<ServerInfo> {
            val url =
                normalizeUrl(server.baseUrl)
                    ?: return AppResult.Failure(AppError.Unknown("Enter a URL like http://192.168.1.10:9999"))

            // Point Apollo at the candidate only for the duration of the probe. Testing must
            // never change which server the app talks to — only setActive() does that —
            // otherwise backing out of the connection editor after a successful test would
            // leave the app on an unsaved server.
            val priorEndpoint = endpointState.current()
            endpointState.set(StashEndpoint(url, server.apiKey))
            return try {
                probe()
            } finally {
                endpointState.set(priorEndpoint)
            }
        }

        private suspend fun probe(): AppResult<ServerInfo> =
            try {
                val response = apollo.query(ServerInfoQuery()).execute()
                val data = response.data
                when {
                    response.hasErrors() -> {
                        val message = response.errors?.joinToString { it.message } ?: "Unknown GraphQL error"
                        AppResult.Failure(AppError.Server(message))
                    }
                    data == null -> AppResult.Failure(AppError.Server("Empty response from server"))
                    else ->
                        AppResult.Success(
                            ServerInfo(
                                version = data.version.version ?: "unknown",
                                buildTime = data.version.build_time,
                                sceneCount = data.stats.scene_count,
                                performerCount = data.stats.performer_count,
                                studioCount = data.stats.studio_count,
                                tagCount = data.stats.tag_count,
                            ),
                        )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApolloHttpException) {
                when (e.statusCode) {
                    401, 403 -> AppResult.Failure(AppError.Auth("API key rejected (HTTP ${e.statusCode})"))
                    else -> AppResult.Failure(AppError.Server("HTTP ${e.statusCode}: ${e.message}"))
                }
            } catch (e: ApolloNetworkException) {
                AppResult.Failure(AppError.Network(e.message ?: "Could not reach server"))
            } catch (e: Exception) {
                AppResult.Failure(AppError.Unknown(e.message ?: "Unexpected error", cause = e))
            }

        override suspend fun triggerScan(): AppResult<String> =
            try {
                val response = apollo.mutation(MetadataScanMutation(ScanMetadataInput())).execute()
                val jobId = response.data?.metadataScan
                when {
                    response.hasErrors() ->
                        AppResult.Failure(AppError.Server(response.errors?.joinToString { it.message } ?: "Scan failed"))
                    jobId == null -> AppResult.Failure(AppError.Server("Empty response from server"))
                    else -> AppResult.Success(jobId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApolloHttpException) {
                when (e.statusCode) {
                    401, 403 -> AppResult.Failure(AppError.Auth("API key rejected (HTTP ${e.statusCode})"))
                    else -> AppResult.Failure(AppError.Server("HTTP ${e.statusCode}: ${e.message}"))
                }
            } catch (e: ApolloNetworkException) {
                AppResult.Failure(AppError.Network(e.message ?: "Could not reach server"))
            } catch (e: Exception) {
                AppResult.Failure(AppError.Unknown(e.message ?: "Unexpected error", cause = e))
            }

        override suspend fun setActive(server: StashServer) {
            val url = normalizeUrl(server.baseUrl) ?: server.baseUrl
            val normalized = server.copy(baseUrl = url)
            store.save(normalized)
            endpointState.set(StashEndpoint(normalized.baseUrl, normalized.apiKey))
            active.value = normalized
        }

        override suspend fun disconnect() {
            store.clear()
            endpointState.set(null)
            active.value = null
        }

        private fun normalizeUrl(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            // Default missing scheme to https:// — users who need plaintext can type
            // it explicitly. Defaulting to http silently put LAN deployments on
            // cleartext without any signal (security M4).
            val withScheme =
                when {
                    trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                    else -> "https://$trimmed"
                }
            return runCatching { java.net.URI(withScheme) }
                .getOrNull()
                ?.takeIf { !it.host.isNullOrBlank() }
                ?.let { withScheme }
        }
    }
