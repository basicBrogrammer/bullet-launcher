package app.olauncher.ui

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.test.core.app.ApplicationProvider
import app.olauncher.MainActivity
import app.olauncher.R
import app.olauncher.data.Constants
import app.olauncher.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeDockLaunchTest {

    @Test
    fun tapApp_onExpandedSheet_collapsesSheet() {
        val activity = openExpandedHome()
        val prefs = Prefs(activity)
        prefs.setAppName(1, "Phone")
        prefs.setAppPackage(1, "com.example.phone")
        prefs.setAppActivityClassName(1, "")
        prefs.setIsShortcut(1, false)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.homeApp6).visibility)

        activity.findViewById<View>(R.id.homeApp1).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(View.GONE, activity.findViewById<View>(R.id.homeApp6).visibility)
        assertFalse(prefs.homeAppsSheetExpanded)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.appDrawerOverlay).visibility)
    }

    @Test
    fun firstSwipeUp_opensSmallDrawer_secondSwipeUp_opensFullDrawerAndCollapsesSheet() {
        val activity = openHome(expanded = false)
        val homeFragment = findHomeFragment(activity)
        val prefs = Prefs(activity)

        assertEquals(View.GONE, activity.findViewById<View>(R.id.homeApp6).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.appDrawerOverlay).visibility)

        // 1st swipe up -> expands small 3-row top-apps drawer.
        homeFragment.handleSwipeUp()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.homeApp6).visibility)
        assertTrue(prefs.homeAppsSheetExpanded)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.appDrawerOverlay).visibility)

        // 2nd swipe up -> opens full app drawer overlay and collapses small drawer underneath.
        homeFragment.handleSwipeUp()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.appDrawerOverlay).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.homeApp6).visibility)
        assertFalse(prefs.homeAppsSheetExpanded)

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.homeApp6).visibility)
        assertFalse(prefs.homeAppsSheetExpanded)
    }

    @Test
    fun secondSwipeUp_autoOpensKeyboardForFullAppDrawer() {
        val activity = openHome(expanded = true)
        val homeFragment = findHomeFragment(activity)
        val prefs = Prefs(activity)
        prefs.autoShowKeyboard = false

        homeFragment.handleSwipeUp()
        homeFragment.childFragmentManager.executePendingTransactions()

        val drawer = homeFragment.childFragmentManager.findFragmentByTag("home_app_drawer")
        assertNotNull(drawer)
        assertTrue(drawer!!.requireArguments().getBoolean(Constants.Key.SHOW_KEYBOARD, false))

        val searchInput = drawer.requireView().findViewById<View>(androidx.appcompat.R.id.search_src_text)
        assertNotNull(searchInput)
        assertTrue(searchInput.hasFocus())

        shadowOf(Looper.getMainLooper()).idle()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        assertTrue(shadowOf(imm).isSoftInputVisible)

        homeFragment.closeAppDrawerOverlay()
        homeFragment.childFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(shadowOf(imm).isSoftInputVisible)
    }

    @Test
    fun slot13_actsAsRegularAppSlotNotDrawerButton() {
        val activity = openExpandedHome()
        val prefs = Prefs(activity)
        prefs.setAppName(13, "Play Store")
        prefs.setAppPackage(13, "com.android.vending")
        prefs.setAppActivityClassName(13, "")
        prefs.setIsShortcut(13, false)

        activity.findViewById<View>(R.id.homeApp13).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(View.GONE, activity.findViewById<View>(R.id.appDrawerOverlay).visibility)
        assertFalse(prefs.homeAppsSheetExpanded)
    }

    @Test
    fun tapEmptySlot_onExpandedSheet_leavesSheetOpen() {
        val activity = openExpandedHome()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.homeApp6).visibility)

        activity.findViewById<View>(R.id.homeApp2).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.homeApp6).visibility)
        assertTrue(Prefs(activity).homeAppsSheetExpanded)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.appDrawerOverlay).visibility)
    }

    private fun openExpandedHome(): MainActivity = openHome(expanded = true)

    private fun openHome(expanded: Boolean): MainActivity {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.firstOpen = false
        prefs.homeAppsNum = 15
        prefs.homeAppsSheetExpanded = expanded
        return Robolectric.buildActivity(MainActivity::class.java).setup().get()
    }

    private fun findHomeFragment(activity: MainActivity): HomeFragment {
        val navHost = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment)
            ?: error("nav_host_fragment not found")
        return navHost.childFragmentManager.fragments.filterIsInstance<HomeFragment>().first()
    }
}
