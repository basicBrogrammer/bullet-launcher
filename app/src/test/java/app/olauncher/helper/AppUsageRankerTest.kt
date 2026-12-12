package app.olauncher.helper

import android.os.Process
import app.olauncher.data.AppModel
import app.olauncher.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUsageRankerTest {

    private fun fakeApp(label: String, pkg: String): AppModel.App =
        AppModel.App(
            appLabel = label,
            key = null,
            appPackage = pkg,
            activityClassName = "$pkg.MainActivity",
            isNew = false,
            user = Process.myUserHandle(),
        )

    @Test
    fun rankApps_prioritizesMostOpenedAndMostUsedWithAlphabeticalFallback() {
        val apps = listOf(
            fakeApp("Zebra", "com.example.zebra"),
            fakeApp("Calendar", "com.example.calendar"),
            fakeApp("Browser", "com.example.browser"),
            fakeApp("Messages", "com.example.messages"),
            fakeApp("Alpha", "com.example.alpha"),
        )
        val launchStats = mapOf(
            "com.example.messages" to Prefs.AppLaunchRecord(count = 12, lastOpenedMillis = 2_000L),
            "com.example.calendar" to Prefs.AppLaunchRecord(count = 4, lastOpenedMillis = 3_000L),
        )
        val foregroundUsage = mapOf(
            // 90 minutes foreground usage beats 4 opens (score 20) and 12 opens (score 60)
            "com.example.browser" to 90L * 60_000L,
        )

        val ranked = AppUsageRanker.rankApps(
            apps = apps,
            launchStats = launchStats,
            foregroundUsageMillis = foregroundUsage,
            maxCount = 5,
        )

        assertEquals(
            listOf(
                "com.example.browser",
                "com.example.messages",
                "com.example.calendar",
                "com.example.alpha",
                "com.example.zebra",
            ),
            ranked.map { it.appPackage },
        )
    }

    @Test
    fun rankApps_breaksScoreTiesByMostRecentlyOpenedAndCapsAtMaxCount() {
        val apps = (1..20).map { i -> fakeApp("App $i", "com.example.app$i") }
        val launchStats = mapOf(
            "com.example.app18" to Prefs.AppLaunchRecord(count = 3, lastOpenedMillis = 1_000L),
            "com.example.app19" to Prefs.AppLaunchRecord(count = 3, lastOpenedMillis = 5_000L),
        )

        val ranked = AppUsageRanker.rankApps(apps = apps, launchStats = launchStats, maxCount = 15)

        assertEquals(15, ranked.size)
        assertEquals("com.example.app19", ranked[0].appPackage)
        assertEquals("com.example.app18", ranked[1].appPackage)
    }
}
