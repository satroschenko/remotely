# Пауза и отмотка в эфире, возврат одной кнопкой, порядок избранного — план

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** удержание OK ставит эфир на паузу, ← на паузе отматывает по 30 с, OK продолжает (буфер / архив / эфир); «Назад» из такого архива сразу в эфир; в «Каналах» свой порядок избранного.

**Architecture:** решения о паузе выносятся в чистый класс `LivePause` (как `SeekAccumulator`), распознавание удержания OK — в чистый `OkHold`; `PlaybackViewModel` только связывает их с плеером, а `PlaybackScreen` — с клавишами. Порядок избранного — чистая функция перестановки и режим «★ Избранное» в `ChannelsPage`.

**Tech Stack:** Kotlin, Compose for TV, Media3, JUnit4; сборка `tools/gw.sh`.

**Spec:** `docs/superpowers/specs/2026-12-09-live-pause-and-favourites-order-design.md`

## Global Constraints

- Короткое OK, ←, →, ▲▼ в эфире без паузы работают как раньше (← — список каналов).
- Шаг отмотки 30 с; порог «из буфера» — `LIVE_RESUME_FROM_BUFFER_MS = 30_000L`.
- Отмотка не глубже архива канала (`c.epg.depthFor(ch)`); канал без архива: пауза есть, отмотки нет, тост «У этого канала нет архива».
- Все тексты на трёх языках через `tr(ru, be, en)`.
- Тесты: `tools/gw.sh :app:testDebugUnitTest` (из корня репозитория).

## Review Focus

1. Удержание OK: после паузы отпускание OK не должно сразу снять паузу или открыть описание — тест в Task 1 (`holdThenReleaseDoesNothing`).
2. Пульт без повтора при удержании: короткое OK всегда остаётся коротким — тест в Task 1 (`shortPressIsShort`).
3. Отмотка за начало архива: зажимается на глубине архива, а не уходит в «нет записи» — тест в Task 2 (`rewindStopsAtArchiveDepth`).
4. Пауза, затем смена канала ▲▼: пауза и отмотка сбрасываются, новый канал играет — тест в Task 2 (`resetForgetsEverything`) и вызов `reset()` в `switchTo` (Task 3).
5. «Назад» в архиве, открытом из программы после обхода из эфира: окно должно вернуться — проверка флага в Task 4 (сбрасывается в `playArchive(continued = false)`).

---

### Task 1: Распознавание удержания OK

**Files:**
- Create: `app/src/main/java/app/remotely/ui/playback/OkHold.kt`
- Test: `app/src/test/java/app/remotely/ui/playback/OkHoldTest.kt`

**Interfaces:**
- Produces: `class OkHold { fun down(repeat: Boolean): OkAction?; fun up(): OkAction? }`, `enum class OkAction { SHORT, HOLD }`. `down(repeat = true)` в первый раз возвращает `HOLD` (дальнейшие повторы — `null`); `up()` возвращает `SHORT`, если удержания не было, иначе `null`; `up()` без предшествующего `down` — `null` (заменяет нынешний `okArmed`).

- [ ] **Step 1: Тесты** `shortPressIsShort` (down(false), up() == SHORT), `holdFiresOnce` (down(false), down(true) == HOLD, down(true) == null), `holdThenReleaseDoesNothing` (… up() == null), `upWithoutDownIgnored` (up() == null), `nextPressAfterHoldIsShortAgain`.
- [ ] **Step 2:** `tools/gw.sh :app:testDebugUnitTest --tests '*OkHoldTest*'` — FAIL (нет класса).
- [ ] **Step 3:** реализовать `OkHold`.
- [ ] **Step 4:** тот же запуск — PASS.
- [ ] **Step 5:** commit `feat: OkHold tells a held OK from a short press`.

### Task 2: Логика паузы в эфире

**Files:**
- Create: `app/src/main/java/app/remotely/player/LivePause.kt`
- Test: `app/src/test/java/app/remotely/player/LivePauseTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  sealed interface LiveResume {
      data object FromBuffer : LiveResume
      data class FromArchive(val wallMs: Long) : LiveResume
      data object Live : LiveResume
  }
  class LivePause(private val stepMs: Long = 30_000, private val bufferMs: Long = 30_000) {
      val pausedAtMs: Long?          // null — не на паузе
      val rewindMs: Long             // накопленная отмотка, >= 0
      fun pause(nowMs: Long)
      /** ← на паузе (или ⏪). [oldestMs] — самое раннее время в архиве канала. false — отмотать нельзя (нет архива). */
      fun rewind(oldestMs: Long?): Boolean
      fun resume(nowMs: Long, hasArchive: Boolean): LiveResume   // и сбрасывает состояние
      fun reset()
  }
  ```
  Правила `resume`: `rewindMs == 0 && now - pausedAt < bufferMs` → `FromBuffer`; иначе при `hasArchive` → `FromArchive(pausedAt - rewindMs)`; иначе → `Live`. `rewind(null)` → false, ничего не меняет. `rewind` зажимает `pausedAt - rewindMs` не раньше `oldestMs`.

- [ ] **Step 1: Тесты** `shortPauseResumesFromBuffer` (pause(0), resume(29_999, true) == FromBuffer), `longPauseResumesFromArchive` (pause(0), resume(30_000, true) == FromArchive(0)), `rewindAddsThirtySeconds` (pause(100_000), rewind(0) ×2 → rewindMs 60_000; resume(100_001, true) == FromArchive(40_000)), `rewindAlwaysGoesToArchive` (одна отмотка, resume через 1 мс → FromArchive), `noArchiveGoesLive` (resume(60_000, false) == Live; rewind(null) == false), `rewindStopsAtArchiveDepth` (pause(100_000), rewind(80_000) ×3 → FromArchive(80_000)), `resetForgetsEverything` (pausedAtMs == null, rewindMs == 0).
- [ ] **Step 2:** `tools/gw.sh :app:testDebugUnitTest --tests '*LivePauseTest*'` — FAIL.
- [ ] **Step 3:** реализовать `LivePause`.
- [ ] **Step 4:** PASS.
- [ ] **Step 5:** commit `feat: LivePause decides how live TV goes on after a pause and a rewind`.

### Task 3: Пауза и отмотка в эфире с пульта

**Files:**
- Modify: `app/src/main/java/app/remotely/ui/playback/PlaybackViewModel.kt` (блок «phone buttons», ~300–345; `switchTo` ~258; константы ~824)
- Modify: `app/src/main/java/app/remotely/ui/playback/PlaybackScreen.kt` (`okArmed` 95, 163–166; `liveKeys` 359–379; `Banner(` 272)
- Modify: `app/src/main/java/app/remotely/ui/playback/Panels.kt` (`Banner` 758–810)

**Interfaces:**
- Consumes: `OkHold`, `OkAction` (Task 1); `LivePause`, `LiveResume` (Task 2).
- Produces в `PlaybackViewModel`: `fun liveHoldOk()` (пауза, если не на паузе; иначе продолжить), `fun liveRewind()` (на паузе — `rewind`; не на паузе — сначала `pause`, затем `rewind` и сразу `resume` — это ⏪), `fun togglePlayPause()` (существующая, теперь поверх `LivePause`), `fun livePaused(): Boolean`, `val liveRewindMs: StateFlow<Long>` или поле в `PlaybackUi` `liveRewindMs: Long` для плашки. `oldestMs` для `rewind` = `now - depthFor(ch)`, `null`, если у канала нет архива (`depthFor` ≤ 0 — проверить, как это выражено в `EpgRepository`).

- [ ] **Step 1:** заменить `livePausedAtMs` на `LivePause`; `togglePlayPause` в эфире: не на паузе → `pause`; на паузе → `resume` и по результату `player.setPaused(false)` / найти передачу через `c.epg.around(ch.code, wall)` и `playArchive(ch, p, wall - p.startMs, continued = true)` (как сейчас) / `switchTo(ch)`. `switchTo` и `playArchive` вызывают `livePause.reset()`.
- [ ] **Step 2:** `PlaybackScreen`: `okArmed` → `OkHold`. В `Overlay.NONE` без архива: `HOLD` → `vm.liveHoldOk()`, `SHORT` → на паузе `vm.togglePlayPause()`, иначе `vm.onOk()` как раньше. В архиве `SHORT` → `vm.togglePause()` как раньше, `HOLD` ничего не делает.
- [ ] **Step 3:** `liveKeys`: `Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause` → `togglePlayPause()` на down без repeat; `Key.MediaRewind` → `liveRewind()`; `Key.DirectionLeft` → на паузе `liveRewind()` (повтор тоже, не чаще раза в 250 мс), иначе `openList()` как раньше.
- [ ] **Step 4:** `Banner`: параметры `paused: Boolean = false, rewindMs: Long = 0, canRewind: Boolean = false`. На паузе вместо обычных подсказок: «❚❚ Пауза» (и «−M:SS», если `rewindMs > 0`), подсказки `"◀" to "назад 30 с"` (если `canRewind`), `"OK" to "продолжить"`. Переводы: «назад 30 с» / «назад 30 с» / «back 30 s»; «продолжить» / «працягнуць» / «continue»; «У этого канала нет архива» / «У гэтага канала няма архіва» / «This channel keeps no archive».
- [ ] **Step 5:** `tools/gw.sh :app:testDebugUnitTest` — всё PASS; `tools/gw.sh :app:assembleDebug` — собирается.
- [ ] **Step 6:** проверка на эмуляторе (без прокси, см. память): удержание OK → пауза и плашка; ← ×2 → «−1:00»; OK → архив с нужного места; короткое OK и ← без паузы — как раньше; канал без архива — тост.
- [ ] **Step 7:** commit `feat: hold OK pauses live TV; ◀ on pause goes back 30 s, OK goes on`.

### Task 4: «Назад» из обхода — сразу в эфир

**Files:**
- Modify: `app/src/main/java/app/remotely/ui/playback/PlaybackViewModel.kt` (`playArchive` ~602, `onBack` ~765)

**Interfaces:**
- Consumes: вызовы `playArchive(..., continued = true)` из Task 3.
- Produces: `private var archiveFromLive: Boolean`. Ставится в `true`, когда архив открыт из `togglePlayPause`/`liveRewind` (новый параметр `playArchive(..., fromLive: Boolean = false)`); при `playArchive` из перемотки/▲▼ (`continued = true`, `fromLive = false`) сохраняется; при `playArchive(continued = false)` (программа, поиск, «С начала») и в `switchTo` — `false`.

- [ ] **Step 1:** добавить флаг и параметр; `onBack`: `u.archive != null && archiveFromLive` → `toast(tr("Прямой эфир", "Прамы эфір", "Live TV"))` и `backToLive()`; иначе окно, как сейчас.
- [ ] **Step 2:** проверить, что `stepProgramme` → `playArchive(ch, target, 0)` не сбрасывает флаг: передать `continued = true` или сохранить флаг явно.
- [ ] **Step 3:** сборка и тесты PASS; на эмуляторе: пауза → OK → архив → «Назад» = эфир сразу; передача из программы → «Назад» = окно.
- [ ] **Step 4:** commit `feat: Back from a recording reached from live TV goes straight back on air`.

### Task 5: Порядок избранного

**Files:**
- Modify: `app/src/main/java/app/remotely/ui/settings/SettingsScreen.kt` (`ChannelsPage` 459–600)
- Modify: `app/src/main/java/app/remotely/data/repo/ChannelRepository.kt` (рядом с `ChannelArranger`)
- Test: `app/src/test/java/app/remotely/data/repo/RepoLogicTest.kt`

**Interfaces:**
- Produces: `object ChannelArranger { fun favouritesShown(favorites: List<String>, visible: List<Channel>): List<Channel> }` — избранные в их порядке, только видимые (то же, что сейчас внутри `arrange`, `arrange` его вызывает). Перестановка — существующий приём `order.add(to, order.removeAt(i))` над списком избранных.

- [ ] **Step 1: Тест** `favouritesKeepTheirOwnOrder`: order = [a, b, c], favorites = [c, a] → `arrange(...).favorites` == [c, a]; скрытый избранный не показывается.
- [ ] **Step 2:** запуск — PASS сразу, если поведение уже такое (фиксирует существующее); затем вынести `favouritesShown`.
- [ ] **Step 3:** `ChannelsPage`: состояние `favouritesOnly: Boolean`; сверху два пункта-переключателя «Все каналы» / «★ Избранное» (фокусируемые, как `Item`). В режиме избранного список строится из `s.favorites` (видимые и скрытые из подписки), номера 1…N по месту; меню: «Убрать из избранного», «Переместить», «Отмена»; `finishMove` сохраняет `favorites = codes` вместо `order`; цифры двигают и прыгают по месту в избранном. Подсказка вверху — та же, что для всех каналов. Пустое избранное: текст «Избранных каналов пока нет. Отметьте их звездой в «Все каналы» или удержанием OK в списке» (be/en по образцу).
- [ ] **Step 4:** тесты PASS, сборка; на эмуляторе: переставить избранное, вернуться в просмотр — список «★ Избранное» в новом порядке; «Все каналы» не изменились.
- [ ] **Step 5:** commit `feat: favourites have their own order in Settings → Channels`.

### Task 6: Справка

**Files:**
- Modify: `app/src/main/java/app/remotely/ui/settings/SettingsScreen.kt` (справка, ~735–760)

- [ ] **Step 1:** в раздел про эфир: «Удерживать OK» — «пауза; на паузе ◀ — назад на 30 секунд, OK — смотреть дальше» (be/en); в «Архив»: «Назад» — «в эфир; если пришли паузой из эфира — сразу, без вопроса». В «Каналы» (раздел справки о настройках, если есть) — про «★ Избранное».
- [ ] **Step 2:** сборка, commit `docs: help tells about the pause on air and the favourites order`.

Выпуск (версия, APK, запись в журнал для ZorkaTV) — отдельно, по обычной схеме, после проверки владельцем.
