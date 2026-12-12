package app.olauncher.helper

import android.app.usage.UsageStatsManager
import android.content.Context
import app.olauncher.data.AppModel
import app.olauncher.data.Constants
import app.olauncher.data.Prefs
import java.util.Locale

/**
 * Ranks installed launchable apps by most opened / most used for the bottom app dock.
 *
 * Combines:
 * 1. In-launcher open counts and recency tracked in [Prefs] (works with zero permissions).
 * 2. System 30-day foreground usage time from [UsageStatsManager] when Usage Access is granted.
 * 3. Alphabetical order as a deterministic fallback on fresh installs.
 */
object AppUsageRanker {

    private const val LAUNCH_COUNT_WEIGHT = 5L
    private const val DEFAULT_LOOKBACK_DAYS = 30L

    fun rankApps(
        apps: List<AppModel.App>,
        launchStats: Map<String, Prefs.AppLaunchRecord>,
        foregroundUsageMillis: Map<String, Long> = emptyMap(),
        maxCount: Int = Constants.MAX_HOME_APPS,
    ): List<AppModel.App> {
        if (maxCount <= 0 || apps.isEmpty()) return emptyList()
        return apps
            .distinctBy { Triple(it.appPackage, it.activityClassName, it.user) }
            .sortedWith(
                compareByDescending<AppModel.App> { app ->
                    usageScore(app.appPackage, launchStats, foregroundUsageMillis)
                }
                    .thenByDescending { app -> launchStats[app.appPackage]?.lastOpenedMillis ?: 0L }
                    .thenByDescending { app -> foregroundUsageMillis[app.appPackage] ?: 0L }
                    .thenBy { app -> app.appLabel.lowercase(Locale.getDefault()) }
            )
            .take(maxCount)
    }

    internal fun usageScore(
        packageName: String,
        launchStats: Map<String, Prefs.AppLaunchRecord>,
        foregroundUsageMillis: Map<String, Long>,
    ): Long {
        val opens = (launchStats[packageName]?.count ?: 0).toLong().coerceAtLeast(0L)
        val foregroundMinutes = ((foregroundUsageMillis[packageName] ?: 0L) / 60_000L).coerceAtLeast(0L)
        return opens * LAUNCH_COUNT_WEIGHT + foregroundMinutes
    }

    fun queryForegroundUsageMillis(
        context: Context,
        lookbackDays: Long = DEFAULT_LOOKBACK_DAYS,
    ): Map<String, Long> {
        return try {
            val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return emptyMap()
            val end = System.currentTimeMillis()
            val start = end - lookbackDays * Constants.ONE_DAY_IN_MILLIS
            val stats = manager.queryUsageStats(UsageStatsManager.INTERVAL_MONTHLY, start, end)
                .orEmpty()
            val totals = mutableMapOf<String, Long>()
            for (stat in stats) {
                val pkg = stat.packageName ?: continue
                val fg = stat.totalTimeInForeground
                if (fg > 0L) {
                    totals[pkg] = (totals[pkg] ?: 0L) + fg
                }
            }
            totals
        } catch (_: Exception) {
            emptyMap()
        }
    }

    suspend fun getTopApps(
        context: Context,
        prefs: Prefs,
        limit: Int = Constants.MAX_HOME_APPS,
    ): List<AppModel.App> {
        val installed = getAppsList(
            context = context,
            prefs = prefs,
            includeRegularApps = true,
            includeHiddenApps = false,
        ).filterIsInstance<AppModel.App>()
        val launchStats = prefs.getAppLaunchStats()
        val foregroundUsage = queryForegroundUsageMillis(context)
        return rankApps(
            apps = installed,
            launchStats = launchStats,
            foregroundUsageMillis = foregroundUsage,
            maxCount = limit,
        )
    }
}
