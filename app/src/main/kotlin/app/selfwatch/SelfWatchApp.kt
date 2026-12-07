/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch

import android.app.Application
import android.content.Context
import app.selfwatch.activity.ActiveGoalMigration
import app.selfwatch.activity.StepCounterRepair
import app.selfwatch.data.KeystorePassphraseStore
import app.selfwatch.db.SettingKeys
import app.selfwatch.interop.jobs.AutoJobs
import app.selfwatch.log.FileLogSink
import app.selfwatch.log.LogSinks
import app.selfwatch.model.log.SwLog
import app.selfwatch.model.time.Day
import app.selfwatch.model.time.DayRange
import app.selfwatch.model.time.SystemClock
import app.selfwatch.service.health.HrZoneStore
import app.selfwatch.service.health.StepAutoGoal
import app.selfwatch.service.health.SummaryBuilder
import app.selfwatch.service.WatchServiceDeps
import app.selfwatch.service.WatchServiceHost
import app.selfwatch.ui.SwTheme
import app.selfwatch.watch.WatchWiring
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Application entry point. Every process gets the log sink; only the main process applies the theme
 * and may build the [AppGraph] (the `:watch` service process stays light, WP-10). In the `:watch`
 * process it wires the service ([WatchServiceHost]) with real Bluetooth and Garmin code.
 */
class SelfWatchApp : Application(), WatchServiceHost {

    private val graphLazy = lazy { AppGraph(this) }
    private val watchLazy = lazy { WatchWiring(this) }

    /** True once the `:watch` wiring exists (only ever in the `:watch` process). */
    val isWatchWiringBuilt: Boolean get() = watchLazy.isInitialized()

    /** Called by `SyncService` in the `:watch` process. Never builds [graph]. */
    override fun watchServiceDeps(): WatchServiceDeps = watchLazy.value.deps()

    /** Shared objects, built lazily. Never touch from the `:watch` process. */
    val graph: AppGraph by graphLazy

    /** True once [graph] exists. */
    val isGraphBuilt: Boolean get() = graphLazy.isInitialized()

    /** This process's role, decided in [onCreate]. */
    var role: ProcessRole = ProcessRole.MAIN
        private set

    /** This process's log file. */
    lateinit var logFile: FileLogSink
        private set

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> SwLog.e(TAG, "app scope failure", e) },
    )

    /** Work that must outlive a screen (saving heart-rate zones re-works out the stored days). */
    val appScope: CoroutineScope get() = scope

    override fun onCreate() {
        super.onCreate()
        role = ProcessRole.of(ProcessRole.currentProcessName(), packageName)
        logFile = AppStartup.start(this, role, scope) { graph }
        if (role.doesAppSetup) LocationGrantWatcher.install(this)
    }

    /**
     * Tests only: cancels this app's background observers, so a test that resets the database does not
     * leave the previous test's coroutines writing to it (on Windows the old file can't be deleted while
     * a connection holds it, and the next test then sees "database is locked").
     */
    fun stopBackgroundForTests() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.let { job -> job.children.forEach { it.cancel() } }
    }

    private companion object {
        const val TAG = "SelfWatchApp"
    }
}

/** What each process does at start. Kept apart from [SelfWatchApp] so tests can run the `:watch` path. */
object AppStartup {
    private const val TAG = "AppStartup"

    /** Set once the sleep minutes were counted again with stages read as end markers (0.0.7). */
    private const val SLEEP_RECOUNT_KEY = "sleep.recount_end_markers"

    /** How far back the one-time sleep recount reaches. */
    private const val SLEEP_RECOUNT_DAYS = 730

    /**
     * Installs the log sink for [role]; in the main process only, applies the theme (dark at once, then
     * the saved Appearance setting) using the graph from [graph]. Other processes never call [graph].
     * Returns the process's log file.
     */
    fun start(ctx: Context, role: ProcessRole, scope: CoroutineScope, graph: () -> AppGraph): FileLogSink {
        val file = LogSinks.create(ctx, role.logName)
        SwLog.sink = LogSinks.withLogcatIfDebuggable(ctx, file)
        SwLog.i(TAG, "start: ${role.name}")
        if (role.doesAppSetup) {
            SwTheme.applyNightMode(SwTheme.DEFAULT_NIGHT_MODE)
            val g = graph()
            watchAppearance(g, scope)
            migrateGoals(g, scope)
            repairStepsOnce(g, scope)
            recountSleepOnce(g, scope)
            applyZonesOnce(g, scope)
            wireAutoJobs(ctx.applicationContext, g, scope)
        }
        housekeeping(ctx.applicationContext, role, scope)
        return file
    }

    /**
     * Old logs, captures and log zips go at start ([LogJanitor]); the long-lived watch process also tidies once a day.
     */
    private fun housekeeping(ctx: Context, role: ProcessRole, scope: CoroutineScope) {
        // Not in unit tests: they reset the database between tests, and a background cleanup would race with that.
        if (android.os.Build.FINGERPRINT == "robolectric") return
        scope.launch(Dispatchers.IO) {
            try {
                do {
                    app.selfwatch.log.LogJanitor.run(ctx)
                    if (role != ProcessRole.WATCH) break
                    kotlinx.coroutines.delay(HOUSEKEEPING_EVERY_MS)
                } while (true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SwLog.w(TAG, "housekeeping failed", e)
            }
        }
    }

    private const val HOUSEKEEPING_EVERY_MS = 24L * 3_600_000L

    /**
     * Automatic backup and GPX export (WP-12): gives [AutoJobs] the Keystore-held passphrase (read only
     * when an encrypted automatic backup runs) and re-syncs the backup job now and whenever its
     * settings change, from any screen or a restore.
     */
    private fun wireAutoJobs(ctx: Context, g: AppGraph, scope: CoroutineScope) {
        val store = KeystorePassphraseStore(ctx)
        AutoJobs.passphrase = { store.load() }
        // "Include logs with backups": one logs zip next to each automatic backup (manual backups do it in Data).
        AutoJobs.afterBackup = { c -> app.selfwatch.log.LogExport.saveWithBackups(c, app.selfwatch.debug.DebugTools.ENABLED) }
        scope.launch {
            combine(
                g.settings.observe(SettingKeys.BACKUP_AUTO),
                g.settings.observe(SettingKeys.BACKUP_FOLDER_URI),
                g.settings.observe(SettingKeys.BACKUP_EVERY_DAYS),
            ) { a, b, c -> listOf(a, b, c) }
                .flowOn(Dispatchers.IO)
                .distinctUntilChanged()
                .collect { withContext(Dispatchers.IO) { AutoJobs.sync(ctx) } }
        }
    }

    /** One-time goal moves: the active-minutes goal from per day to per week ([ActiveGoalMigration]). */
    private fun migrateGoals(g: AppGraph, scope: CoroutineScope) {
        scope.launch {
            try {
                val changed = withContext(Dispatchers.IO) { ActiveGoalMigration.run(g.db) }
                if (changed > 0) SwLog.i(TAG, "active-minutes goal moved to per week: $changed rows")
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                SwLog.e(TAG, "goal migration failed", e)
            }
        }
    }

    /**
     * Once: the day summaries' sleep minutes are counted again with the stages read as the watch means them (each
     * stored marker ends its stage, [app.selfwatch.model.health.SleepMarkers]); before 0.0.7 a normal night could show
     * about half its length. The stored markers are unchanged, so every night reads right as soon as this runs.
     */
    private fun recountSleepOnce(g: AppGraph, scope: CoroutineScope) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (g.db.settings.getBool(SLEEP_RECOUNT_KEY)) return@withContext
                    val zone = java.time.ZoneId.systemDefault()
                    val today = Day.of(System.currentTimeMillis() / 1000, zone)
                    val days = g.db.sleep.sessions(DayRange(today.plusDays(-SLEEP_RECOUNT_DAYS), today), zone)
                        .map { Day.of(it.endSec, zone) }
                        .toSet()
                    if (days.isNotEmpty()) SummaryBuilder(g.db, SystemClock).refresh(days)
                    g.db.settings.set(SLEEP_RECOUNT_KEY, "true")
                    SwLog.i(TAG, "sleep recounted on ${days.size} day(s)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                SwLog.e(TAG, "sleep recount failed", e)
            }
        }
    }

    /** Once: days counted twice before 0.0.6 ([StepCounterRepair]) get their real counts and summaries. */
    private fun repairStepsOnce(g: AppGraph, scope: CoroutineScope) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val days = StepCounterRepair.run(g.db, java.time.ZoneId.systemDefault())
                    if (days.isNotEmpty()) {
                        SummaryBuilder(g.db, SystemClock).refresh(days)
                        SwLog.i(TAG, "step totals counted twice repaired on ${days.size} day(s)")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                SwLog.e(TAG, "step repair failed", e)
            }
        }
    }

    /**
     * Once per rules version ([HrZoneStore.historyPending], [app.selfwatch.model.health.HrZoneMath.RULES_VERSION]):
     * re-marks the stored days' active minutes with the current rules (ACSM % of heart-rate reserve).
     */
    private fun applyZonesOnce(g: AppGraph, scope: CoroutineScope) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    StepAutoGoal.update(g.db, SystemClock)
                    val store = HrZoneStore(g.db, SystemClock)
                    if (store.historyPending()) {
                        if (store.upgradeOldDefault()) SwLog.i(TAG, "heart-rate zones: old % of max default switched to heart-rate reserve")
                        store.applyToHistory(SummaryBuilder(g.db, SystemClock))
                        SwLog.i(TAG, "active minutes re-marked with the current heart-rate rules")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                SwLog.e(TAG, "heart-rate zone update failed", e)
            }
        }
    }

    private fun watchAppearance(g: AppGraph, scope: CoroutineScope) {
        scope.launch {
            // The old accent picker's values become the nearest color theme (once).
            withContext(Dispatchers.IO) {
                Appearance.migratedValue(g.settings.get(SettingKeys.ACCENT))?.let { g.settings.set(SettingKeys.ACCENT, it) }
            }
            combine(
                g.settings.observe(SettingKeys.THEME),
                g.settings.observe(SettingKeys.ACCENT),
            ) { theme, accent -> Appearance.parse(theme, accent) }
                .flowOn(Dispatchers.IO)
                .distinctUntilChanged()
                .collect { a ->
                    g.setAppearance(a)
                    SwTheme.applyNightMode(a.night)
                    SwTheme.setCurrent(a.theme) // open screens recreate themselves
                }
        }
    }
}

/** The app graph from any context in the main process. */
val Context.graph: AppGraph get() = (applicationContext as SelfWatchApp).graph
