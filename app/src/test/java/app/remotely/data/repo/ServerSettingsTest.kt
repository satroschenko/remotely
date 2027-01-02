package app.remotely.data.repo

import app.remotely.core.Clock
import app.remotely.core.EventLog
import app.remotely.data.api.ZalaServerException
import app.remotely.data.store.Settings
import app.remotely.data.store.SettingsBackup
import app.remotely.data.store.SettingsSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

class ServerSettingsTest {
    private class Store(s: Settings) : SettingsSource {
        override val settings = MutableStateFlow(s)
        override suspend fun update(transform: (Settings) -> Settings) { settings.value = transform(settings.value) }
    }

    /** 02.01.2027 01:05:09 in Minsk. */
    private val clock = Clock { 1_798_841_109_000L }
    private val log = EventLog(clock)
    private var cell: String? = null
    private val box = Settings(order = listOf("c3", "c1", "c2"), favorites = listOf("c1", "c2"), hidden = setOf("c9"))

    private fun server(store: Store, read: suspend () -> String? = { cell }) =
        ServerSettings(read, { cell = it }, store, "1.42", clock, log)

    private fun logged() = log.events.value.first().text

    @Test fun theLogTellsWhatWasSavedAndWhatCame() = runTest {
        server(Store(box)).save()
        assertEquals("Настройки на сервер: сохранены, от 02.01.2027 01:05:09, версия 1.42, порядок 3, избранное 2, скрыто 1; ответов 24, разных 1", logged())
        val phone = Store(Settings())
        server(phone).load()
        assertEquals("Настройки с сервера: загружены, от 02.01.2027 01:05:09, версия 1.42, порядок 3, избранное 2, скрыто 1; ответов 24, разных 1", logged())
        assertEquals(box.order, phone.settings.value.order)
    }

    @Test fun theLogTellsWhyNothingCame() = runTest {
        server(Store(box)).load()
        assertEquals("Настройки с сервера: на сервере пусто", logged())
        cell = "hello"
        server(Store(box)).load()
        assertEquals("Настройки с сервера: данные не читаются (5 симв.)", logged())
        server(Store(box), read = { throw ZalaServerException("7", "busy") }).load()
        assertEquals("Настройки с сервера: ошибка, server error 7: busy", logged())
    }

    /** The portal: every request goes to one of two copies by chance, about 70/30, and they never come in step. */
    private class TwoCopies(seed: Int, var stuck: Boolean = false) {
        private val random = Random(seed)
        val copies = arrayOfNulls<String>(2)
        private fun pick() = if (random.nextInt(10) < 7) 0 else 1
        fun read(): String? = copies[pick()]
        fun write(v: String) { val i = pick(); if (!(stuck && i == 1)) copies[i] = v }
    }

    private fun on(portal: TwoCopies, store: Store, nowMs: Long = clock.nowMs()) =
        ServerSettings({ portal.read() }, { portal.write(it) }, store, "1.42", { nowMs }, log)

    private fun backup(order: List<String>, savedAt: Long) =
        SettingsBackup.wrap(SettingsBackup.encode(Settings(order = order), "1.20", savedAt))

    @Test fun savingReachesEveryCopy() = runTest {
        for (seed in 1..50) {
            val portal = TwoCopies(seed).apply { copies[0] = backup(listOf("old"), 1_000L) }
            assertEquals(ServerSettings.Result.Saved, on(portal, Store(box)).save())
            assertEquals("seed $seed", portal.copies[0], portal.copies[1])
        }
    }

    @Test fun loadingTakesTheNewestCopy() = runTest {
        for (seed in 1..50) for (other in listOf(null, backup(listOf("old"), 1_000L), "junk")) {
            val portal = TwoCopies(seed).apply { copies[0] = other; copies[1] = backup(box.order, 2_000L) }
            val phone = Store(Settings())
            assertEquals(ServerSettings.Result.Loaded(2_000L), on(portal, phone).load())
            assertEquals("seed $seed", box.order, phone.settings.value.order)
        }
    }

    @Test fun aCopyThatKeepsTheOldIsReported() = runTest {
        val portal = TwoCopies(1, stuck = true).apply { copies[1] = backup(listOf("old"), 1_000L) }
        assertEquals(ServerSettings.Result.Partial, on(portal, Store(box)).save())
    }

    @Test fun aFailedRequestAmongGoodOnesIsNoFailure() = runTest {
        cell = backup(box.order, 2_000L)
        var n = 0
        val phone = Store(Settings())
        assertEquals(ServerSettings.Result.Loaded(2_000L), server(phone, read = { if (n++ % 3 == 0) throw IOException("timeout") else cell }).load())
    }

    @Test fun noConnectionEndsAfterTheFirstRequests() = runTest {
        var n = 0
        assertEquals(ServerSettings.Result.Failed, server(Store(box), read = { n++; throw IOException("timeout") }).load())
        assertEquals(4, n)
        var w = 0
        val s = ServerSettings({ null }, { w++; throw IOException("timeout") }, Store(box), "1.42", clock, log)
        assertEquals(ServerSettings.Result.Failed, s.save())
        assertEquals(1, w)
    }
}
