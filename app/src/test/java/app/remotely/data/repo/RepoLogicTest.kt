package app.remotely.data.repo

import app.remotely.core.ZalaTime
import app.remotely.data.api.Channel
import app.remotely.data.api.Programme
import app.remotely.data.store.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepoLogicTest {
    private fun ch(code: String, n: Int, archive: Boolean = true) =
        Channel(code, code.uppercase(), n, "$n", "0803", "1", null, archive)

    private val snap = ChannelSnapshot(listOf(ch("c", 3), ch("a", 1), ch("b", 2), ch("x", 9)), setOf(1, 2, 3))

    @Test fun failedOrEmptySubscriptionKeepsWhatWasKnown() {
        assertEquals(setOf(1, 2), ChannelArranger.subscription(fresh = null, previous = setOf(1, 2)))
        assertEquals(setOf(1, 2), ChannelArranger.subscription(fresh = emptySet(), previous = setOf(1, 2)))
        assertEquals(setOf(3), ChannelArranger.subscription(fresh = setOf(3), previous = setOf(1, 2)))
        assertEquals(emptySet<Int>(), ChannelArranger.subscription(fresh = null, previous = emptySet()))
    }

    @Test fun categoryNamesOfAKnownLanguageShowAtOnce() {
        val s = ChannelSnapshot(
            emptyList(), emptySet(),
            groups = listOf(GroupSnapshot("1", "Детские", listOf("a")), GroupSnapshot("2", "Спорт", listOf("b"))),
            groupNames = mapOf("be" to mapOf("1" to "Дзіцячыя")),
        )
        assertEquals(listOf("Дзіцячыя", "Спорт"), s.named("be").groups.map { it.name })
        assertEquals(listOf("Детские", "Спорт"), s.named("en").groups.map { it.name })
    }

    @Test fun dialledNumberIsThePlaceInTheList() {
        val all = listOf(ch("c", 30), ch("a", 10), ch("b", 20))
        val lists = ChannelLists(all, emptyList(), all)
        assertEquals("a", ChannelDial.channel(all, "2")?.code)
        assertEquals(2, lists.numberOf(ChannelDial.channel(all, "2")!!))
        assertEquals("c", ChannelDial.channel(all, "1")?.code)
        assertEquals(null, ChannelDial.channel(all, "4"))
        assertEquals(null, ChannelDial.channel(all, "0"))
    }

    @Test fun subscribedSortedByNumber() {
        val l = ChannelArranger.arrange(snap, Settings())
        assertEquals(listOf("a", "b", "c"), l.all.map { it.code })
    }

    @Test fun emptySubscriptionShowsAll() {
        val l = ChannelArranger.arrange(snap.copy(subscribed = emptySet()), Settings())
        assertEquals(4, l.all.size)
    }

    @Test fun hiddenOrderAndFavorites() {
        val s = Settings(hidden = setOf("b"), order = listOf("c"), favorites = listOf("c", "b", "zz", "a"))
        val l = ChannelArranger.arrange(snap, s)
        assertEquals(listOf("c", "a"), l.all.map { it.code })
        assertEquals(listOf("c", "a"), l.favorites.map { it.code }) // hidden/unknown dropped
        assertEquals(listOf("c", "a", "b"), l.manageable.map { it.code })
    }

    @Test fun groupsFollowUserOrderAndSkipHiddenAndEmpty() {
        val groups = listOf(
            GroupSnapshot("0807", "Кино", listOf("a", "c", "x")),
            GroupSnapshot("0804", "Спорт", listOf("b")),
        )
        val l = ChannelArranger.arrange(snap.copy(groups = groups), Settings(hidden = setOf("b"), order = listOf("c")))
        assertEquals(listOf("Кино"), l.groups.map { it.name }) // Спорт has only the hidden channel
        assertEquals(listOf("c", "a"), l.groups[0].channels.map { it.code }) // x is not subscribed
    }

    @Test fun numbersFollowUserOrder() {
        val l = ChannelArranger.arrange(snap, Settings(hidden = setOf("b"), order = listOf("c")))
        assertEquals(listOf(1, 2), l.all.map { l.numberOf(it) }) // c=1, a=2; hidden b does not take a number
        assertEquals(7, l.numberOf(ch("zz", 7))) // unknown channel keeps the portal number
    }

    private val now = ZalaTime.parseMinsk("2026.10.15 22:00:00")!!

    @Test fun daysLimitedByDepth() {
        assertEquals(listOf("Позавчера", "Вчера", "Сегодня", "Завтра"), EpgLogic.days(now, EpgLogic.DEFAULT_DEPTH_MS).map { it.label })
        assertEquals(listOf("Вчера", "Сегодня", "Завтра"), EpgLogic.days(now, 24 * 3600_000L).map { it.label })
    }

    private fun p(start: String, end: String) =
        Programme("p$start", "a", "T", "", "", ZalaTime.parseMinsk("2026.10.$start")!!, ZalaTime.parseMinsk("2026.10.$end")!!, true)

    @Test fun currentNextAndRecording() {
        val list = listOf(p("15 21:00:00", "15 21:30:00"), p("15 21:30:00", "15 22:30:00"), p("15 22:30:00", "15 23:00:00"))
        assertEquals(list[1], EpgLogic.current(list, now))
        assertEquals(list[2], EpgLogic.next(list, now))
        val c = ch("a", 1)
        assertTrue(EpgLogic.canPlayRecording(list[0], c, now, EpgLogic.DEFAULT_DEPTH_MS))
        assertTrue(EpgLogic.canPlayRecording(list[1], c, now, EpgLogic.DEFAULT_DEPTH_MS)) // start-over
        assertFalse(EpgLogic.canPlayRecording(list[2], c, now, EpgLogic.DEFAULT_DEPTH_MS)) // future
        assertFalse(EpgLogic.canPlayRecording(list[0], ch("a", 1, archive = false), now, EpgLogic.DEFAULT_DEPTH_MS))
        assertFalse(EpgLogic.canPlayRecording(p("13 20:00:00", "13 21:00:00"), c, now, EpgLogic.DEFAULT_DEPTH_MS))
        assertEquals(0.5f, EpgLogic.progress(list[1].startMs, list[1].endMs, now), 0.001f)
    }

    @Test fun endedProgrammesAskForFreshOnes() {
        val ended = ch("a", 1).copy(nowTitle = "Новости", nowStartMs = now - 3600_000, nowEndMs = now)
        val running = ch("b", 2).copy(nowTitle = "Фильм", nowStartMs = now - 600_000, nowEndMs = now + 600_000)
        val unknown = ch("c", 3)
        assertTrue(ChannelNow.outdated(listOf(running, ended), now))
        assertFalse(ChannelNow.outdated(listOf(running, unknown), now))
        val list = listOf(p("15 21:00:00", "15 22:00:00"), p("15 22:00:00", "15 23:00:00"))
        assertTrue(ChannelNow.ended(list, now))
        assertFalse(ChannelNow.ended(list.drop(1), now))
        assertFalse(ChannelNow.ended(emptyList(), now))
    }

    @Test fun upcomingStartsWithOnAirAndSkipsDuplicates() {
        val today = listOf(p("15 21:00:00", "15 21:30:00"), p("15 21:30:00", "15 22:30:00"), p("15 23:30:00", "16 00:30:00"), p("15 22:30:00", "15 23:30:00"))
        val tomorrow = listOf(p("15 23:30:00", "16 00:30:00"), p("16 00:30:00", "16 01:00:00")) // crosses midnight: listed in both days
        val up = EpgLogic.upcoming(today + tomorrow, now)
        assertEquals(listOf("p15 21:30:00", "p15 22:30:00", "p15 23:30:00", "p16 00:30:00"), up.map { it.code })
        assertEquals(2, EpgLogic.upcoming(today + tomorrow, now, limit = 2).size)
    }

    @Test fun favouritesKeepTheirOwnOrder() {
        val l = ChannelArranger.arrange(snap, Settings(order = listOf("a", "b", "c"), favorites = listOf("c", "a"), hidden = setOf("b")))
        assertEquals(listOf("c", "a"), l.favorites.map { it.code })
        val hiddenFav = ChannelArranger.arrange(snap, Settings(favorites = listOf("b", "a"), hidden = setOf("b")))
        assertEquals(listOf("a"), hiddenFav.favorites.map { it.code })
    }

    @Test fun favouritesToManageIncludeHiddenButNotUnsubscribed() {
        val l = ChannelArranger.arrange(snap, Settings(favorites = listOf("x", "b", "c"), hidden = setOf("b")))
        assertEquals(listOf("b", "c"), ChannelArranger.favouritesToManage(listOf("x", "b", "c"), l.manageable).map { it.code })
    }

    @Test fun moveSetsAChannelToANewPlace() {
        assertEquals(listOf("b", "c", "a"), ChannelArranger.move(listOf("a", "b", "c"), "a", 2))
        assertEquals(listOf("c", "a", "b"), ChannelArranger.move(listOf("a", "b", "c"), "c", 0))
        assertEquals(listOf("a", "b", "c"), ChannelArranger.move(listOf("a", "b", "c"), "z", 0))
        assertEquals(listOf("a", "b", "c"), ChannelArranger.move(listOf("a", "b", "c"), "a", 5))
    }
}
