package app.remotely.data.repo

import app.remotely.core.Clock
import app.remotely.core.EventLog
import app.remotely.core.ZalaTime
import app.remotely.data.store.Settings
import app.remotely.data.store.SettingsBackup
import app.remotely.data.store.SettingsSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first

/**
 * Saves and loads the settings in the user's data cell on the Zala server — only when asked from the menu.
 *
 * The portal keeps at least two copies of a cell that are not in step, and each request, a read or a write, goes to
 * one of them by chance (about 70/30, checked live on 2027-01-02), whatever the server or the login. So loading reads
 * many times and takes the newest; saving writes again until every answer is the new one.
 */
class ServerSettings(
    private val read: suspend () -> String?,
    private val write: suspend (String) -> Unit,
    private val settings: SettingsSource,
    private val appVersion: String,
    private val clock: Clock,
    private val log: EventLog,
) {
    sealed interface Result {
        data object Saved : Result
        /** Written, but some answers still bring something else. */
        data object Partial : Result
        data class Loaded(val savedAtMs: Long?) : Result
        /** Nothing saved yet. */
        data object Empty : Result
        /** The cell holds something that is not our settings. */
        data object Unreadable : Result
        data object Failed : Result
    }

    suspend fun save(): Result = guarded(SAVING) {
        val now = clock.nowMs()
        val cur = settings.settings.first()
        val json = SettingsBackup.encode(cur, appVersion, now)
        if (json.length > SettingsBackup.MAX_CHARS) {
            note(SAVING, "не сохранены, слишком много данных (${json.length} симв.)")
            return@guarded Result.Failed
        }
        val wrapped = SettingsBackup.wrap(json)
        repeat(SAVE_ROUNDS) { round ->
            writeCopies(wrapped, first = round == 0)
            val answers = readCopies()
            if (answers.size == READS && answers.all { it != null && SettingsBackup.unwrap(it) == json }) {
                note(SAVING, "сохранены, ${contents(cur, now, appVersion)}; ${seen(answers)}")
                return@guarded Result.Saved
            }
        }
        note(SAVING, "сохранены не во всех копиях, ${contents(cur, now, appVersion)}")
        Result.Partial
    }

    suspend fun load(): Result = guarded(LOADING) {
        val answers = readCopies()
        val saved = answers.filterNotNull()
        if (saved.isEmpty()) {
            note(LOADING, "на сервере пусто")
            return@guarded Result.Empty
        }
        var loaded: SettingsBackup.Loaded? = null
        val texts = saved.distinct().mapNotNull { SettingsBackup.unwrap(it) }
        settings.update { cur ->
            loaded = texts.mapNotNull { SettingsBackup.decode(it, cur) }.maxByOrNull { it.savedAtMs ?: 0 }
            loaded?.settings ?: cur
        }
        val l = loaded
        if (l == null) {
            note(LOADING, "данные не читаются (${saved.first().length} симв.)")
            return@guarded Result.Unreadable
        }
        note(LOADING, "загружены, ${contents(l.settings, l.savedAtMs, l.appVersion)}; ${seen(answers)}")
        Result.Loaded(l.savedAtMs)
    }

    /** [READS] answers, fewer when some requests failed; throws when the first few all did: there is no connection. */
    private suspend fun readCopies(): List<String?> {
        val answers = mutableListOf<String?>()
        repeat(READS / AT_ONCE) {
            val part = coroutineScope { List(AT_ONCE) { async { attempt { read() } } }.awaitAll() }
            if (answers.isEmpty() && part.all { it.isFailure }) part.first().getOrThrow()
            part.forEach { r -> r.onSuccess { answers += it } }
        }
        return answers
    }

    /** The very [first] write must succeed; a later one that fails is made up for by the next round. */
    private suspend fun writeCopies(value: String, first: Boolean) = repeat(WRITES) { i ->
        val r = attempt { write(value) }
        if (first && i == 0) r.getOrThrow()
    }

    private suspend fun <T> attempt(block: suspend () -> T): kotlin.Result<T> = try {
        kotlin.Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        kotlin.Result.failure(e)
    }

    private fun seen(answers: List<String?>) = "ответов ${answers.size}, разных ${answers.distinct().size}"

    /** The date tells an old copy from the new one: the portal keeps several that are not in step. */
    private fun contents(s: Settings, savedAtMs: Long?, version: String?): String =
        "от ${savedAtMs?.let { ZalaTime.dateTime(it) } ?: "?"}, версия ${version ?: "?"}, " +
            "порядок ${s.order.size}, избранное ${s.favorites.size}, скрыто ${s.hidden.size}"

    private fun note(what: String, text: String) = log.add("$what: $text")

    private suspend fun guarded(what: String, block: suspend () -> Result): Result = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The message first: names of our own classes are shortened in the release build.
        note(what, "ошибка, ${e.message ?: e.javaClass.simpleName}")
        Result.Failed
    }

    companion object {
        /** All of them miss a copy that answers 30% of requests about once in 5000 times. */
        private const val READS = 24
        private const val AT_ONCE = 4
        private const val WRITES = 4
        private const val SAVE_ROUNDS = 6
        private const val SAVING = "Настройки на сервер"
        private const val LOADING = "Настройки с сервера"
        /** Free cell (0–20 were empty except the official client's 8). */
        const val CELL = 17
    }
}
