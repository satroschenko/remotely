package app.remotely.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import app.remotely.data.archive.HlsArchive
import app.remotely.data.repo.StreamLink
import app.remotely.data.subtitles.SubtitleChoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient

/** Media3 ExoPlayer behind [MediaEngine]. Must be used on the main thread. */
@UnstableApi
class ExoEngine(context: Context, httpClient: OkHttpClient, scope: CoroutineScope) : MediaEngine {
    private val trackSelector = DefaultTrackSelector(context)
    private var isLive = true

    /**
     * A recording the server answered 4xx for will not appear if the same server is asked again:
     * report it at once, the controller takes a new link (another server) or skips the hole.
     */
    private val loadErrors = object : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val e = info.exception
            if (!isLive && e is HttpDataSource.InvalidResponseCodeException && e.responseCode in 400..499) return C.TIME_UNSET
            return super.getRetryDelayMsFor(info)
        }
    }

    private val network: DataSource.Factory = DefaultDataSource.Factory(context, OkHttpDataSource.Factory(httpClient))

    /** Live switch: the selector reads this on the next decoder creation, no player rebuild needed. */
    @Volatile private var softwareDecoder = false
    private val codecSelector = MediaCodecSelector { mimeType, secure, tunneling ->
        val infos = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
        // Sound asks here too and stays as it is; a format with no software decoder keeps the hardware one.
        if (softwareDecoder && MimeTypes.isVideo(mimeType)) infos.filterNot(MediaCodecInfo::hardwareAccelerated).ifEmpty { infos } else infos
    }

    val player: ExoPlayer = ExoPlayer.Builder(context, DefaultRenderersFactory(context).setMediaCodecSelector(codecSelector))
        .setTrackSelector(trackSelector)
        // The picture starts after 1 s of video instead of the default 2.5 s: zapping feels like a TV.
        // After a stall the default (5 s) stays, so a slow connection does not stutter over and over.
        .setLoadControl(
            DefaultLoadControl.Builder().setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                START_BUFFER_MS,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            ).build(),
        )
        .build()

    /** Software video decoding instead of hardware acceleration; takes effect on the next video decoder. */
    fun setSoftwareDecoder(on: Boolean) {
        if (softwareDecoder == on) return
        softwareDecoder = on
        restartVideo()
    }
    private var listener: MediaEngine.Listener? = null
    private val window = Timeline.Window()

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                listener?.onStateChanged(state)
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (subtitles) chooseSubtitles(tracks)
                onTracks(tracks)
            }

            override fun onCues(cueGroup: CueGroup) {
                _subtitleText.value = cueGroup.cues.mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                    .joinToString("\n").let(SubtitleChoice::fixText)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                _tracks.value = _tracks.value.copy(videoHeight = videoSize.height)
            }

            override fun onPlayerError(error: PlaybackException) {
                listener?.onError(
                    behindLiveWindow = error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
                    message = "${error.errorCodeName}: ${error.message}",
                    notFound = notFound(error),
                )
            }
        })
    }

    private fun notFound(error: PlaybackException): NotFound? {
        val http = generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull() ?: return null
        if (http.responseCode != 404 && http.responseCode != 410) return null
        return if (http.dataSpec.uri.path.orEmpty().endsWith(".mpd")) NotFound.MANIFEST else NotFound.SEGMENT
    }

    override fun setListener(listener: MediaEngine.Listener?) {
        this.listener = listener
    }

    /** How far into the stream the programme begins: a segment holds a little of what was before it. */
    private var leadMs = 0L

    override fun open(link: StreamLink, isLive: Boolean, startPositionMs: Long) {
        this.isLive = isLive
        _tracks.value = StreamTracks()
        audioApplied = false
        trackSelector.parameters = trackSelector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_AUDIO).build()
        val archive = link as? StreamLink.Archive
        leadMs = archive?.archive?.leadMs ?: 0
        archiveSubtitles.follow(archive?.subtitles)
        val source = source(link)
        if (isLive) player.setMediaSource(source) else player.setMediaSource(source, startPositionMs + leadMs)
        player.prepare()
        player.playWhenReady = true
    }

    private fun source(link: StreamLink): MediaSource = when (link) {
        is StreamLink.Dash -> DashMediaSource.Factory(network).setLoadErrorHandlingPolicy(loadErrors).createMediaSource(
            MediaItem.Builder().setUri(link.url).setMimeType(MimeTypes.APPLICATION_MPD).build(),
        )
        is StreamLink.Archive -> HlsMediaSource.Factory(ArchiveDataSource.Factory(link.archive, network)).setLoadErrorHandlingPolicy(loadErrors)
            // Zala's HLS has no captions; left to itself the player lists an empty caption track.
            .setExtractorFactory(DefaultHlsExtractorFactory(0, false))
            .createMediaSource(MediaItem.fromUri(ArchiveDataSource.uri(HlsArchive.MASTER)))
    }

    override fun stop() {
        archiveSubtitles.follow(null)
        player.stop()
        player.clearMediaItems()
    }

    override fun setPaused(paused: Boolean) {
        player.playWhenReady = !paused
    }

    override fun seekTo(positionMs: Long) = player.seekTo((positionMs + leadMs).coerceAtLeast(0))

    override fun seekToLive() {
        player.seekToDefaultPosition()
        player.prepare()
    }

    private var maxHeight = 0
    private var preview = false
    private var videoOff = false
    private val main = Handler(Looper.getMainLooper())

    /** Switching the video track off and on releases the decoder; audio is not interrupted. */
    override fun restartVideo() {
        if (videoOff) return
        videoOff = true
        applyTrackLimits()
        main.postDelayed({
            videoOff = false
            applyTrackLimits()
        }, 300)
    }

    private var subtitles = false
    private val _subtitleText = MutableStateFlow("")
    /** What is said on screen now: from the stream itself on air, from [archiveSubtitles] in the archive. */
    val subtitleText: StateFlow<String> = _subtitleText.asStateFlow()

    private val archiveSubtitles = SubtitleFollower(
        scope,
        pictureMs = { progressMarker.takeIf { it > player.currentPosition } },
        onExist = { _tracks.value = _tracks.value.copy(subtitles = true) },
        onText = { _subtitleText.value = SubtitleChoice.fixText(it) },
    )

    override fun setSubtitles(on: Boolean) {
        subtitles = on
        archiveSubtitles.enabled = on
        trackSelector.parameters = trackSelector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
        if (on) chooseSubtitles(player.currentTracks)
    }

    /** Zala often lists an empty subtitle track before the real one: take the track [SubtitleChoice] picks. */
    private fun chooseSubtitles(tracks: Tracks) {
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val i = SubtitleChoice.pick(groups.map { it.getTrackFormat(0).language }) ?: return
        if (groups[i].isSelected) return
        trackSelector.parameters = trackSelector.buildUponParameters()
            .setOverrideForType(TrackSelectionOverride(groups[i].mediaTrackGroup, 0))
            .build()
    }

    private val _tracks = MutableStateFlow(StreamTracks())
    /** Sound tracks and subtitles of what is playing; empty until the stream is known. */
    val tracks: StateFlow<StreamTracks> = _tracks.asStateFlow()
    private var wantedAudio: String? = null
    private var audioApplied = false

    /** The language chosen before for the channel about to play: switched to as soon as its tracks are known. */
    fun preferAudio(language: String?) {
        wantedAudio = language
    }

    fun selectAudio(index: Int) {
        val group = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.getOrNull(index) ?: return
        trackSelector.parameters = trackSelector.buildUponParameters()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            .build()
    }

    private fun onTracks(tracks: Tracks) {
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val languages = audio.map { it.getTrackFormat(0).language }
        if (!audioApplied && audio.isNotEmpty()) {
            audioApplied = true
            // No choice yet: Russian, whatever the box's system language (ExoPlayer would follow that).
            AudioTracks.preferred(languages, wantedAudio ?: AudioTracks.DEFAULT_LANGUAGE)?.let { if (!audio[it].isSelected) return selectAudio(it) }
        }
        _tracks.value = _tracks.value.copy(
            bestHeight = bestHeight(tracks),
            audio = languages,
            selectedAudio = audio.indexOfFirst { it.isSelected }.coerceAtLeast(0),
            subtitles = _tracks.value.subtitles || tracks.groups.any { it.type == C.TRACK_TYPE_TEXT },
        )
    }

    private fun bestHeight(tracks: Tracks): Int {
        val heights = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { group ->
            (0 until group.length).filter(group::isTrackSupported).map { group.getTrackFormat(it).height }
        }.filter { it > 0 }
        return StreamTracks.bestHeight(heights, maxHeight)
    }

    override fun setMaxHeight(height: Int) {
        maxHeight = height
        _tracks.value = _tracks.value.copy(bestHeight = bestHeight(player.currentTracks))
        applyTrackLimits()
    }

    /** Small preview window: cap decoding at 1024x576 so flipping channels stays light. */
    fun setPreview(enabled: Boolean) {
        if (preview == enabled) return
        preview = enabled
        applyTrackLimits()
    }

    private fun applyTrackLimits() {
        val b = trackSelector.buildUponParameters()
        when {
            preview -> b.setMaxVideoSize(1024, minOf(576, maxHeight.takeIf { it > 0 } ?: 576)).setForceHighestSupportedBitrate(false)
            maxHeight > 0 -> b.setMaxVideoSize(Int.MAX_VALUE, maxHeight).setForceHighestSupportedBitrate(true)
            else -> b.clearVideoSizeConstraints().setForceHighestSupportedBitrate(false)
        }
        b.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, videoOff)
        trackSelector.parameters = b.build()
    }

    override val state: EngineState
        get() = when (player.playbackState) {
            Player.STATE_BUFFERING -> EngineState.BUFFERING
            Player.STATE_READY -> EngineState.READY
            Player.STATE_ENDED -> EngineState.ENDED
            else -> EngineState.IDLE
        }
    override val playWhenReady: Boolean get() = player.playWhenReady
    override val positionMs: Long get() = (player.currentPosition - leadMs).coerceAtLeast(0)
    override val durationMs: Long get() = player.duration.takeIf { it != C.TIME_UNSET }?.minus(leadMs) ?: 0
    override val progressMarker: Long
        get() {
            val tl = player.currentTimeline
            if (!tl.isEmpty) {
                tl.getWindow(player.currentMediaItemIndex, window)
                if (window.windowStartTimeMs != C.TIME_UNSET) return window.windowStartTimeMs + player.currentPosition
            }
            return player.currentPosition
        }
    override val renderedFrames: Long?
        get() {
            if (videoOff || player.surfaceSize.width == 0) return null
            val counters = player.videoDecoderCounters ?: return null
            counters.ensureUpdated()
            return counters.renderedOutputBufferCount.toLong()
        }
}

/** Video buffered before the picture starts. */
private const val START_BUFFER_MS = 1_000
