package app.remotely.ui.playback

import app.remotely.core.tr

import android.view.ViewGroup
import android.app.Activity
import android.view.LayoutInflater
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import app.remotely.R
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay
import kotlin.math.abs
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import android.view.View
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.tv.material3.Text
import androidx.compose.ui.unit.sp
import androidx.media3.common.text.CueGroup
import app.remotely.data.repo.ChannelDial
import app.remotely.player.SubtitleChoice
import androidx.media3.ui.PlayerView
import app.remotely.AppContainer
import app.remotely.player.Phase
import app.remotely.ui.common.AnimatedNullable
import app.remotely.ui.common.MessageDialog
import app.remotely.ui.common.Motion
import androidx.compose.foundation.layout.fillMaxWidth

@UnstableApi
@Composable
fun PlaybackScreen(c: AppContainer, onOpenSettings: () -> Unit, onNeedLogin: () -> Unit) {
    val vm: PlaybackViewModel = viewModel(initializer = { PlaybackViewModel(c) })
    val ui by vm.ui.collectAsState()
    val ps by vm.player.state.collectAsState()
    val lists by vm.lists.collectAsState()
    val settings by vm.settings.collectAsState()
    val tracks by c.engine.tracks.collectAsState()
    // Until the new channel plays, the engine still reports the previous one's tracks: no badges then.
    val playingTracks = tracks.takeIf { ps.phase == Phase.PLAYING }
    // The sound chosen before for the channel about to play.
    val targetCode = ps.target?.channel?.code
    LaunchedEffect(targetCode, settings.audio) { c.engine.preferAudio(targetCode?.let { settings.audio[it] }) }
    val rootFocus = remember { FocusRequester() }
    val activity = LocalContext.current as? Activity
    val okHold = remember { OkHold() }

    DisposableEffect(Unit) {
        if (ps.phase == Phase.IDLE && ps.target != null) vm.player.start()
        onDispose { vm.player.stop() }
    }
    LaunchedEffect(ps.phase, ui.needLogin) {
        if (ps.phase == Phase.NOT_LOGGED_IN || ui.needLogin) onNeedLogin()
    }

    val blocking = ps.phase == Phase.NEEDS_USER_RETRY || ps.phase == Phase.BAD_CREDENTIALS || ps.phase == Phase.SLEEPING || ui.channelsFailed
    val fullscreenKeys = ui.overlay == Overlay.NONE && ui.dialog == null && !blocking
    LaunchedEffect(fullscreenKeys) {
        if (fullscreenKeys) repeat(10) { if (runCatching { rootFocus.requestFocus() }.isSuccess) return@LaunchedEffect; delay(50) }
    }

    // Phones: leaving the app while something plays shrinks the video into a small window (Pip).
    val playing = ps.phase == Phase.PLAYING || ps.phase == Phase.CONNECTING || ps.phase == Phase.RECONNECTING
    SideEffect { Pip.watching = playing && !ps.paused }
    DisposableEffect(Unit) { onDispose { Pip.watching = false } }
    val pip = Pip.active
    val withPanel = ui.overlay != Overlay.NONE && !pip
    // A touch or mouse click can leave nothing focused; Back then bypasses the key handler below
    // and would close the app. Route it the same way.
    BackHandler { if (blocking && ui.dialog == null) vm.askExit() else vm.onBack() }
    // Pointer handlers live as long as the screen; they read the current state through this.
    val state = rememberUpdatedState(PointerState(ui, blocking, fullscreenKeys))
    val focusManager = LocalFocusManager.current

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { ev ->
                val down = ev.type == KeyEventType.KeyDown
                val up = ev.type == KeyEventType.KeyUp
                val repeat = ev.nativeKeyEvent.repeatCount > 0
                // Back is handled for every state here: the app only exits through «Выход» in the menu.
                if (ev.key == Key.Back) {
                    if (up) {
                        if (blocking && ui.dialog == null) vm.askExit() else vm.onBack()
                    }
                    return@onPreviewKeyEvent true
                }
                if (ui.dialog != null || blocking) return@onPreviewKeyEvent false
                // Digits on the remote dial a channel by its number in the list, on air, in the archive and over the list.
                val digit = digitOf(ev.nativeKeyEvent.keyCode)
                if (digit != null && (ui.overlay == Overlay.NONE || ui.overlay == Overlay.LIST)) {
                    if (down && !repeat) vm.dialDigit(digit)
                    return@onPreviewKeyEvent true
                }
                when (ui.overlay) {
                    Overlay.LIST -> when (ev.key) {
                        Key.DirectionLeft -> { if (down) vm.openMenu(); true }
                        Key.DirectionRight -> { if (down) ui.focused?.let(vm::openEpg); true }
                        else -> false
                    }
                    Overlay.MENU -> when (ev.key) {
                        Key.DirectionRight -> { if (down) vm.menuRight(); true }
                        Key.DirectionLeft -> { if (down && ui.groupsOpen) vm.closeGroups(); ui.groupsOpen }
                        else -> false
                    }
                    Overlay.EPG -> when (ev.key) {
                        Key.DirectionLeft -> { if (down && !repeat) vm.epgDay(-1); true }
                        Key.DirectionRight -> { if (down && !repeat) vm.epgDay(+1); true }
                        else -> false
                    }
                    Overlay.NONE -> {
                        val isOk = ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter
                        if (isOk) {
                            // A short press acts on release; held, OK pauses live TV (or goes on) once, its release does nothing.
                            when (if (down) okHold.down(repeat) else if (up) okHold.up() else null) {
                                OkAction.SHORT -> when {
                                    ui.archive != null -> vm.togglePause()
                                    vm.livePaused() -> vm.togglePlayPause()
                                    else -> vm.onOk()
                                }
                                // In the archive a slow press is still a press: pause or go on.
                                OkAction.HOLD -> if (ui.archive == null) vm.liveHoldOk() else vm.togglePause()
                                null -> {}
                            }
                            return@onPreviewKeyEvent true
                        }
                        if (ui.archive != null) archiveKeys(
                            vm, ev.key, down, up, repeat,
                            soundChoice = ps.paused && (playingTracks?.audio?.size ?: 0) > 1,
                            subtitlesChoice = ps.paused && playingTracks?.subtitles == true,
                        ) else liveKeys(
                            vm, ui, ev.key, down, up, repeat,
                            soundChoice = ui.bannerVisible && ui.bannerDetailed && (playingTracks?.audio?.size ?: 0) > 1,
                            subtitlesChoice = ui.bannerVisible && ui.bannerDetailed && playingTracks?.subtitles == true,
                        )
                    }
                }
            }
            // Mouse: the wheel zaps (live) or seeks (archive) in fullscreen, over the list, the menu and the guide
            // it moves the selection like ▲ ▼. The right button is Back, turned into the key by MainActivity.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        val s = state.value
                        when (ev.type) {
                            PointerEventType.Scroll -> {
                                val dy = ev.changes.sumOf { it.scrollDelta.y.toDouble() }
                                if (dy != 0.0) {
                                    ev.changes.forEach { it.consume() }
                                    val towardsEnd = dy > 0 // wheel down, like the Down key
                                    when {
                                        !s.fullscreen -> focusManager.moveFocus(if (towardsEnd) FocusDirection.Down else FocusDirection.Up)
                                        s.ui.archive != null -> vm.seekPress(if (towardsEnd) -1 else +1, false, false)
                                        else -> vm.stepChannel(if (towardsEnd) -1 else +1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .focusRequester(rootFocus)
            .focusable(),
    ) {
        // Browsing the list: the old channel's picture and sound go at once, the new picture shows when it plays.
        val shown = ps.target?.channel?.code
        val oldChannel = ui.overlay == Overlay.LIST && ui.focused != null && ui.focused?.code != shown
        // Connecting to a new channel or recording: no last frame of the old one under the new name.
        val hideVideo = !pip && (oldChannel || ps.phase == Phase.CONNECTING || ps.phase == Phase.BLACKOUT)
        LaunchedEffect(oldChannel, ui.muted) { c.engine.player.volume = if (oldChannel || ui.muted) 0f else 1f }
        VideoSurface(c.engine.player, preview = withPanel, hidden = hideVideo, keepScreenOn = ps.phase != Phase.SLEEPING)
        LaunchedEffect(withPanel) { c.engine.setPreview(withPanel) }
        // In the small window only the picture: the panels and messages come back with the app.
        if (pip) return@Box
        // A click or tap on the video does what OK does; a vertical swipe does what Up/Down do.
        if (fullscreenKeys) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures {
                    runCatching { rootFocus.requestFocus() } // keep the remote working after a click
                    when {
                        state.value.ui.archive != null -> vm.togglePause()
                        vm.livePaused() -> vm.togglePlayPause()
                        else -> vm.onOk()
                    }
                }
            }.pointerInput(Unit) {
                var dy = 0f
                detectVerticalDragGestures(
                    onDragStart = { dy = 0f },
                    onDragEnd = {
                        if (abs(dy) >= SWIPE_DP.dp.toPx()) {
                            runCatching { rootFocus.requestFocus() }
                            val up = dy < 0 // finger moves up, like the Up key
                            if (state.value.ui.archive != null) vm.stepProgramme(if (up) +1 else -1)
                            else vm.stepChannel(if (up) +1 else -1)
                        }
                    },
                ) { change, amount -> change.consume(); dy += amount }
            })
        }

        AnimatedVisibility(
            visible = ui.overlay == Overlay.LIST || ui.overlay == Overlay.MENU,
            enter = Motion.fromLeft, exit = Motion.toLeft,
        ) {
            Box(Modifier.fillMaxSize()) {
                ChannelPanel(vm, ui, lists, settings.favorites, dimmed = ui.overlay == Overlay.MENU, dialogOpen = ui.dialog != null)
                CompositionLocalProvider(LocalGenreColors provides settings.genreColors) {
                    PreviewInfo(ui, vm, playingTracks?.takeIf { ps.target?.channel?.code == ui.focused?.code })
                }
            }
        }
        AnimatedVisibility(visible = ui.overlay == Overlay.MENU, enter = Motion.fromLeft, exit = Motion.toLeft) {
            Box(Modifier.fillMaxSize()) {
                SideMenu(vm, lists.groups, ui.groupsOpen, active = ui.overlay == Overlay.MENU, dialogOpen = ui.dialog != null, onOpenSettings = { vm.resetOverlays(); onOpenSettings() }, onExit = vm::askExit)
            }
        }
        AnimatedNullable(ui.epg.takeIf { ui.overlay == Overlay.EPG }, enter = Motion.fromRight, exit = Motion.toRight) { epg ->
            Box(Modifier.fillMaxSize()) { CompositionLocalProvider(LocalGenreColors provides settings.genreColors) { EpgPanel(vm, epg) } }
        }

        // Phones: ⏸/▶ and the sound as buttons on the panels, there is no remote for them.
        val touch = hasTouchScreen()
        val buttons: (@Composable () -> Unit)? = if (!touch) null else {
            { PlayerButtons(ps.paused, ui.muted, onPlayPause = vm::togglePlayPause, onMute = vm::toggleMute) }
        }
        ui.archive?.let { ArchiveOverlay(it, ps.paused, vm, playingTracks, settings.subtitles, buttons) }
        AnimatedNullable(
            ui.current.takeIf { ui.overlay == Overlay.NONE && ui.archive == null && ui.bannerVisible },
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = Motion.fromBottom, exit = Motion.toBottom,
        ) { ch ->
            Box(Modifier.fillMaxWidth()) {
                CompositionLocalProvider(LocalGenreColors provides settings.genreColors) {
                    Banner(
                        ch, lists.numberOf(ch), ui.now, ui.next, vm.nowMs(), ui.bannerDetailed, playingTracks?.takeIf { ch.code == targetCode },
                        subtitlesOn = settings.subtitles, onSound = vm::cycleAudio, onSubtitles = vm::toggleSubtitles,
                        buttons = buttons,
                        livePaused = vm.livePaused() && ps.paused, rewindMs = ui.liveRewindMs, canRewind = ch.hasArchive,
                    )
                }
            }
        }

        // Not under the banner or the archive controls: they would cover each other.
        if (!withPanel && !ui.bannerVisible && ui.archive?.controlsVisible != true) Subtitles(c.engine.player)
        // Touch: a tap on the small video goes back to fullscreen, as OK on the channel in the list.
        if (withPanel && ui.dialog == null) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = PreviewTop, end = PreviewEnd).size(PreviewWidth, PreviewHeight)
                    .pointerInput(Unit) {
                        detectTapGestures {
                            runCatching { rootFocus.requestFocus() }
                            val u = state.value.ui
                            val f = u.focused
                            if (u.overlay == Overlay.LIST && f != null) vm.onListSelect(f) else vm.closeOverlays()
                        }
                    },
            )
        }
        // In the archive it runs under the «АРХИВ» mark, which must stay visible.
        var tickerBottom by remember { mutableStateOf(0.dp) }
        ui.operatorMessage?.let { OperatorTicker(it.text, top = if (ui.archive != null) ArchiveMarkHeight else 0.dp, onBottom = { tickerBottom = it }, onDone = vm::operatorMessageDone) }
        // The app's messages go under the operator's strip while it runs, not over it.
        val underTicker = if (ui.operatorMessage != null) tickerBottom else 0.dp
        StatusPill(ps.phase, ps.target, overPreview = withPanel, blackoutUntilMs = ps.blackoutUntilMs)
        AnimatedNullable(ui.toast, modifier = Modifier.align(Alignment.TopCenter).padding(top = underTicker), enter = Motion.fromTop, exit = Motion.toTop) { Toast(it) }
        AnimatedNullable(ui.dialing, modifier = Modifier.align(Alignment.TopEnd).padding(top = underTicker), enter = Motion.fromTop, exit = Motion.toTop) {
            DialNumber(it, ChannelDial.channel(lists.all, it)?.name)
        }

        val dialog: DialogSpec? = when (val d = ui.dialog) {
            is Dialog.Favorite -> DialogSpec(
                d.channel.name, null,
                listOf((if (d.isFavorite) tr("Убрать из избранного", "Прыбраць з абранага", "Remove from favourites") else tr("★ Добавить в избранное", "★ Дадаць у абранае", "★ Add to favourites")) to { vm.toggleFavorite(d.channel) }, tr("Отмена", "Скасаваць", "Cancel") to vm::dismissDialog),
            )
            is Dialog.StartOver -> DialogSpec(
                d.programme.title, tr("Передача идёт сейчас", "Перадача ідзе зараз", "On now"),
                listOf(tr("Смотреть эфир", "Глядзець эфір", "Watch live") to { vm.watchLiveFromDialog(d.channel) }, "⟲ " + tr("С начала", "З пачатку", "From the start") to { vm.playArchive(d.channel, d.programme, 0) }),
            )
            Dialog.ExitArchive -> DialogSpec(
                tr("Вы смотрите передачу из архива", "Вы глядзіце перадачу з архіва", "You are watching a recording"), null,
                listOf(tr("Вернуться в прямой эфир", "Вярнуцца ў прамы эфір", "Back to live TV") to vm::backToLive, tr("Смотреть дальше", "Глядзець далей", "Keep watching") to vm::dismissDialog),
            )
            Dialog.ExitApp -> DialogSpec(
                tr("Выйти из приложения?", "Выйсці з праграмы?", "Exit the app?"), null,
                // «Выйти» first: it takes the focus, the menu item was already a deliberate choice.
                listOf(tr("Выйти", "Выйсці", "Exit") to { activity?.finish() }, tr("Отмена", "Скасаваць", "Cancel") to vm::dismissDialog),
            )
            Dialog.SleepWarning -> DialogSpec(
                tr("Скоро выключу", "Хутка выключу", "Turning off soon"), tr("Через минуту просмотр остановится", "Праз хвіліну прагляд спыніцца", "Watching stops in a minute"),
                listOf(tr("Смотреть ещё", "Глядзець яшчэ", "Keep watching") to vm::extendSleep, tr("Выключить сейчас", "Выключыць зараз", "Turn off now") to vm::sleepNow),
            )
            null -> when {
                ps.phase == Phase.SLEEPING -> DialogSpec(tr("Просмотр остановлен", "Прагляд спынены", "Watching stopped"), tr("Нажмите, чтобы смотреть дальше", "Націсніце, каб глядзець далей", "Press to keep watching"), listOf(tr("Смотреть", "Глядзець", "Watch") to vm::retryPlayer))
                ui.channelsFailed -> DialogSpec(tr("Не удаётся загрузить каналы", "Не атрымліваецца загрузіць каналы", "Cannot load the channels"), tr("Проверьте интернет", "Праверце інтэрнэт", "Check the internet connection"), listOf(tr("Повторить", "Паўтарыць", "Retry") to vm::retryChannels))
                ps.phase == Phase.NEEDS_USER_RETRY -> DialogSpec(tr("Не удаётся подключиться к Zala", "Не атрымліваецца падключыцца да Zala", "Cannot connect to Zala"), tr("Проверьте интернет и нажмите «Повторить»", "Праверце інтэрнэт і націсніце «Паўтарыць»", "Check the internet connection and press «Retry»"), listOf(tr("Повторить", "Паўтарыць", "Retry") to vm::retryPlayer))
                ps.phase == Phase.BAD_CREDENTIALS -> DialogSpec(tr("Нужна помощь: неверный логин", "Патрэбна дапамога: няправільны лагін", "Help needed: wrong login"), tr("Попросите помочь с настройкой", "Папрасіце дапамагчы з наладай", "Ask someone to help with the setup"), listOf(tr("Настройки", "Налады", "Settings") to onOpenSettings))
                else -> null
            }
        }
        AnimatedNullable(dialog, enter = Motion.pop, exit = Motion.unpop) { MessageDialog(it.title, it.message, it.buttons) }
    }
}

private const val SWIPE_DP = 48

/** 0–9 on the remote or a keyboard, the number row and the numeric pad. */
internal fun digitOf(keyCode: Int): Int? = when (keyCode) {
    in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> keyCode - android.view.KeyEvent.KEYCODE_0
    in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - android.view.KeyEvent.KEYCODE_NUMPAD_0
    else -> null
}

private data class PointerState(val ui: PlaybackUi, val blocking: Boolean, val fullscreen: Boolean)

private data class DialogSpec(val title: String, val message: String?, val buttons: List<Pair<String, () -> Unit>>)

/**
 * The description is open: [soundChoice] (several sound tracks) — ▼ switches the sound; [subtitlesChoice] (the channel
 * declares subtitles) — ▲ turns them on or off. Otherwise ▲ ▼ switch channels.
 */
private fun liveKeys(
    vm: PlaybackViewModel, ui: PlaybackUi, key: Key, down: Boolean, up: Boolean, repeat: Boolean,
    soundChoice: Boolean, subtitlesChoice: Boolean,
): Boolean = when (key) {
    Key.DirectionUp -> {
        if (down) when {
            subtitlesChoice -> if (!repeat) vm.toggleSubtitles()
            !soundChoice -> vm.stepChannel(+1, repeat)
        }
        true
    }
    Key.Captions -> { if (down && !repeat) vm.toggleSubtitles(); true }
    Key.DirectionDown -> { if (down) { if (soundChoice) { if (!repeat) vm.cycleAudio() } else vm.stepChannel(-1, repeat) }; true }
    Key.ChannelUp -> { if (down) vm.stepChannel(+1, repeat); true }
    Key.ChannelDown -> { if (down) vm.stepChannel(-1, repeat); true }
    Key.MediaAudioTrack -> { if (down && !repeat) vm.cycleAudio(); true }
    Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> { if (down && !repeat) vm.togglePlayPause(); true }
    Key.MediaRewind -> { if (down) vm.liveRewind(repeat); true }
    // On pause ◀ steps back; otherwise it opens the list, as always.
    Key.DirectionLeft -> { if (down) { if (vm.livePaused()) vm.liveRewind(repeat) else if (!repeat) vm.openList() }; true }
    Key.DirectionRight -> { if (down && !repeat) ui.current?.let(vm::openEpg); true }
    Key.Info, Key.Menu -> { if (down) vm.showBanner(detailed = true); true }
    else -> false
}

/**
 * On pause the description is open, as after OK on air: then ▲ turns subtitles on or off and ▼ switches the sound
 * ([subtitlesChoice], [soundChoice]). Otherwise ▲ ▼ switch programmes.
 */
private fun archiveKeys(
    vm: PlaybackViewModel, key: Key, down: Boolean, up: Boolean, repeat: Boolean,
    soundChoice: Boolean, subtitlesChoice: Boolean,
): Boolean = when (key) {
    Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> { if (up) vm.togglePause(); true }
    Key.DirectionLeft, Key.MediaRewind -> { if (down) vm.seekPress(-1, false, repeat); true }
    Key.DirectionRight, Key.MediaFastForward -> { if (down) vm.seekPress(+1, false, repeat); true }
    Key.DirectionUp -> {
        if (down && !repeat) when {
            subtitlesChoice -> vm.toggleSubtitles()
            !soundChoice -> vm.stepProgramme(+1)
        }
        true
    }
    Key.DirectionDown -> {
        if (down && !repeat) { if (soundChoice) vm.cycleAudio() else vm.stepProgramme(-1) }
        true
    }
    Key.ChannelUp, Key.MediaNext -> { if (down && !repeat) vm.stepProgramme(+1); true }
    Key.ChannelDown, Key.MediaPrevious -> { if (down && !repeat) vm.stepProgramme(-1); true }
    Key.MediaAudioTrack -> { if (down && !repeat) vm.cycleAudio(); true }
    Key.Captions -> { if (down && !repeat) vm.toggleSubtitles(); true }
    else -> false
}

/** Subtitles like on Apple TV: all lines on one slightly transparent box with rounded corners. */
@Composable
private fun BoxScope.Subtitles(exo: Player) {
    var text by remember { mutableStateOf("") }
    DisposableEffect(exo) {
        val l = object : Player.Listener {
            override fun onCues(cueGroup: CueGroup) {
                text = cueGroup.cues.mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                    .joinToString("\n").let(SubtitleChoice::fixText)
            }
        }
        exo.addListener(l)
        text = exo.currentCues.cues.mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }.joinToString("\n").let(SubtitleChoice::fixText)
        onDispose { exo.removeListener(l) }
    }
    if (text.isEmpty()) return
    Text(
        text,
        fontSize = 26.sp,
        lineHeight = 34.sp,
        color = Color.White,
        textAlign = TextAlign.Center,
        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp).widthIn(max = 760.dp)
            .clip(RoundedCornerShape(10.dp)).background(Color(0xB3000000)).padding(horizontal = 20.dp, vertical = 10.dp),
    )
}

/** Fullscreen ↔ preview by animating a graphics layer: no relayout, no SurfaceView resize jank. */
@Composable
private fun VideoSurface(exo: Player, preview: Boolean, hidden: Boolean, keepScreenOn: Boolean) {
    val t by animateFloatAsState(if (preview) 1f else 0f, tween(220, easing = FastOutSlowInEasing), label = "video")
    val alpha by animateFloatAsState(if (hidden) 0f else 1f, tween(if (hidden) 80 else 200), label = "videoAlpha")
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val fullW = maxWidth
        val scale = 1f - t * (1f - PreviewWidth / fullW)
        val tx = with(density) { ((fullW - PreviewEnd - PreviewWidth) * t).toPx() }
        val ty = with(density) { (PreviewTop * t).toPx() }
        AndroidView(
            factory = { ctx ->
                (LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as PlayerView).apply {
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    player = exo
                    // Subtitles are drawn by [Subtitles] on one shared background, not line by line here.
                    subtitleView?.visibility = View.GONE
                }
            },
            update = { it.keepScreenOn = keepScreenOn },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = scale
                    scaleY = scale
                    translationX = tx
                    translationY = ty
                    shape = RoundedCornerShape((10f * t / scale.coerceAtLeast(0.01f)).dp)
                    clip = t > 0f
                    this.alpha = alpha
                },
        )
    }
}
