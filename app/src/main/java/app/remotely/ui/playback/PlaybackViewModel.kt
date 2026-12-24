package app.remotely.ui.playback

import app.remotely.core.tr
import app.remotely.data.store.ListMode

import app.remotely.data.api.OperatorMessage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import app.remotely.AppContainer
import app.remotely.core.ZalaTime
import app.remotely.data.api.Channel
import app.remotely.data.api.Programme
import app.remotely.data.repo.ChannelGroup
import app.remotely.data.repo.ChannelLists
import app.remotely.data.repo.EpgDay
import app.remotely.data.repo.EpgLogic
import app.remotely.data.session.NotLoggedInException
import app.remotely.data.store.Settings
import app.remotely.data.update.UpdateState
import app.remotely.data.repo.ChannelDial
import app.remotely.data.repo.ChannelNow
import app.remotely.player.ArchiveTimeline
import app.remotely.player.LivePause
import app.remotely.player.LiveResume
import app.remotely.player.AudioTracks
import app.remotely.player.Phase
import app.remotely.player.PlaybackTarget
import app.remotely.player.PlayerEvent
import app.remotely.player.SeekAccumulator
import app.remotely.player.SleepAction
import app.remotely.player.TimelinePoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class Overlay { NONE, LIST, MENU, EPG }

sealed interface Dialog {
    data class Favorite(val channel: Channel, val isFavorite: Boolean) : Dialog
    data class StartOver(val channel: Channel, val programme: Programme) : Dialog
    data object ExitArchive : Dialog
    data object ExitApp : Dialog
    data object SleepWarning : Dialog
}

data class EpgUi(
    val channel: Channel,
    val days: List<EpgDay>,
    val dayIndex: Int,
    val items: List<Programme>,
    val loading: Boolean,
    val returnTo: Overlay,
    val focused: Programme? = null,
)

data class ArchiveUi(
    val programme: Programme,
    val controlsVisible: Boolean = true,
    val positionMs: Long = 0,
    /** Wall-clock time the user is seeking to, while the jump is pending. */
    val seekTargetMs: Long? = null,
    val seekDeltaMs: Long = 0,
)

data class PlaybackUi(
    /** The operator's announcement running across the top, once. */
    val operatorMessage: OperatorMessage? = null,
    val overlay: Overlay = Overlay.NONE,
    val mode: ListMode? = null,
    /** Category code while [mode] is [ListMode.GROUP]. */
    val group: String? = null,
    /** The menu shows its second page, the list of categories. */
    val groupsOpen: Boolean = false,
    val current: Channel? = null,
    val focused: Channel? = null,
    val bannerVisible: Boolean = false,
    /** Banner opened with OK: shows the programme description too. */
    val bannerDetailed: Boolean = false,
    val now: Programme? = null,
    val next: Programme? = null,
    /** Current and following programmes of the focused channel (list overlay). */
    val focusedUpcoming: List<Programme> = emptyList(),
    val epg: EpgUi? = null,
    val archive: ArchiveUi? = null,
    val dialog: Dialog? = null,
    val toast: String? = null,
    /** Digits typed on the remote so far, «11» on the way to channel 111. */
    val dialing: String? = null,
    val channelsFailed: Boolean = false,
    val needLogin: Boolean = false,
    /** Sound off with the button on a phone; for this run only, every channel. */
    val muted: Boolean = false,
    /** Live TV on pause stepped back this far with ◀, shown on the banner. */
    val liveRewindMs: Long = 0,
)

@UnstableApi
class PlaybackViewModel(private val c: AppContainer) : ViewModel() {
    val player = c.player
    val lists: StateFlow<ChannelLists> = c.channels.lists
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChannelLists(emptyList(), emptyList(), emptyList()))
    val settings: StateFlow<Settings> = c.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, Settings())

    /** A newer version is out (or on its way): the menu marks «Настройки». */
    val updatePending: StateFlow<Boolean> = c.updates.state.map { it !is UpdateState.Idle && it !is UpdateState.Checking && it !is UpdateState.UpToDate && it !is UpdateState.CheckFailed }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _ui = MutableStateFlow(PlaybackUi())
    val ui: StateFlow<PlaybackUi> = _ui

    private var bannerJob: Job? = null
    private var previewJob: Job? = null
    private var toastJob: Job? = null
    private var controlsJob: Job? = null
    private var seekJob: Job? = null
    private var epgJob: Job? = null
    private val seek = SeekAccumulator()
    private var timeline: List<Programme> = emptyList()
    private var timelineJob: Job? = null

    init {
        // The stream was opened again (a reconnect, the app back from the background): it plays at the live edge.
        viewModelScope.launch {
            player.state.map { it.phase }.distinctUntilChanged().collect { if (it == Phase.CONNECTING || it == Phase.RECONNECTING) liveBehind = false }
        }
        viewModelScope.launch {
            c.channels.loadCached()
            loadChannels()
        }
        viewModelScope.launch {
            val s = c.settings.settings.first()
            _ui.update { if (it.mode == null) it.copy(mode = s.listMode, group = s.listGroup) else it }
        }
        viewModelScope.launch {
            val l = lists.first { it.all.isNotEmpty() }
            // From the store, not [settings]: that one starts with defaults and may not have the saved channel yet.
            val s = c.settings.settings.first()
            val start = l.all.firstOrNull { it.code == s.lastChannel } ?: l.favorites.firstOrNull() ?: l.all.first()
            if (_ui.value.current == null) switchTo(start)
        }
        viewModelScope.launch { player.events.collect(::onPlayerEvent) }
        viewModelScope.launch {
            // After the first channel has settled: the announcement is not the first thing to read.
            delay(OPERATOR_MESSAGE_DELAY_MS)
            val m = runCatching { c.operatorMessages.forStart() }.onFailure { c.log.add("Сообщение оператора: ${it.javaClass.simpleName}") }.getOrNull()
            if (m != null) {
                c.log.add("Сообщение оператора: показываю")
                _ui.update { it.copy(operatorMessage = m) }
            }
        }
        viewModelScope.launch {
            while (isActive) {
                delay(1_000)
                when (c.sleep.tick(nowMs(), player.state.value.phase == Phase.BLACKOUT, breakStopMinutes())) {
                    SleepAction.WARN -> if (_ui.value.dialog == null) _ui.update { it.copy(dialog = Dialog.SleepWarning) }
                    SleepAction.STOP -> sleepNow()
                    SleepAction.NONE -> {}
                }
            }
        }
        // Each new version is announced once, with a short toast after the picture has started.
        viewModelScope.launch {
            c.updates.state.collect { s ->
                val st = c.settings.settings.first()
                if (s !is UpdateState.Available || !st.autoCheckUpdates || st.announcedUpdate == s.release.version) return@collect
                _ui.first { it.current != null }
                delay(8_000)
                toast(tr("Доступна версия ${s.release.version}: Меню → Настройки", "Даступная версія ${s.release.version}: Меню → Налады", "Version ${s.release.version} is out: Menu → Settings"))
                c.settings.update { it.copy(announcedUpdate = s.release.version) }
            }
        }
        viewModelScope.launch {
            while (isActive) {
                delay(30 * 60_000)
                runCatching { c.channels.refresh() }
                runCatching { c.channels.refreshGroups() }
            }
        }
        // The open list keeps up with the clock: a programme that has ended gives way to the next one.
        viewModelScope.launch {
            var lastRefreshMs = 0L
            while (isActive) {
                delay(LIST_CLOCK_MS)
                val u = _ui.value
                if (u.overlay != Overlay.LIST && u.overlay != Overlay.MENU) continue
                val now = nowMs()
                val f = u.focused
                if (f != null && ChannelNow.ended(u.focusedUpcoming, now)) loadUpcoming(f)
                if (ChannelNow.outdated(lists.value.all, now) && now - lastRefreshMs >= LIST_REFRESH_MS) {
                    lastRefreshMs = now
                    runCatching { c.channels.refresh() }
                }
            }
        }
    }

    private suspend fun loadChannels() {
        val delays = listOf(2_000L, 4_000, 8_000, 16_000, 30_000)
        for (attempt in 0..delays.size) {
            try {
                c.channels.refresh()
                c.epg.refreshDepth()
                _ui.update { it.copy(channelsFailed = false) }
                viewModelScope.launch { runCatching { c.channels.refreshGroups() }.onFailure { c.log.add("Категории: ${it.javaClass.simpleName}") } }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotLoggedInException) {
                _ui.update { it.copy(needLogin = true) }
                return
            } catch (e: Exception) {
                c.log.add("Каналы: ${e.javaClass.simpleName}")
                if (lists.value.all.isNotEmpty()) return // cached list is good enough; refresh later
                if (attempt < delays.size) delay(delays[attempt])
            }
        }
        _ui.update { it.copy(channelsFailed = true) }
    }

    fun retryChannels() {
        _ui.update { it.copy(channelsFailed = false) }
        viewModelScope.launch { loadChannels() }
    }

    fun retryPlayer() = player.retry()

    // ---- channel lists ----

    private fun mode(): ListMode = _ui.value.mode ?: if (lists.value.favorites.isNotEmpty()) ListMode.FAVORITES else ListMode.ALL

    private fun group(): ChannelGroup? = lists.value.groups.firstOrNull { it.code == _ui.value.group }

    fun activeList(): List<Channel> {
        val l = lists.value
        return when (currentMode()) {
            ListMode.FAVORITES -> l.favorites
            ListMode.GROUP -> group()?.channels ?: l.all
            ListMode.ALL -> l.all
        }
    }

    /** The mode actually shown: an empty favourites list or a vanished category falls back to all channels. */
    fun currentMode(): ListMode = when (mode()) {
        ListMode.FAVORITES -> if (lists.value.favorites.isNotEmpty()) ListMode.FAVORITES else ListMode.ALL
        ListMode.GROUP -> if (group() != null) ListMode.GROUP else ListMode.ALL
        ListMode.ALL -> ListMode.ALL
    }

    /** Category code of the list on screen, or null. */
    fun currentGroup(): String? = if (currentMode() == ListMode.GROUP) _ui.value.group else null

    fun listTitle(): String = when (currentMode()) {
        ListMode.FAVORITES -> tr("★ Избранное", "★ Абранае", "★ Favourites")
        ListMode.GROUP -> group()?.name ?: tr("Все каналы", "Усе каналы", "All channels")
        ListMode.ALL -> tr("Все каналы", "Усе каналы", "All channels")
    }

    // ---- live ----

    fun switchTo(ch: Channel) {
        resumeJob?.cancel()
        resetLivePause()
        archiveFromLive = false
        exitArchiveState()
        _ui.update { it.copy(current = ch, now = null, next = null) }
        player.play(PlaybackTarget.Live(ch))
        viewModelScope.launch { c.settings.update { it.copy(lastChannel = ch.code) } }
        showBanner()
    }

    private var zapJob: Job? = null
    private var lastStepMs = 0L

    /**
     * ↑/↓ in fullscreen. The banner follows every press at once. A single press opens the stream at
     * once too; while presses follow each other the stream waits until they stop, so fast zapping
     * does not open a stream per channel and does not stall the UI.
     */
    fun stepChannel(delta: Int, isRepeat: Boolean = false) {
        val now = c.clock.nowMs()
        if (isRepeat && now - lastStepMs < ZAP_REPEAT_MS) return
        val burst = isRepeat || now - lastStepMs < ZAP_BURST_MS
        lastStepMs = now
        val list = activeList()
        if (list.isEmpty()) return
        val idx = list.indexOfFirst { it.code == _ui.value.current?.code }
        val next = list[((if (idx < 0) 0 else idx + delta) % list.size + list.size) % list.size]
        _ui.update { it.copy(current = next, now = null, next = null) }
        showBanner()
        zapJob?.cancel()
        zapJob = viewModelScope.launch {
            if (burst) delay(ZAP_SETTLE_MS)
            switchTo(next)
        }
    }

    /** [detailed]: with the programme description, and kept longer so there is time to read it. */
    fun showBanner(detailed: Boolean = false) {
        val ch = _ui.value.current ?: return
        _ui.update { it.copy(bannerVisible = true, bannerDetailed = detailed) }
        bannerJob?.cancel()
        bannerJob = viewModelScope.launch {
            val started = c.clock.nowMs()
            loadNowNext(ch)?.let { (n, x) -> _ui.update { u -> if (u.current?.code == ch.code) u.copy(now = n, next = x) else u } }
            delay(((if (detailed) DETAILED_BANNER_MS else BANNER_MS) - (c.clock.nowMs() - started)).coerceAtLeast(1_000))
            // Live TV on pause: the banner with its ▶ stays, so it is clear why the picture stands.
            if (!livePaused()) hideBanner()
        }
    }

    // ---- pause on air: held OK, ⏯, the phone's button; ◀ on pause steps back ----

    private val livePause = LivePause(LIVE_REWIND_STEP_MS, LIVE_WINDOW_MARGIN_MS, LIVE_RESUME_FROM_BUFFER_MS)
    /** Going on after a pause through the archive: the guide is being asked for. A newer press cancels it. */
    private var resumeJob: Job? = null
    /** Live TV goes on behind its edge after a pause or ◀: Back jumps to the edge. */
    private var liveBehind = false
    private var lastRewindMs = 0L

    fun toggleMute() = _ui.update { it.copy(muted = !it.muted) }

    private fun resetLivePause() {
        livePause.reset()
        liveBehind = false
        _ui.update { if (it.liveRewindMs == 0L) it else it.copy(liveRewindMs = 0) }
    }

    /** The earliest moment the channel's archive keeps; null when it keeps none. */
    private fun oldestArchiveMs(ch: Channel): Long? = if (ch.hasArchive) c.clock.nowMs() - c.epg.depthFor(ch) else null

    /**
     * ⏸ / ▶ on air and in the archive. In the archive it is the usual pause. On air the picture stops at once and
     * the stream stops loading once its buffer is full, so the pause costs no traffic. After a short pause the
     * picture goes on from the buffer; after a longer one, or after ◀, the programme goes on from that moment
     * through the archive, or live if the channel keeps no archive.
     */
    fun togglePlayPause() {
        if (_ui.value.archive != null) { togglePause(); return }
        val ch = _ui.value.current ?: return
        // Not standing any more (the stream was reopened, say after the app came back): this press pauses again.
        resumeJob?.cancel()
        if (livePause.pausedAtMs == null || !player.state.value.paused) {
            livePause.pause(c.clock.nowMs(), player.livePictureMs, player.positionMs)
            _ui.update { it.copy(liveRewindMs = 0) }
            player.setPaused(true)
            showBanner()
            return
        }
        goOnAfterPause(ch, livePause.resume(c.clock.nowMs(), hasArchive = oldestArchiveMs(ch) != null))
    }

    /** OK held on air: pause, or go on when already standing. */
    fun liveHoldOk() = togglePlayPause()

    /**
     * ◀ on pause on air: [LIVE_REWIND_STEP_MS] further back, and once the presses stop it goes on from there.
     * ⏪ while playing pauses and jumps back at once. Held, a step at most every [ZAP_REPEAT_MS].
     */
    fun liveRewind(isRepeat: Boolean = false) {
        val ch = _ui.value.current ?: return
        val now = c.clock.nowMs()
        if (isRepeat && now - lastRewindMs < ZAP_REPEAT_MS) return
        lastRewindMs = now
        val oldest = oldestArchiveMs(ch)
        if (oldest == null) {
            if (!isRepeat) toast(tr("У этого канала нет архива", "У гэтага канала няма архіва", "This channel keeps no archive"))
            return
        }
        if (livePaused()) {
            livePause.rewind(oldest)
            _ui.update { it.copy(liveRewindMs = livePause.rewindMs) }
            showBanner()
            showRewoundFrame(ch)
            return
        }
        livePause.pause(now, player.livePictureMs, player.positionMs)
        livePause.rewind(oldest)
        goOnAfterPause(ch, livePause.resume(now, hasArchive = true))
    }

    /**
     * On pause the picture follows ◀: inside the live stream's window it moves at once. Once the presses stop
     * it goes on by itself from there, live or through the archive, with no OK to press.
     */
    private fun showRewoundFrame(ch: Channel) {
        resumeJob?.cancel()
        (livePause.preview(c.clock.nowMs()) as? LiveResume.InLive)?.let { player.seekTo(it.positionMs) }
        resumeJob = viewModelScope.launch {
            delay(REWIND_SETTLE_MS)
            goOnAfterPause(ch, livePause.resume(c.clock.nowMs(), hasArchive = true))
        }
    }

    private fun goOnAfterPause(ch: Channel, how: LiveResume) {
        _ui.update { it.copy(liveRewindMs = 0) }
        when (how) {
            LiveResume.FromBuffer -> { liveBehind = true; player.setPaused(false); showBanner() }
            is LiveResume.InLive -> { liveBehind = true; player.seekTo(how.positionMs); player.setPaused(false); showBanner() }
            LiveResume.Live -> switchTo(ch)
            is LiveResume.FromArchive -> {
                resumeJob?.cancel()
                resumeJob = viewModelScope.launch { openArchiveAt(ch, how.wallMs) }
            }
        }
    }

    /** The archive from [at], wall clock of the picture. */
    private suspend fun openArchiveAt(ch: Channel, at: Long) {
        // The guide around the moment; a network blip gets one more try before giving up on it.
        val guide = runCatching { c.epg.around(ch.code, at) }.getOrNull()
            ?: run { delay(1_000); runCatching { c.epg.around(ch.code, at) }.getOrNull() }
        val tl = ArchiveTimeline(guide.orEmpty(), c.clock.nowMs(), c.epg.depthFor(ch))
        when (val r = tl.playableFrom(at)) {
            is TimelinePoint.InProgramme -> playArchive(ch, r.programme, r.offsetMs, continued = true, fromLive = true)
            TimelinePoint.Live -> {
                toast(tr("Этого места нет в архиве — прямой эфир", "Гэтага месца няма ў архіве — прамы эфір", "This moment is not in the archive — live TV"))
                switchTo(ch)
            }
        }
    }

    /** Live TV stands on pause. */
    fun livePaused(): Boolean = livePause.pausedAtMs != null && player.state.value.paused

    fun hideBanner() {
        bannerJob?.cancel()
        _ui.update { it.copy(bannerVisible = false, bannerDetailed = false) }
    }

    /** The next sound track of the channel on screen; the choice is remembered for that channel. */
    fun cycleAudio() {
        val t = c.engine.tracks.value
        if (t.audio.size < 2) return
        val next = AudioTracks.next(t.audio.size, t.selectedAudio)
        c.engine.selectAudio(next)
        val code = player.state.value.target?.channel?.code ?: return
        val language = t.audio[next]
        viewModelScope.launch {
            c.settings.update { s -> s.copy(audio = if (language == null) s.audio - code else s.audio + (code to language)) }
        }
        toast(tr("Звук", "Гук", "Sound") + ": " + AudioTracks.name(language, next))
        // The description stays up while the sound is being chosen.
        if (_ui.value.bannerVisible && _ui.value.bannerDetailed) showBanner(detailed = true)
    }

    /** Subtitles on or off while watching (the same switch as in Настройки, so it is kept). */
    fun toggleSubtitles() {
        val on = !settings.value.subtitles
        viewModelScope.launch { c.settings.update { it.copy(subtitles = on) } }
        toast(if (on) tr("Субтитры включены", "Субтытры ўключаны", "Subtitles on") else tr("Субтитры выключены", "Субтытры выключаны", "Subtitles off"))
        if (_ui.value.bannerVisible && _ui.value.bannerDetailed) showBanner(detailed = true)
    }

    private var dialJob: Job? = null

    /**
     * A digit key: the number of a channel as the list shows it. It switches as soon as no longer number is possible,
     * otherwise after a short pause, as on a TV.
     */
    fun dialDigit(d: Int) {
        val count = lists.value.all.size
        if (count == 0) return
        val typed = ((_ui.value.dialing ?: "") + d).trimStart('0').ifEmpty { return }
        _ui.update { it.copy(dialing = typed) }
        dialJob?.cancel()
        if (typed.length >= count.toString().length) dialNow()
        else dialJob = viewModelScope.launch { delay(DIAL_WAIT_MS); dialNow() }
    }

    private fun dialNow() {
        val typed = _ui.value.dialing ?: return
        dialJob?.cancel()
        _ui.update { it.copy(dialing = null) }
        val ch = ChannelDial.channel(lists.value.all, typed)
        if (ch == null) { toast(tr("Канала $typed нет", "Канала $typed няма", "No channel $typed")); return }
        previewJob?.cancel()
        _ui.update { it.copy(overlay = Overlay.NONE) }
        if (ch.code == _ui.value.current?.code && _ui.value.archive == null) showBanner() else switchTo(ch)
    }

    /** OK in fullscreen: first the programme with its description, OK again opens the channel list. */
    fun onOk() {
        val u = _ui.value
        if (u.bannerVisible && u.bannerDetailed) openList() else showBanner(detailed = true)
    }

    private suspend fun loadNowNext(ch: Channel): Pair<Programme?, Programme?>? = runCatching {
        val now = c.clock.nowMs()
        val list = c.epg.day(ch.code, ZalaTime.localDate(now)) + runCatching { c.epg.day(ch.code, ZalaTime.localDate(now).plusDays(1)) }.getOrDefault(emptyList())
        EpgLogic.current(list, now) to EpgLogic.next(list, now)
    }.getOrNull()

    // ---- list overlay ----

    fun openList() {
        bannerJob?.cancel()
        _ui.update { it.copy(overlay = Overlay.LIST, focused = it.current, focusedUpcoming = emptyList(), bannerVisible = false, bannerDetailed = false) }
        _ui.value.current?.let(::loadUpcoming)
        viewModelScope.launch { runCatching { c.channels.refresh() } }
    }

    private var upcomingJob: Job? = null

    /** Programme under the preview: short debounce so fast scrolling does not fetch every channel. */
    private fun loadUpcoming(ch: Channel) {
        upcomingJob?.cancel()
        upcomingJob = viewModelScope.launch {
            delay(250)
            val list = runCatching {
                val now = c.clock.nowMs()
                val today = ZalaTime.localDate(now)
                val all = c.epg.day(ch.code, today) + runCatching { c.epg.day(ch.code, today.plusDays(1)) }.getOrDefault(emptyList())
                EpgLogic.upcoming(all, now)
            }.getOrDefault(emptyList())
            _ui.update { u -> if (u.focused?.code == ch.code) u.copy(focusedUpcoming = list) else u }
        }
    }

    fun onListFocus(ch: Channel) {
        if (_ui.value.focused?.code == ch.code && _ui.value.overlay == Overlay.LIST) return
        _ui.update { it.copy(focused = ch, focusedUpcoming = emptyList()) }
        loadUpcoming(ch)
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            delay(PREVIEW_SETTLE_MS)
            val t = player.state.value.target
            if (_ui.value.overlay == Overlay.LIST && (t !is PlaybackTarget.Live || t.channel.code != ch.code)) {
                player.play(PlaybackTarget.Live(ch))
            }
        }
    }

    fun onListSelect(ch: Channel) {
        previewJob?.cancel()
        _ui.update { it.copy(overlay = Overlay.NONE) }
        val t = player.state.value.target
        if (t is PlaybackTarget.Live && t.channel.code == ch.code && _ui.value.archive == null) {
            _ui.update { it.copy(current = ch) }
            viewModelScope.launch { c.settings.update { it.copy(lastChannel = ch.code) } }
            showBanner()
        } else {
            switchTo(ch)
        }
    }

    fun closeOverlays() {
        previewJob?.cancel()
        val cur = _ui.value.current
        _ui.update { it.copy(overlay = Overlay.NONE, epg = null, groupsOpen = false) }
        val t = player.state.value.target
        if (cur != null && _ui.value.archive == null && (t !is PlaybackTarget.Live || t.channel.code != cur.code)) {
            player.play(PlaybackTarget.Live(cur))
        }
    }

    /** The account's money, shown in the menu. */
    val balance = c.account.balance

    fun openMenu() {
        _ui.update { it.copy(overlay = Overlay.MENU, groupsOpen = false) }
        if (settings.value.showBalance) viewModelScope.launch { c.account.refreshBalance() }
    }

    fun closeMenu() = _ui.update { it.copy(overlay = Overlay.LIST, groupsOpen = false) }

    fun openGroups() = _ui.update { it.copy(groupsOpen = true) }

    /** Menu item under focus: [MENU_CATEGORIES], a category code, or null. */
    var menuFocus: String? = null

    /** → in the menu goes one step deeper: into the categories, into the focused category, else back to the list. */
    fun menuRight() {
        val f = menuFocus
        when {
            !_ui.value.groupsOpen && f == MENU_CATEGORIES -> openGroups()
            _ui.value.groupsOpen && f != null && lists.value.groups.any { it.code == f } -> selectGroup(f)
            else -> closeMenu()
        }
    }

    fun closeGroups() = _ui.update { it.copy(groupsOpen = false) }

    /** Leaving to settings: come back to plain fullscreen on the current channel. */
    fun resetOverlays() {
        previewJob?.cancel()
        _ui.update { it.copy(overlay = Overlay.NONE, epg = null, dialog = null, focused = it.current, groupsOpen = false) }
        val cur = _ui.value.current
        val t = player.state.value.target
        if (cur != null && _ui.value.archive == null && t is PlaybackTarget.Live && t.channel.code != cur.code) {
            player.play(PlaybackTarget.Live(cur))
        }
    }

    fun selectMode(m: ListMode) = showList(m, null)

    fun selectGroup(code: String) = showList(ListMode.GROUP, code)

    /** The choice is kept for the next start too. */
    private fun showList(m: ListMode, group: String?) {
        _ui.update { it.copy(mode = m, group = group, overlay = Overlay.LIST, groupsOpen = false) }
        viewModelScope.launch { c.settings.update { it.copy(listMode = m, listGroup = group) } }
    }

    fun askFavorite(ch: Channel) {
        val fav = settings.value.favorites.contains(ch.code)
        _ui.update { it.copy(dialog = Dialog.Favorite(ch, fav)) }
    }

    fun toggleFavorite(ch: Channel) {
        dismissDialog()
        viewModelScope.launch {
            c.settings.update {
                if (ch.code in it.favorites) it.copy(favorites = it.favorites - ch.code) else it.copy(favorites = it.favorites + ch.code)
            }
            val nowFav = ch.code in settings.value.favorites
            toast(if (nowFav) tr("★ ${ch.name} — в избранном", "★ ${ch.name} — у абраным", "★ ${ch.name} added to favourites") else tr("${ch.name} убран из избранного", "${ch.name} прыбраны з абранага", "${ch.name} removed from favourites"))
        }
    }

    // ---- EPG ----

    fun openEpg(ch: Channel) {
        val now = c.clock.nowMs()
        val days = EpgLogic.days(now, c.epg.depthMs)
        val today = days.indexOfFirst { it.date == ZalaTime.localDate(now) }.coerceAtLeast(0)
        val returnTo = if (_ui.value.overlay == Overlay.LIST) Overlay.LIST else Overlay.NONE
        bannerJob?.cancel()
        _ui.update { it.copy(overlay = Overlay.EPG, bannerVisible = false, bannerDetailed = false, epg = EpgUi(ch, days, today, emptyList(), true, returnTo)) }
        loadEpgDay()
    }

    fun epgDay(delta: Int) {
        val e = _ui.value.epg ?: return
        val i = (e.dayIndex + delta).coerceIn(0, e.days.lastIndex)
        if (i == e.dayIndex) return
        _ui.update { it.copy(epg = e.copy(dayIndex = i, items = emptyList(), loading = true, focused = null)) }
        loadEpgDay()
    }

    private fun loadEpgDay() {
        val e = _ui.value.epg ?: return
        epgJob?.cancel()
        epgJob = viewModelScope.launch {
            val items = runCatching { c.epg.day(e.channel.code, e.days[e.dayIndex].date) }.getOrElse {
                c.log.add("Программа: ${it.javaClass.simpleName}")
                emptyList()
            }
            _ui.update { u -> u.epg?.let { cur -> if (cur.dayIndex == e.dayIndex) u.copy(epg = cur.copy(items = items, loading = false)) else u } ?: u }
        }
    }

    fun onEpgFocus(p: Programme) = _ui.update { u -> u.copy(epg = u.epg?.copy(focused = p)) }

    fun canRecord(ch: Channel, p: Programme) = EpgLogic.canPlayRecording(p, ch, c.clock.nowMs(), c.epg.depthFor(ch))

    fun onEpgSelect(p: Programme) {
        val e = _ui.value.epg ?: return
        val now = c.clock.nowMs()
        when {
            p.startMs > now -> toast(tr("Передача ещё не началась", "Перадача яшчэ не пачалася", "The programme has not started yet"))
            now < p.endMs -> if (canRecord(e.channel, p)) _ui.update { it.copy(dialog = Dialog.StartOver(e.channel, p)) }
            else { _ui.update { it.copy(overlay = Overlay.NONE, epg = null) }; switchTo(e.channel) }
            canRecord(e.channel, p) -> playArchive(e.channel, p, 0)
            else -> toast(tr("Нет в архиве", "Няма ў архіве", "Not in the archive"))
        }
    }

    fun epgBack() {
        val e = _ui.value.epg
        if (e?.returnTo == Overlay.LIST) _ui.update { it.copy(overlay = Overlay.LIST, epg = null) } else closeOverlays()
    }

    fun watchLiveFromDialog(ch: Channel) {
        dismissDialog()
        _ui.update { it.copy(overlay = Overlay.NONE, epg = null) }
        switchTo(ch)
    }

    // ---- archive ----

    /** The recording on screen was reached by playing or seeking on, not picked in the programme list. */
    private var continuedRecording = false

    /**
     * The recording on screen was reached from live TV by a pause or ◀ (and perhaps seeking on from there):
     * Back goes straight on air, without asking.
     */
    private var archiveFromLive = false

    fun playArchive(ch: Channel, p: Programme, offsetMs: Long, continued: Boolean = false, fromLive: Boolean = false) {
        resetLivePause()
        continuedRecording = continued
        archiveFromLive = fromLive || (continued && archiveFromLive && _ui.value.archive != null)
        dismissDialog()
        previewJob?.cancel()
        seek.cancel()
        _ui.update { it.copy(overlay = Overlay.NONE, epg = null, current = ch, bannerVisible = false, archive = ArchiveUi(p, positionMs = offsetMs)) }
        player.play(PlaybackTarget.Archive(ch, p, offsetMs))
        showControls()
        loadTimeline(ch, p)
        ensureArchiveTicker()
    }

    /**
     * The guide around [p]. Until it comes the old one serves only if [p] is in it: a seek must not look for its
     * place among another channel's programmes.
     */
    private fun loadTimeline(ch: Channel, p: Programme) {
        if (p !in timeline) timeline = emptyList()
        timelineJob?.cancel()
        timelineJob = viewModelScope.launch {
            timeline = runCatching { c.epg.around(ch.code, p.startMs) }.getOrElse { if (it is CancellationException) throw it else listOf(p) }
        }
    }

    private fun exitArchiveState() {
        seek.cancel()
        seekJob?.cancel()
        controlsJob?.cancel()
        _ui.update { it.copy(archive = null) }
    }

    fun backToLive() {
        val ch = _ui.value.current ?: return
        dismissDialog()
        switchTo(ch)
    }

    fun togglePause() {
        val paused = !player.state.value.paused
        player.setPaused(paused)
        showControls(autoHide = !paused)
    }

    /** ↑ ↓ in the archive: the next or previous programme, the way they switch channels on air. */
    fun stepProgramme(direction: Int) {
        val a = _ui.value.archive ?: return
        val ch = _ui.value.current ?: return
        // The guide around the new programme is still loading: wait rather than say there is nothing.
        if (timeline.none { it.code == a.programme.code && it.startMs == a.programme.startMs }) return
        val tl = ArchiveTimeline(timeline, c.clock.nowMs(), c.epg.depthFor(ch))
        val target = if (direction > 0) tl.next(a.programme) else tl.previous(a.programme)
        when {
            target != null -> playArchive(ch, target, 0, fromLive = archiveFromLive)
            direction > 0 -> { toast(tr("Дальше — прямой эфир", "Далей — прамы эфір", "Next is live TV")); switchTo(ch) }
            else -> toast(tr("Раньше архив не хранит", "Раней архіў не захоўвае", "The archive goes no further back"))
        }
    }

    fun seekPress(direction: Int, big: Boolean, isRepeat: Boolean) {
        val a = _ui.value.archive ?: return
        seek.press(direction, big, isRepeat, c.clock.nowMs())
        val target = seekWall(a.programme, seek.pendingMs)
        _ui.update { it.copy(archive = a.copy(seekTargetMs = target, seekDeltaMs = seek.pendingMs)) }
        showControls()
    }

    /** Touch seek on the progress bar: [fraction] of the programme; [commit] when the finger lifts. */
    fun seekToFraction(fraction: Float, commit: Boolean) {
        val a = _ui.value.archive ?: return
        val p = a.programme
        seek.cancel()
        val target = p.startMs + ((p.endMs - p.startMs) * fraction.coerceIn(0f, 1f)).toLong()
        val delta = target - (p.startMs + player.positionMs)
        _ui.update { it.copy(archive = a.copy(seekTargetMs = target, seekDeltaMs = delta)) }
        showControls(autoHide = commit)
        if (commit) applySeek(delta)
    }

    private fun ensureArchiveTicker() {
        if (seekJob?.isActive == true) return
        seekJob = viewModelScope.launch {
            while (isActive && _ui.value.archive != null) {
                delay(100)
                seek.takeIfSettled(c.clock.nowMs())?.let { applySeek(it) }
                _ui.update { u -> u.archive?.let { a -> u.copy(archive = a.copy(positionMs = if (a.seekTargetMs == null) player.positionMs else a.positionMs)) } ?: u }
            }
        }
    }

    /**
     * Where a seek by [deltaMs] lands, wall clock. Back past the start stops at the start of the programme;
     * only from its very start does it go on into the previous one.
     */
    private fun seekWall(p: Programme, deltaMs: Long): Long {
        val wall = p.startMs + player.positionMs + deltaMs
        return if (wall < p.startMs && player.positionMs > AT_START_MS) p.startMs else wall
    }

    private fun applySeek(deltaMs: Long) {
        val a = _ui.value.archive ?: return
        val ch = _ui.value.current ?: return
        val wall = seekWall(a.programme, deltaMs)
        val tl = ArchiveTimeline(timeline.ifEmpty { listOf(a.programme) }, c.clock.nowMs(), c.epg.depthFor(ch))
        when (val r = tl.resolve(wall)) {
            is TimelinePoint.InProgramme ->
                if (r.programme.code == a.programme.code && r.programme.startMs == a.programme.startMs &&
                    r.programme.startMs + r.offsetMs > player.coveredUntilMs - SNAPSHOT_SEEK_MARGIN_MS && player.coveredUntilMs < r.programme.endMs
                ) {
                    // Opened on air: the recording ends where the programme was then. Ask for it again, longer.
                    playArchive(ch, r.programme, r.offsetMs, continued = true)
                } else if (r.programme.code == a.programme.code && r.programme.startMs == a.programme.startMs) {
                    player.seekTo(r.offsetMs)
                    // A seek on pause goes on from the new place: looking for a moment needs no OK after every jump.
                    player.setPaused(false)
                    _ui.update { it.copy(archive = a.copy(seekTargetMs = null, seekDeltaMs = 0, positionMs = r.offsetMs)) }
                    showControls()
                } else {
                    playArchive(ch, r.programme, r.offsetMs, continued = true)
                }
            TimelinePoint.Live -> {
                toast(tr("Прямой эфир", "Прамы эфір", "Live TV"))
                switchTo(ch)
            }
        }
    }

    fun showControls(autoHide: Boolean = true) {
        _ui.update { u -> u.archive?.let { u.copy(archive = it.copy(controlsVisible = true)) } ?: u }
        controlsJob?.cancel()
        if (!autoHide) return
        controlsJob = viewModelScope.launch {
            delay(5_000)
            while (seek.active) delay(500)
            if (!player.state.value.paused) _ui.update { u -> u.archive?.let { u.copy(archive = it.copy(controlsVisible = false)) } ?: u }
        }
    }

    private fun onPlayerEvent(e: PlayerEvent) {
        when (e) {
            is PlayerEvent.RecordingEnded -> {
                val p = e.target.programme
                val now = c.clock.nowMs()
                val tl = ArchiveTimeline(timeline.ifEmpty { listOf(p) }, now, c.epg.depthFor(e.target.channel))
                // Zala's recording broke off before the programme did (not just the part that was there when opened on air).
                val cut = p.endMs <= now && e.positionMs < p.endMs - p.startMs - CUT_MARGIN_MS && !tl.ranOut(p, e.positionMs, e.coveredUntilMs)
                when (val r = tl.onEnded(p, e.positionMs, e.coveredUntilMs)) {
                    is TimelinePoint.InProgramme -> {
                        if (cut) toast(tr("В архиве обрыв — следующая передача", "У архіве абрыў — наступная перадача", "The recording breaks off — next programme"))
                        playArchive(e.target.channel, r.programme, r.offsetMs, continued = true)
                    }
                    TimelinePoint.Live -> {
                        if (now - (p.startMs + e.positionMs) > CUT_MARGIN_MS) toast(tr("Дальше архива нет — прямой эфир", "Далей архіва няма — прамы эфір", "No more recording — live TV"))
                        switchTo(e.target.channel)
                    }
                }
            }
            is PlayerEvent.RecordingUnavailable -> {
                val p = e.target.programme
                // Code 98: the whole channel is blocked (not in the subscription) — the next programme would fail too.
                val blocked = e.code == "98"
                val next = if (!blocked && continuedRecording) ArchiveTimeline(timeline.ifEmpty { listOf(p) }, c.clock.nowMs(), c.epg.depthFor(e.target.channel)).next(p) else null
                when {
                    blocked -> { toast(tr("Архив этого канала недоступен по подписке", "Архіў гэтага канала недаступны па падпісцы", "The archive of this channel is not in your subscription")); switchTo(e.target.channel) }
                    next != null -> { toast(tr("«${p.title}» нет в архиве — следующая передача", "«${p.title}» няма ў архіве — наступная перадача", "«${p.title}» is not in the archive — next programme")); playArchive(e.target.channel, next, 0, continued = true) }
                    else -> { toast(tr("Нет в архиве", "Няма ў архіве", "Not in the archive")); switchTo(e.target.channel) }
                }
            }
        }
    }

    // ---- back / dialogs / toast ----

    /**
     * Back walks outwards: fullscreen → channel list → menu → fullscreen again (from the categories page:
     * back to the menu first). It never leaves the app:
     * that takes «Выход» in the menu, so pressing Back a few times while browsing does not ask to quit.
     */
    fun onBack() {
        val u = _ui.value
        when {
            u.dialog != null -> dismissDialog()
            u.overlay == Overlay.EPG -> epgBack()
            u.overlay == Overlay.MENU && u.groupsOpen -> closeGroups()
            u.overlay == Overlay.MENU -> closeOverlays()
            u.overlay == Overlay.LIST -> openMenu()
            // A short way round from live TV (pause, ◀): straight back on air. A recording picked in the guide asks first.
            u.archive != null && archiveFromLive -> { toast(tr("Прямой эфир", "Прамы эфір", "Live TV")); backToLive() }
            u.archive != null -> _ui.update { it.copy(dialog = Dialog.ExitArchive) }
            liveBehind -> { resetLivePause(); player.seekToLiveEdge(); toast(tr("Прямой эфир", "Прамы эфір", "Live TV")); showBanner() }
            u.bannerVisible && u.bannerDetailed -> hideBanner()
            else -> openList()
        }
    }

    fun askExit() = _ui.update { it.copy(dialog = Dialog.ExitApp) }

    fun dismissDialog() = _ui.update { it.copy(dialog = null) }

    fun operatorMessageDone() {
        val m = _ui.value.operatorMessage ?: return
        _ui.update { it.copy(operatorMessage = null) }
        viewModelScope.launch { c.operatorMessages.shown(m) }
    }

    private suspend fun breakStopMinutes() = c.settings.settings.first().breakStopMinutes

    /** «Смотреть ещё» in the sleep warning. */
    fun extendSleep() {
        dismissDialog()
        viewModelScope.launch { c.sleep.extend(nowMs(), breakStopMinutes()) }
    }

    fun sleepNow() {
        _ui.update { if (it.dialog == Dialog.SleepWarning) it.copy(dialog = null) else it }
        player.sleep()
    }

    fun toast(text: String) {
        _ui.update { it.copy(toast = text) }
        toastJob?.cancel()
        toastJob = viewModelScope.launch {
            delay(3_000)
            _ui.update { it.copy(toast = null) }
        }
    }

    fun nowMs() = c.clock.nowMs()

    companion object {
        const val ZAP_SETTLE_MS = 300L
        /** Time to type the next digit of a channel number. */
        const val DIAL_WAIT_MS = 2_000L
        const val ZAP_REPEAT_MS = 250L
        /** The list opens the focused channel once the cursor rests this long. */
        const val PREVIEW_SETTLE_MS = 600L
        /** A press this soon after the previous one is zapping through: the stream waits for the presses to stop. */
        const val ZAP_BURST_MS = 600L
        const val BANNER_MS = 5_000L
        /** When the stream does not tell the picture's time: a shorter pause goes on from the buffer, a longer one through the archive. */
        const val LIVE_RESUME_FROM_BUFFER_MS = 30_000L
        /** ◀ on pause on air goes back this far a press. */
        const val LIVE_REWIND_STEP_MS = 30_000L
        /** ◀ on pause: live TV goes on from the new place once the presses stop this long. */
        const val REWIND_SETTLE_MS = 1_000L
        /** A moment this far inside the live stream's window is still played from it; nearer its start, from the archive. */
        const val LIVE_WINDOW_MARGIN_MS = 10_000L
        const val DETAILED_BANNER_MS = 10_000L
        /** A recording this much shorter than its programme was cut by the server. */
        const val CUT_MARGIN_MS = 60_000L
        /** Within this of the start, ← goes on into the previous programme instead of stopping at the start. */
        const val AT_START_MS = 10_000L
        /** A seek this close to the end of a recording opened on air asks for the recording again. */
        const val SNAPSHOT_SEEK_MARGIN_MS = 15_000L
        /** How often the open list looks for programmes that have ended. */
        const val LIST_CLOCK_MS = 30_000L
        /** The channel list is asked again at most this often while it shows ended programmes. */
        const val LIST_REFRESH_MS = 3 * 60_000L
    }
}

private const val OPERATOR_MESSAGE_DELAY_MS = 6_000L
