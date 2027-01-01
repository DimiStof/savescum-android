package com.savescum.android

import android.app.AppOpsManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Process
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread

/** How long games have been on screen on this phone, from Android's own usage history. */
class Playtime(private val context: Context) {
    data class Event(val time: Long, val kind: Int, val pkg: String, val screen: String)

    private val file = File(context.filesDir, "playtime.json")

    private fun <T> change(edit: (JSONObject) -> T): T = synchronized(Playtime) {
        val json = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
        if (!json.has("device")) json.put("device", "${Build.MODEL}-${UUID.randomUUID().toString().take(8)}")
        if (!json.has("games")) json.put("games", JSONObject())
        val before = json.toString()
        val out = edit(json)
        if (json.toString() != before || !file.exists()) {
            val part = File(file.path + ".part")
            part.writeText(json.toString())
            part.renameTo(file)
        }
        out
    }

    /** This phone's name in the library, where every device keeps its own time. */
    val device: String get() = change { it.getString("device") }

    fun seconds(game: String): Long = change { it.getJSONObject("games").optJSONObject(game)?.optLong("ms") ?: 0 } / 1000
    fun lastPlayed(game: String): Long = change { it.getJSONObject("games").optJSONObject(game)?.optLong("last") ?: 0 }

    val allowed: Boolean get() {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
    }

    /** A game is being started from here, so time in its app is this game's until [ended] or another one starts. */
    fun started(game: String) = change { it.put("session", JSONObject().put("game", game).put("from", System.currentTimeMillis())) }

    /** Back from playing. */
    fun ended() {
        change { it.optJSONObject("session")?.let { s -> if (!s.has("to")) s.put("to", System.currentTimeMillis()) } }
    }

    /** Adds what was played since last time. [apps] is each game's app. */
    fun count(apps: Map<String, String>) {
        if (!allowed) return
        val now = System.currentTimeMillis()
        val shared = apps.values.groupingBy { it }.eachCount()
        change { json ->
            val games = json.getJSONObject("games")
            val session = json.optJSONObject("session")
            val from = apps.mapValues { (id, pkg) ->
                val g = games.optJSONObject(id) ?: JSONObject().also { games.put(id, it) }
                // Counting starts when it's first possible, and again if the game moves to another app
                if (g.optString("app") != pkg) g.put("app", pkg).put("to", now)
                g.getLong("to")
            }
            val first = from.values.minOrNull() ?: return@change
            if (first >= now) return@change
            val events = events(first - LOOK_BACK, now)
            for ((id, pkg) in apps) {
                val g = games.getJSONObject(id)
                var start = from.getValue(id)
                var end = now
                if (hasManyGames(pkg) || shared.getValue(pkg) > 1) {        // can't tell which game it was, unless it was started here
                    g.put("to", now)
                    if (session?.optString("game") != id) continue
                    start = maxOf(start, session.getLong("from"))
                    end = minOf(end, session.optLong("to", now))
                }
                g.put("to", now)
                val spans = onScreen(events, pkg, now).mapNotNull { (a, b) -> (maxOf(a, start) to minOf(b, end)).takeIf { it.second > it.first } }
                if (spans.isNotEmpty()) g.put("ms", g.optLong("ms") + spans.sumOf { it.second - it.first }).put("last", spans.last().second)
            }
        }
    }

    private fun events(from: Long, to: Long): List<Event> {
        val out = mutableListOf<Event>()
        val all = (context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager).queryEvents(from, to) ?: return out
        val e = UsageEvents.Event()
        while (all.getNextEvent(e)) if (e.eventType in KINDS) out += Event(e.timeStamp, e.eventType, e.packageName.orEmpty(), e.className.orEmpty())
        return out
    }

    companion object {
        const val RESUMED = 1
        const val PAUSED = 2
        const val SCREEN_OFF = 16
        const val STOPPED = 23
        const val SHUTDOWN = 26
        const val STARTUP = 27
        private val KINDS = setOf(RESUMED, PAUSED, SCREEN_OFF, STOPPED, SHUTDOWN, STARTUP)
        private const val LOOK_BACK = 12 * 3600_000L        // to see games that were already open

        private val MANY = Regex("retroarch|ppsspp|dolphin|aethersx2|nethersx2|armsx2|play\\.virtualapps|citra|azahar|lime3ds|duckstation|epsxe|fpse|drastic|" +
            "melonds|mupen|m64|yuzu|eden|citron|sudachi|suyu|skyline|vita3k|winlator|gamehub|mobox|exagear|rpcsx|lemuroid|pizzaboy|myboy|myoldboy|" +
            "flycast|redream|yabasanshiro|cemu|gamenative|emulator", RegexOption.IGNORE_CASE)

        /** Apps that run many different games. */
        fun hasManyGames(pkg: String) = MANY.containsMatchIn(pkg)

        /** When an app was on screen, as start and end times. */
        fun onScreen(events: List<Event>, pkg: String, now: Long): List<Pair<Long, Long>> {
            val out = mutableListOf<Pair<Long, Long>>()
            val open = mutableSetOf<String>()
            var since = 0L
            fun close(at: Long) {
                if (open.isNotEmpty() && at > since) out += since to at
                open.clear()
            }
            for (e in events.sortedBy { it.time }) when {
                e.kind == RESUMED && e.pkg == pkg -> {
                    if (open.isEmpty()) since = e.time
                    open += e.screen
                }
                e.kind == RESUMED || e.kind == SCREEN_OFF || e.kind == SHUTDOWN || e.kind == STARTUP -> close(e.time)
                e.pkg == pkg && e.screen in open -> if (open.size > 1) open -= e.screen else close(e.time)
            }
            close(now)
            return out
        }

        /** Counts once a day, as Android only remembers about a week in detail. */
        fun schedule(context: Context) {
            val jobs = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (jobs.allPendingJobs.none { it.id == 1 }) jobs.schedule(JobInfo.Builder(1, ComponentName(context, CountJob::class.java))
                .setPeriodic(24 * 3600_000L).setPersisted(true).build())
        }
    }
}

class CountJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread {
            runCatching { Playtime(this).count(Store(this).apps) }
            jobFinished(params, false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters) = false
}
