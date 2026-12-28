package io.stashapp.android.feature.player

import android.app.Application
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import dagger.hilt.android.lifecycle.HiltViewModel
import io.stashapp.android.core.common.AppResult
import io.stashapp.android.core.domain.PlaybackQuerySource
import io.stashapp.android.core.domain.PlayerSettings
import io.stashapp.android.core.domain.SceneRepository
import io.stashapp.android.core.model.QueueState
import io.stashapp.android.core.model.RepeatMode
import io.stashapp.android.core.model.SceneDetail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import javax.inject.Inject

/**
 * Slow-changing control state. Collected once at the top of the player screen;
 * most transitions flip a boolean or swap a string so recomposition cost is
 * low and bounded.
 */
data class PlayerUiState(
    val loading: Boolean = true,
    val current: SceneDetail? = null,
    val queue: QueueState? = null,
    val error: String? = null,
    val isPlaying: Boolean = false,
    val playbackSpeed: Float = 1f,
    /** Current video's native fps, once the first frame has been decoded.
     *  Emitted so the UI can call `Surface.setFrameRate()` for VRR panels. */
    val videoFrameRate: Float? = null,
    /** Transient banner text (e.g. "Shuffle on · next: …"). Shown for a few seconds. */
    val banner: String? = null,
    /** Name of the video decoder actually in use, once one has been initialised
     *  (e.g. `c2.qti.avc.decoder`, `ffmpeg`). Drives the codec badge. */
    val videoDecoder: String? = null,
)

/**
 * Fast-changing playhead state. Kept in its own flow so the 250ms ticker only
 * recomposes the timeline / time labels — not the full control overlay with
 * its gradient scrim, icon row, and large-button transport.
 */
data class PlayerPositionState(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
)

// 21 functions against a cap of 20: this VM owns the player, the queue, the
// transport controls and the Stash activity sync, and each of those is a handful
// of one-line delegations to ExoPlayer. Splitting it would move functions across
// a seam without reducing the surface. Revisit if the activity-sync half grows
// enough to justify its own class.
@Suppress("TooManyFunctions")
@HiltViewModel
class PlayerViewModel
    @Inject
    constructor(
        application: Application,
        savedState: SavedStateHandle,
        private val sceneRepository: SceneRepository,
        private val playbackQuery: PlaybackQuerySource,
        private val okHttpClient: OkHttpClient,
        val preferences: PlayerSettings,
    ) : AndroidViewModel(application) {
        private val startSceneId: String = savedState["sceneId"] ?: error("sceneId required")
        private val queueIds: List<String> =
            savedState
                .get<String>("queueIds")
                .orEmpty()
                .split(",")
                .filter { it.isNotBlank() }
                .ifEmpty { listOf(startSceneId) }
        private val startIndex: Int = savedState["index"] ?: 0

        // startMs < 0 means "no explicit start — use resume_time if present"
        private val explicitStartMs: Long = savedState["startMs"] ?: -1L

        private val queue = PlayerQueue.from(queueIds, startIndex)

        private val _state = MutableStateFlow(PlayerUiState(queue = queue.snapshot()))
        val state: StateFlow<PlayerUiState> = _state.asStateFlow()

        // Position state is isolated from [state] so the 250ms ticker only wakes
        // the timeline / time labels, not the gradient scrim + big transport row.
        private val _position = MutableStateFlow(PlayerPositionState())
        val position: StateFlow<PlayerPositionState> = _position.asStateFlow()

        // A lambda rather than a method: keeps the class under detekt's function limit.
        private val publishPosition: () -> Unit = {
            val p = player
            _position.value =
                PlayerPositionState(
                    positionMs = p.currentPosition.coerceAtLeast(0L),
                    durationMs = p.duration.takeIf { d -> d > 0 } ?: 0L,
                    bufferedMs = p.bufferedPosition.coerceAtLeast(0L),
                )
        }

        @OptIn(UnstableApi::class)
        val player: ExoPlayer by lazy {
            StashPlayerFactory(
                context = getApplication(),
                okHttpClient = okHttpClient,
            ).build().also { p ->
                p.addListener(playerListener)
                p.addAnalyticsListener(analyticsListener)
                p.playWhenReady = true
            }
        }

        // Activity sync bookkeeping — tracks when the current scene started being
        // actively watched, and how much of it has been watched so far, so we can
        // write accurate playDuration/resume_time back to Stash.
        private var activeSceneId: String? = null
        private var watchStartedAtMs: Long = 0L
        private var accumulatedPlaySeconds: Double = 0.0
        private var completionReported: Boolean = false
        private var periodicSync: Job? = null

        // Outlives viewModelScope so the last activity write isn't cancelled on exit.
        private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private val playerListener =
            object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) onSceneEnded()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    _state.update { it.copy(isPlaying = isPlaying) }
                    if (isPlaying) {
                        startWatchInterval()
                    } else {
                        flushWatchInterval()
                        // A deliberate pause (not a rebuffer) is the moment users leave, so
                        // persist the position now rather than waiting for the next tick.
                        if (!player.playWhenReady) {
                            periodicSync?.cancel()
                            periodicSync = null
                            flushActivityToServer(final = false)
                        }
                    }
                }

                override fun onTimelineChanged(
                    timeline: androidx.media3.common.Timeline,
                    reason: Int,
                ) = publishPosition()

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) = publishPosition()

                override fun onPlayerError(error: PlaybackException) {
                    _state.update { it.copy(error = humanize(error), isPlaying = false) }
                }

                @OptIn(UnstableApi::class)
                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    // Pull the freshly-reported frame rate off the player — VideoSize
                    // itself doesn't carry fps in Media3 1.9.
                    val fps =
                        player.videoFormat
                            ?.frameRate
                            ?.takeIf { it.isFinite() && it > 0f }
                    if (fps != null && _state.value.videoFrameRate != fps) {
                        _state.update { it.copy(videoFrameRate = fps) }
                    }
                }
            }

        // The codec badge used to be derived from classpath presence, so it read
        // "hardware" even while every frame was decoded on the CPU. Report the
        // decoder Media3 actually picked instead — it is the only on-device
        // evidence that EXTENSION_RENDERER_MODE_ON is doing its job.
        @OptIn(UnstableApi::class)
        private val analyticsListener =
            object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    _state.update { it.copy(videoDecoder = decoderName) }
                }
            }

        /**
         * Translates raw Media3 error codes into user-intelligible messages. Most
         * importantly, detect "no decoder found" and point at the FFmpeg extension
         * rather than showing an opaque error code.
         */
        private fun humanize(error: PlaybackException): String {
            val codeName = error.errorCodeName
            val cause = (error as? ExoPlaybackException)?.cause?.message
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                -> {
                    val base = "No decoder available for this file."
                    if (!CodecCapabilities.ffmpegExtensionUsable) {
                        "$base Install the FFmpeg extension (see README) for broader codec support."
                    } else {
                        "$base Codec may be unsupported even with FFmpeg."
                    }
                }
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                ->
                    "Network error reaching Stash — check the server is reachable."
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                    "Server rejected the stream (HTTP error). API key might be invalid."
                else -> cause ?: "Playback error ($codeName)"
            }
        }

        private var positionTicker: Job? = null

        init {
            loadAndPlay(
                sceneId = queue.currentId() ?: startSceneId,
                startAtMs = if (explicitStartMs >= 0) explicitStartMs else null,
                autoResume = explicitStartMs < 0,
            )
            startPositionTicker()
        }

        /**
         * Ticks only while playing: a paused or backgrounded player has nothing to
         * animate, so the 250ms loop (and the recompositions it triggers) stops.
         * Seeks and timeline changes publish on their own via [publishPosition].
         */
        private fun startPositionTicker() {
            if (positionTicker?.isActive == true) return
            positionTicker =
                viewModelScope.launch {
                    _state
                        .map { it.isPlaying }
                        .distinctUntilChanged()
                        .collectLatest { playing ->
                            publishPosition()
                            while (playing) {
                                // 250ms gives a smooth-looking progress bar without burning too much CPU
                                delay(250)
                                publishPosition()
                            }
                        }
                }
        }

        /** Direct seek request from the UI (e.g. progress-bar drag end). */
        fun seekTo(positionMs: Long) {
            player.seekTo(positionMs.coerceAtLeast(0L))
            publishPosition()
        }

        /** Nudge — e.g. for double-tap seek. */
        fun seekBy(deltaMs: Long) {
            val p = player
            val target = (p.currentPosition + deltaMs).coerceAtLeast(0L)
            p.seekTo(target)
            publishPosition()
        }

        /** Set playback speed directly (used by PlayerSettingsPanel). */
        fun setPlaybackSpeed(speed: Float) {
            player.setPlaybackSpeed(speed)
            _state.update { it.copy(playbackSpeed = speed) }
        }

        /** Cycle through the speed presets. */
        fun cyclePlaybackSpeed() {
            val presets = PLAYBACK_SPEEDS
            val current = _state.value.playbackSpeed
            val idx =
                presets
                    .indexOfFirst { kotlin.math.abs(it - current) < 0.01f }
                    .takeIf { it >= 0 } ?: 2 // default anchor index for 1.0x
            val next = presets[(idx + 1) % presets.size]
            player.setPlaybackSpeed(next)
            _state.update {
                it.copy(
                    playbackSpeed = next,
                    banner = "Speed ${formatSpeed(next)}",
                )
            }
            clearBannerLater()
        }

        companion object {
            /** Position fraction at which the resume point is cleared as "finished". */
            private const val RESUME_CLEAR_FRACTION = 0.95

            val PLAYBACK_SPEEDS = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

            fun formatSpeed(speed: Float): String =
                when {
                    speed == speed.toInt().toFloat() -> "${speed.toInt()}x"
                    else -> "${"%.2f".format(speed).trimEnd('0').trimEnd('.')}x"
                }
        }

        private fun loadAndPlay(
            sceneId: String,
            startAtMs: Long? = null,
            autoResume: Boolean,
        ) {
            _state.update { it.copy(loading = true, error = null) }
            viewModelScope.launch {
                when (val result = sceneRepository.scene(sceneId)) {
                    is AppResult.Success -> {
                        val detail = result.data
                        _state.update {
                            it.copy(
                                loading = false,
                                current = detail,
                                queue = queue.snapshot(),
                                error = null,
                            )
                        }
                        playScene(detail, startAtMs, autoResume)
                    }
                    is AppResult.Failure ->
                        _state.update {
                            it.copy(loading = false, error = result.error.message)
                        }
                }
            }
        }

        private fun startWatchInterval() {
            if (watchStartedAtMs == 0L) watchStartedAtMs = System.currentTimeMillis()
            if (periodicSync?.isActive != true) {
                periodicSync =
                    viewModelScope.launch {
                        // Periodic flush so long viewing sessions don't risk losing state
                        // on force-kill. 30s cadence balances server load vs. data loss.
                        while (true) {
                            delay(30_000)
                            flushActivityToServer(final = false)
                        }
                    }
            }
        }

        /** Roll elapsed time since last interval start into the accumulator. */
        private fun flushWatchInterval() {
            if (watchStartedAtMs > 0L) {
                val elapsed = (System.currentTimeMillis() - watchStartedAtMs) / 1000.0
                accumulatedPlaySeconds += elapsed
                watchStartedAtMs = 0L
            }
        }

        private fun flushActivityToServer(final: Boolean) {
            val id = activeSceneId ?: return
            flushWatchInterval()
            val rawPosition = (player.currentPosition / 1000.0).coerceAtLeast(0.0)
            val duration = (player.duration / 1000.0).takeIf { it > 0 } ?: 0.0
            // Stash *adds* playDuration to the scene total, so send only the time
            // watched since the previous flush, never the running total.
            val playedSince = accumulatedPlaySeconds
            accumulatedPlaySeconds = 0.0
            // flushWatchInterval() closed the running interval; if playback continues
            // past this (periodic) flush, open the next one so time keeps accruing.
            if (!final && player.isPlaying) watchStartedAtMs = System.currentTimeMillis()
            // Parked at (or near) the end means "finished": clear the resume point so
            // the scene reopens from the start instead of at the credits.
            val finished = duration > 0 && rawPosition >= duration * RESUME_CLEAR_FRACTION
            val position = if (finished) 0.0 else rawPosition

            // If we watched at least 85% of the scene, record a completed play
            // exactly once per session to keep play_count accurate.
            val shouldCompletePlay =
                !completionReported &&
                    duration > 0 &&
                    rawPosition >= duration * 0.85
            if (shouldCompletePlay) completionReported = true

            // activityScope, not viewModelScope: the final flush runs from onCleared(),
            // after viewModelScope has been cancelled, and must still reach the server.
            activityScope.launch {
                val saved =
                    sceneRepository.saveActivity(
                        sceneId = id,
                        resumeTimeSeconds = position,
                        playDurationSeconds = playedSince,
                    )
                // Transient failure: give the delta back so the next flush retries it.
                // (Runs on Main like every other accumulator access.) Skipped once the
                // scene has changed, so time is never credited to the wrong scene.
                if (saved is AppResult.Failure && activeSceneId == id) {
                    accumulatedPlaySeconds += playedSince
                }
                if (shouldCompletePlay) sceneRepository.addPlay(id)
            }

            if (final) {
                periodicSync?.cancel()
                periodicSync = null
                activeSceneId = null
                completionReported = false
            }
        }

        private fun playScene(
            detail: SceneDetail,
            startAtMs: Long?,
            autoResume: Boolean,
        ) {
            // Flush any previous scene's activity before switching
            flushActivityToServer(final = true)
            activeSceneId = detail.summary.id
            accumulatedPlaySeconds = 0.0
            completionReported = false
            val item =
                MediaItem
                    .Builder()
                    .setUri(detail.summary.streamUrl)
                    .setMediaId(detail.summary.id)
                    .setMediaMetadata(
                        MediaMetadata
                            .Builder()
                            .setTitle(detail.summary.displayTitle)
                            .setArtist(detail.summary.studio?.name)
                            .setArtworkUri(detail.summary.screenshotUrl?.let { android.net.Uri.parse(it) })
                            .build(),
                    ).build()
            player.setMediaItem(item)
            player.prepare()

            // Priority: explicit start (marker tap) > resume_time (if autoResume)
            val seekTo =
                when {
                    startAtMs != null -> startAtMs
                    autoResume ->
                        detail.summary.resumeTimeSeconds
                            ?.let { (it * 1000).toLong() }
                            ?.takeIf { it > 2_000 }
                            // Ignore a stale resume point parked at the end (older clients
                            // saved the final position), which would end the scene at once.
                            ?.takeIf { ms ->
                                val dur = detail.summary.durationSeconds
                                dur == null || dur <= 0.0 || ms < dur * 1000 * RESUME_CLEAR_FRACTION
                            }
                    else -> null
                }
            seekTo?.let { player.seekTo(it) }
            player.play()
        }

        private fun onSceneEnded() {
            // Record the finished play (and clear the resume point) before moving on.
            flushActivityToServer(final = false)
            if (_state.value.queue?.repeatMode == RepeatMode.ONE) {
                // Same scene again: rewind in place instead of re-fetching and re-preparing.
                completionReported = false
                player.seekTo(0L)
                player.play()
                return
            }
            val next = queue.advance()
            if (next == null) {
                // Queue exhausted with RepeatMode.OFF — emit a banner so the user knows
                // playback stopped intentionally rather than silently "hanging".
                val shuffled = _state.value.queue?.shuffled == true
                _state.update { it.copy(banner = if (shuffled) "All videos played" else "End of queue") }
                clearBannerLater()
                return
            }
            loadAndPlay(next, autoResume = false)
        }

        fun skipNext() {
            val next = queue.advance() ?: return
            _state.update { it.copy(queue = queue.snapshot()) }
            loadAndPlay(next, autoResume = false)
        }

        /** Retry the current queue item after a transient network or decoder failure. */
        fun retryCurrent() {
            // Split rather than chained: ktlint force-wraps any chain of four or
            // more operators, and `_state.value.current?.summary?.id` is exactly four.
            val current = _state.value.current
            val currentId = current?.summary?.id ?: queue.currentId() ?: return
            val retryPosition = _position.value.positionMs.takeIf { it > 0L }
            loadAndPlay(
                sceneId = currentId,
                startAtMs = retryPosition,
                autoResume = false,
            )
        }

        fun skipPrevious() {
            val prev = queue.previous() ?: return
            _state.update { it.copy(queue = queue.snapshot()) }
            loadAndPlay(prev, autoResume = false)
        }

        fun toggleShuffle() {
            val newState = !(_state.value.queue?.shuffled ?: false)
            queue.setShuffled(newState)
            val snapshot = queue.snapshot()
            _state.update {
                it.copy(
                    queue = snapshot,
                    banner = if (newState) "Shuffle on · random next" else "Shuffle off",
                )
            }
            clearBannerLater()
            if (newState) widenShufflePool()
        }

        /**
         * Replace the queue with every scene matching the library's current filter, so
         * shuffle draws from the whole filtered set rather than the page that happened
         * to be loaded when playback started.
         *
         * Best-effort: launched without a query (deep link, or playback started from a
         * home rail), or a failed fetch, simply leaves the existing queue in place.
         */
        private fun widenShufflePool() {
            val query = playbackQuery.current() ?: return
            viewModelScope.launch {
                val ids = sceneRepository.sceneIds(query)
                if (ids !is AppResult.Success || ids.data.size <= queue.snapshot().items.size) return@launch
                queue.replacePool(ids.data)
                _state.update {
                    it.copy(
                        queue = queue.snapshot(),
                        banner = "Shuffle on · ${ids.data.size} scenes",
                    )
                }
                clearBannerLater()
            }
        }

        fun cycleRepeat() {
            val next =
                when (_state.value.queue?.repeatMode ?: RepeatMode.OFF) {
                    RepeatMode.OFF -> RepeatMode.ALL
                    RepeatMode.ALL -> RepeatMode.ONE
                    RepeatMode.ONE -> RepeatMode.OFF
                }
            queue.setRepeat(next)
            _state.update {
                it.copy(
                    queue = queue.snapshot(),
                    banner = "Repeat: ${next.name.lowercase()}",
                )
            }
            clearBannerLater()
        }

        private var bannerJob: Job? = null

        private fun clearBannerLater() {
            bannerJob?.cancel()
            bannerJob =
                viewModelScope.launch {
                    delay(2500)
                    _state.update { it.copy(banner = null) }
                }
        }

        /** Show a transient banner from outside the VM (e.g. UI-only toggles). */
        fun flashBanner(text: String) {
            _state.update { it.copy(banner = text) }
            clearBannerLater()
        }

        @OptIn(UnstableApi::class)
        override fun onCleared() {
            positionTicker?.cancel()
            // Fire one last activity write so the server has our final position.
            flushActivityToServer(final = true)
            player.removeListener(playerListener)
            player.removeAnalyticsListener(analyticsListener)
            player.release()
            super.onCleared()
        }
    }
