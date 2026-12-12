package app.olauncher.ui

import android.Manifest
import android.animation.LayoutTransition
import android.app.AlertDialog
import android.app.Dialog
import android.app.admin.DevicePolicyManager
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.DragEvent
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.view.setPadding
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import app.olauncher.MainViewModel
import app.olauncher.R
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import app.olauncher.data.AppModel
import app.olauncher.data.BulletType
import app.olauncher.data.Constants
import app.olauncher.data.IndexDestination
import app.olauncher.data.JournalEntry
import app.olauncher.data.JournalLog
import app.olauncher.data.JournalPages
import app.olauncher.data.JournalStore
import app.olauncher.data.Prefs
import app.olauncher.databinding.FragmentHomeBinding
import app.olauncher.helper.CalendarSyncHelper
import app.olauncher.helper.GoogleTasksAuthHelper
import app.olauncher.helper.GoogleTasksSyncHelper
import app.olauncher.helper.ShakeDetector
import app.olauncher.helper.WeatherHelper
import app.olauncher.helper.appUsagePermissionGranted
import app.olauncher.helper.dpToPx
import app.olauncher.helper.expandNotificationDrawer
import app.olauncher.helper.getAppIconDrawable
import app.olauncher.helper.getChangedAppTheme
import app.olauncher.helper.getColorFromAttr
import app.olauncher.helper.getShortcutIconDrawable
import app.olauncher.helper.getUserHandleFromString
import app.olauncher.helper.isPackageInstalled
import app.olauncher.helper.openAlarmApp
import app.olauncher.helper.openAppInfo
import app.olauncher.helper.openCalendar
import app.olauncher.helper.openCameraApp
import app.olauncher.helper.openDialerApp
import app.olauncher.helper.openSearch
import app.olauncher.helper.setBlackAndWhite
import app.olauncher.helper.setPlainWallpaperByTheme
import app.olauncher.helper.showToast
import app.olauncher.listener.EmptySpaceGestureListener
import app.olauncher.listener.OnSwipeTouchListener
import app.olauncher.listener.ViewSwipeTouchListener
import app.olauncher.listener.setWallpaperGestures
import kotlinx.coroutines.launch

class HomeFragment : BaseFragment(), View.OnClickListener, View.OnLongClickListener {

    private lateinit var prefs: Prefs
    private lateinit var viewModel: MainViewModel
    private lateinit var deviceManager: DevicePolicyManager
    private lateinit var homeAppViews: List<ImageView>
    private lateinit var journalStore: JournalStore
    private var journalPagerAdapter: JournalPagerAdapter? = null
    private var collectionBulletAdapter: JournalBulletAdapter? = null
    private var openCollection: IndexDestination? = null
    /** Draft Event waiting for calendar permission / picker before it is saved. */
    private var pendingEventDraft: PendingEventDraft? = null
    private var locationPermissionRequested = false
    private var shakeDetector: ShakeDetector? = null
    private var clearFinishedDialog: Dialog? = null
    private var dockApps: List<AppModel.App> = emptyList()

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private data class PendingEventDraft(
        val text: String,
        val priority: Boolean,
        val log: JournalLog,
        val dateKey: String,
        /** When set, calendar sync attaches to this existing journal entry. */
        val existingId: String? = null,
        val calendarId: Long? = null,
        val timeMinutes: Int? = null,
    )

    private val calendarPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.READ_CALENDAR] == true &&
            grants[Manifest.permission.WRITE_CALENDAR] == true
        val draft = pendingEventDraft
        if (!granted) {
            pendingEventDraft = null
            // Still save locally so the bullet isn't lost; just skip calendar sync.
            if (draft != null) {
                ensureLocalEventEntry(draft)
                refreshJournal()
            }
            requireContext().showToast(R.string.event_calendar_permission_needed)
            return@registerForActivityResult
        }
        pullCalendarEventsIntoJournal()
        if (draft != null) {
            pendingEventDraft = null
            showCalendarPickerAndSave(draft)
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (granted) {
            refreshWeather()
        } else {
            binding.weather.isVisible = false
        }
    }

    private val homeAppViewIds = listOf(
        R.id.homeApp1, R.id.homeApp2, R.id.homeApp3, R.id.homeApp4, R.id.homeApp5,
        R.id.homeApp6, R.id.homeApp7, R.id.homeApp8, R.id.homeApp9, R.id.homeApp10,
        R.id.homeApp11, R.id.homeApp12, R.id.homeApp13, R.id.homeApp14, R.id.homeApp15,
    )

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = Prefs(requireContext())
        viewModel = activity?.run {
            ViewModelProvider(this)[MainViewModel::class.java]
        } ?: throw Exception("Invalid Activity")

        deviceManager = context?.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

        homeAppViews = homeAppViewIds.mapIndexed { index, id ->
            binding.root.findViewById<ImageView>(id).also { it.tag = (index + 1).toString() }
        }
        journalStore = JournalStore(requireContext())
        journalStore.ensureSampleData()
        initJournalPager()
        initObservers()
        applyHomeScrim()
        initSwipeTouchListener()
        initClickListeners()
        initHomeAppsSheet()
        initHomeAppDragListeners()
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        binding.appDrawerOverlay.isVisible -> closeAppDrawerOverlay()
                        binding.collectionOverlay.isVisible -> hideCollectionPage()
                        binding.journalPager.currentItem != JournalPages.DAILY ->
                            binding.journalPager.setCurrentItem(JournalPages.DAILY, true)
                        else -> {
                            isEnabled = false
                            requireActivity().onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                }
            }
        )
    }

    override fun onResume() {
        super.onResume()
        populateHomeScreen(false)
        viewModel.refreshTopApps()
        pullCalendarEventsIntoJournal()
        pullGoogleTasksIntoJournal()
        refreshJournal()
        viewModel.isOlauncherDefault()
        if (prefs.showStatusBar) showStatusBar()
        else hideStatusBar()
        startShakeToClear()
    }

    override fun onPause() {
        clearFinishedDialog?.dismiss()
        clearFinishedDialog = null
        stopShakeToClear()
        super.onPause()
    }

    override fun onClick(view: View) {
        when (view.id) {
            R.id.lock -> {}
            // Home button for recents feature disabled
            // R.id.recents -> {}
            R.id.clock -> openClockApp()
            R.id.weather -> openCalendarApp()
            R.id.setDefaultLauncher -> viewModel.resetLauncherLiveData.call()
            R.id.tvScreenTime -> openScreenTimeDigitalWellbeing()
            R.id.addBulletButton -> showAddBulletDialog()

            else -> {
                try { // Launch app
                    val appLocation = view.tag.toString().toInt()
                    homeAppClicked(appLocation)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    private fun openClockApp() {
        if (prefs.clockAppPackage.isBlank())
            openAlarmApp(requireContext())
        else
            launchApp(
                "Clock",
                prefs.clockAppPackage,
                prefs.clockAppClassName,
                prefs.clockAppUser
            )
    }

    private fun openCalendarApp() {
        if (prefs.calendarAppPackage.isBlank())
            openCalendar(requireContext())
        else
            launchApp(
                "Calendar",
                prefs.calendarAppPackage,
                prefs.calendarAppClassName,
                prefs.calendarAppUser
            )
    }

    override fun onLongClick(view: View): Boolean {
        when {
            view.id in homeAppViewIds -> {
                val location = view.tag.toString().toInt()
                val rankedApp = dockApps.getOrNull(location - 1)
                if (rankedApp != null) {
                    openAppInfo(requireContext(), rankedApp.user, rankedApp.appPackage)
                } else {
                    val pkg = prefs.getAppPackage(location)
                    if (pkg.isNotBlank()) {
                        openAppInfo(
                            requireContext(),
                            getUserHandleFromString(requireContext(), prefs.getAppUser(location)),
                            pkg,
                        )
                    } else {
                        openAppDrawerOverlay(Constants.FLAG_LAUNCH_APP)
                    }
                }
            }
            view.id == R.id.clock -> {
                showAppList(Constants.FLAG_SET_CLOCK_APP)
                prefs.clockAppPackage = ""
                prefs.clockAppClassName = ""
                prefs.clockAppUser = ""
            }

            view.id == R.id.weather -> {
                showAppList(Constants.FLAG_SET_CALENDAR_APP)
                prefs.calendarAppPackage = ""
                prefs.calendarAppClassName = ""
                prefs.calendarAppUser = ""
            }

            view.id == R.id.tvScreenTime -> {
                showAppList(Constants.FLAG_SET_SCREEN_TIME_APP)
                prefs.screenTimeAppPackage = ""
                prefs.screenTimeAppClassName = ""
                prefs.screenTimeAppUser = ""
            }

            view.id == R.id.setDefaultLauncher -> {
                prefs.hideSetDefaultLauncher = true
                binding.setDefaultLauncher.visibility = View.GONE
                if (viewModel.isOlauncherDefault.value != true) {
                    requireContext().showToast(R.string.set_as_default_launcher)
                    findNavController().navigate(R.id.action_mainFragment_to_settingsFragment)
                }
            }
        }
        return true
    }

    private fun initObservers() {
        viewModel.backToHome.observe(viewLifecycleOwner) {
            closeAppDrawerOverlay()
            hideCollectionPage()
            if (binding.journalPager.currentItem != JournalPages.DAILY) {
                binding.journalPager.setCurrentItem(JournalPages.DAILY, false)
            }
        }

        viewModel.refreshHome.observe(viewLifecycleOwner) {
            populateHomeScreen(it)
            refreshJournal()
        }
        viewModel.topApps.observe(viewLifecycleOwner) { apps ->
            dockApps = apps.orEmpty()
            renderHomeAppsDock()
        }
        viewModel.isOlauncherDefault.observe(viewLifecycleOwner, Observer {
            if (it != true) {
                if (prefs.dailyWallpaper && prefs.appTheme == AppCompatDelegate.MODE_NIGHT_YES) {
                    prefs.dailyWallpaper = false
                    viewModel.cancelWallpaperWorker()
                }
                prefs.homeBottomAlignment = false
            }
            binding.setDefaultLauncher.isVisible = it.not() && prefs.hideSetDefaultLauncher.not()
        })
        viewModel.toggleDateTime.observe(viewLifecycleOwner) {
            populateDateTime()
            updateAddButtonMargin()
        }
        viewModel.screenTimeValue.observe(viewLifecycleOwner) {
            it?.let { binding.tvScreenTime.text = it }
        }
        // Home button for recents feature disabled
        // viewModel.showRecentApps.observe(viewLifecycleOwner) {
        //     binding.recents.performClick()
        // }
    }

    private fun initSwipeTouchListener() {
        val context = requireContext()
        binding.mainLayout.setOnTouchListener(getSwipeGestureListener(context))
        homeAppViews.forEach { appView ->
            appView.setOnTouchListener(getViewSwipeTouchListener(context, appView))
        }
    }

    private fun initClickListeners() {
        binding.lock.setOnClickListener(this)
        // Home button for recents feature disabled
        // binding.recents.setOnClickListener(this)
        binding.clock.setOnClickListener(this)
        binding.weather.setOnClickListener(this)
        binding.clock.setOnLongClickListener(this)
        binding.weather.setOnLongClickListener(this)
        binding.setDefaultLauncher.setOnClickListener(this)
        binding.setDefaultLauncher.setOnLongClickListener(this)
        binding.tvScreenTime.setOnClickListener(this)
        binding.tvScreenTime.setOnLongClickListener(this)
        binding.addBulletButton.setOnClickListener(this)
        binding.addBulletButton.setOnLongClickListener {
            showAskJournalDialog()
            true
        }

        // These fire only on d-pad/keyboard events; touch is consumed by ViewSwipeTouchListener
        homeAppViews.forEach { appView ->
            appView.setOnClickListener(this)
            appView.setOnLongClickListener(this)
        }
    }

    private fun initJournalPager() {
        val adapter = JournalPagerAdapter(
            store = journalStore,
            prefs = prefs,
            onIndex = { showIndexDialog() },
            onToggle = { entry -> toggleJournalEntry(entry) },
            onLongPress = { entry -> showEditBulletDialog(entry) },
            onEmptyLongPress = { openSettings() },
            onEmptySwipeUp = { handleSwipeUp() },
            onEmptySwipeDown = { swipeDownAction() },
        )
        journalPagerAdapter = adapter
        binding.journalPager.adapter = adapter
        binding.journalPager.setCurrentItem(JournalPages.DAILY, false)
        binding.journalPager.offscreenPageLimit = 1
        binding.journalPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                journalPagerAdapter?.onPageSelected(position)
            }
        })
        // Gap between clock and weather (and any uncovered header chrome).
        binding.dateTimeLayout.setWallpaperGestures(
            onLongPress = { openSettings() },
            onSwipeUp = { handleSwipeUp() },
            onSwipeDown = { swipeDownAction() },
        )
    }

    /**
     * 1st swipe up: opens the small 3-row top-apps drawer.
     * 2nd swipe up (while small drawer is open): opens the full app drawer overlay.
     */
    internal fun handleSwipeUp() {
        if (binding.appDrawerOverlay.isVisible) return
        if (!prefs.homeAppsSheetExpanded) {
            setHomeAppsSheetExpanded(true)
        } else {
            openAppDrawerOverlay(Constants.FLAG_LAUNCH_APP, forceShowKeyboard = true)
        }
    }

    private fun openSettings() {
        try {
            findNavController().navigate(R.id.action_mainFragment_to_settingsFragment)
            viewModel.firstOpen(false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun refreshJournal() {
        journalPagerAdapter?.refresh()
        if (binding.collectionOverlay.isVisible) {
            refreshCollectionPage()
        }
    }

    private fun showIndexDialog() {
        IndexDialog.show(
            context = requireContext(),
            tagsWithTasks = journalStore.getTagsWithTasks(),
        ) { destination ->
            showCollectionPage(destination)
        }
    }

    private fun showCollectionPage(destination: IndexDestination) {
        openCollection = destination
        val overlay = binding.collectionOverlay
        if (overlay.childCount == 0) {
            val page = layoutInflater.inflate(R.layout.page_journal_log, overlay, false)
            overlay.addView(page)
            val bulletList = page.findViewById<RecyclerView>(R.id.bulletList)
            val adapter = JournalBulletAdapter(
                onToggle = { entry -> toggleJournalEntry(entry) },
                onLongPress = { entry -> showEditBulletDialog(entry) },
            ).also { it.militaryTime = prefs.journalMilitaryTime }
            collectionBulletAdapter = adapter
            bulletList.layoutManager = LinearLayoutManager(requireContext())
            bulletList.adapter = adapter
            page.findViewById<TextView>(R.id.indexButton).setOnClickListener { showIndexDialog() }
            listOf(
                page.findViewById<View>(R.id.logTitle),
                page.findViewById<View>(R.id.logSubtitle),
                page.findViewById<View>(R.id.emptyHint),
            ).forEach { view ->
                view.setWallpaperGestures(
                    onLongPress = { openSettings() },
                    onSwipeUp = { handleSwipeUp() },
                    onSwipeDown = { swipeDownAction() },
                )
            }
            bulletList.addOnItemTouchListener(
                EmptySpaceGestureListener(
                    recyclerView = bulletList,
                    onLongPress = { openSettings() },
                    onSwipeUp = { handleSwipeUp() },
                    onSwipeDown = { swipeDownAction() },
                )
            )
            page.setWallpaperGestures(
                onLongPress = { openSettings() },
                onSwipeUp = { handleSwipeUp() },
                onSwipeDown = { swipeDownAction() },
            )
        }
        binding.journalPager.isVisible = false
        overlay.isVisible = true
        refreshCollectionPage()
    }

    private fun hideCollectionPage() {
        openCollection = null
        binding.collectionOverlay.isVisible = false
        binding.journalPager.isVisible = true
    }

    private fun refreshCollectionPage() {
        val destination = openCollection ?: return
        val page = binding.collectionOverlay.getChildAt(0) ?: return
        val title = page.findViewById<TextView>(R.id.logTitle)
        val subtitle = page.findViewById<TextView>(R.id.logSubtitle)
        val emptyHint = page.findViewById<TextView>(R.id.emptyHint)
        val entries = when (destination) {
            is IndexDestination.Overdue -> {
                title.setText(R.string.overdue_log)
                subtitle.setText(R.string.overdue_log_subtitle)
                emptyHint.setText(R.string.journal_overdue_empty)
                journalStore.getOverdue()
            }
            is IndexDestination.Unscheduled -> {
                title.setText(R.string.unscheduled_log)
                subtitle.setText(R.string.unscheduled_log_subtitle)
                emptyHint.setText(R.string.journal_unscheduled_empty)
                journalStore.getUnscheduled()
            }
            is IndexDestination.Tag -> {
                title.text = destination.name
                subtitle.setText(R.string.tag_log_subtitle)
                emptyHint.setText(R.string.journal_tag_empty)
                journalStore.getForTag(destination.name)
            }
        }
        emptyHint.isVisible = entries.isEmpty()
        collectionBulletAdapter?.militaryTime = prefs.journalMilitaryTime
        collectionBulletAdapter?.submit(entries.map { JournalListItem.Bullet(it) })
        // Tag with no remaining tasks — leave the page but Index will hide it next open.
        if (destination is IndexDestination.Tag && entries.isEmpty()) {
            // Keep showing empty state; user can Index elsewhere.
        }
    }

    private fun showAskJournalDialog() {
        AskJournalDialog.show(
            context = requireContext(),
            scope = viewLifecycleOwner.lifecycleScope,
            store = journalStore,
            onTaskAdded = { entry ->
                if (entry.type == BulletType.TASK) pushNewGoogleTask(entry)
            },
            onTaskCompleted = { entry ->
                if (!entry.googleTaskId.isNullOrBlank() && prefs.googleTasksConnected) {
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.google_tasks_confirm_title)
                        .setMessage(getString(R.string.google_tasks_confirm_complete, entry.text))
                        .setPositiveButton(R.string.google_tasks_confirm_action) { _, _ ->
                            pushUpdateGoogleTask(entry)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            },
            onChanged = { refreshJournal() },
        )
    }

    private fun showAddBulletDialog() {
        val calendars = CalendarSyncHelper.listEnabledWritableCalendars(requireContext(), prefs)
        val collection = openCollection
        val preselectedTags = when (collection) {
            is IndexDestination.Tag -> listOf(collection.name)
            else -> emptyList()
        }
        AddBulletDialog.show(
            context = requireContext(),
            existingTags = journalStore.getAllTags(),
            calendars = calendars,
            preferredCalendarId = prefs.preferredCalendarId,
            preselectedTags = preselectedTags,
            onSave = { result ->
                val (log, dateKey) = resolveScheduleTarget(result.scheduledDateKey)
                if (result.type == BulletType.EVENT) {
                    beginEventSave(
                        text = result.text,
                        priority = result.priority,
                        log = log,
                        dateKey = dateKey,
                        calendarId = result.calendarId,
                        timeMinutes = result.timeMinutes,
                    )
                } else {
                    val created = journalStore.add(
                        text = result.text,
                        type = result.type,
                        log = log,
                        dateKey = dateKey,
                        priority = result.priority,
                        tags = result.tags,
                        timeMinutes = result.timeMinutes,
                    )
                    if (created.type == BulletType.TASK) {
                        pushNewGoogleTask(created)
                    }
                    refreshJournal()
                }
            },
        )
    }

    /**
     * Empty schedule → Unscheduled. A picked day goes to the Daily log for that
     * dateKey (Monthly already aggregates daily entries for the current month);
     * days in a later month go to the Future log for that month.
     */
    private fun resolveScheduleTarget(scheduledDateKey: String?): Pair<JournalLog, String> {
        if (scheduledDateKey.isNullOrBlank()) {
            return JournalLog.UNSCHEDULED to JournalPages.UNSCHEDULED_KEY
        }
        val monthKey = scheduledDateKey.take(7)
        val currentMonth = journalStore.currentMonthKey()
        return if (monthKey > currentMonth) {
            JournalLog.FUTURE to monthKey
        } else {
            JournalLog.DAILY to scheduledDateKey
        }
    }

    private fun showEditBulletDialog(entry: JournalEntry) {
        val calendars = CalendarSyncHelper.listEnabledWritableCalendars(requireContext(), prefs)
        AddBulletDialog.show(
            context = requireContext(),
            existing = entry,
            existingTags = journalStore.getAllTags(),
            calendars = calendars,
            preferredCalendarId = prefs.preferredCalendarId,
            onSave = { result ->
                saveEditedBullet(
                    original = entry,
                    text = result.text,
                    type = result.type,
                    priority = result.priority,
                    tags = result.tags,
                    calendarId = result.calendarId,
                    scheduledDateKey = result.scheduledDateKey,
                    timeMinutes = result.timeMinutes,
                )
            },
            onDelete = { deleteJournalEntry(entry) },
        )
    }

    private fun saveEditedBullet(
        original: JournalEntry,
        text: String,
        type: BulletType,
        priority: Boolean,
        tags: List<String>,
        calendarId: Long?,
        scheduledDateKey: String?,
        timeMinutes: Int?,
    ) {
        val linkedTaskId = original.googleTaskId
        if (!linkedTaskId.isNullOrBlank() && prefs.googleTasksConnected) {
            val message = if (type == BulletType.TASK) {
                getString(R.string.google_tasks_confirm_edit, text.trim())
            } else {
                getString(R.string.google_tasks_confirm_unlink_delete, original.text)
            }
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.google_tasks_confirm_title)
                .setMessage(message)
                .setPositiveButton(R.string.google_tasks_confirm_action) { _, _ ->
                    applyEditedBullet(
                        original = original,
                        text = text,
                        type = type,
                        priority = priority,
                        tags = tags,
                        calendarId = calendarId,
                        scheduledDateKey = scheduledDateKey,
                        timeMinutes = timeMinutes,
                        syncGoogleTaskConfirmed = true,
                    )
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        applyEditedBullet(
            original = original,
            text = text,
            type = type,
            priority = priority,
            tags = tags,
            calendarId = calendarId,
            scheduledDateKey = scheduledDateKey,
            timeMinutes = timeMinutes,
            syncGoogleTaskConfirmed = false,
        )
    }

    private fun applyEditedBullet(
        original: JournalEntry,
        text: String,
        type: BulletType,
        priority: Boolean,
        tags: List<String>,
        calendarId: Long?,
        scheduledDateKey: String?,
        timeMinutes: Int?,
        syncGoogleTaskConfirmed: Boolean,
    ) {
        val wasEvent = original.type == BulletType.EVENT
        val (log, dateKey) = resolveScheduleTarget(scheduledDateKey)
        val updated = journalStore.update(
            id = original.id,
            text = text,
            type = type,
            priority = priority,
            tags = tags,
            log = log,
            dateKey = dateKey,
            timeMinutes = timeMinutes,
            clearTime = timeMinutes == null,
        ) ?: return

        when {
            // Newly an event (or still unlinked): sync to the chosen calendar when scheduled.
            type == BulletType.EVENT && updated.calendarEventId == null -> {
                if (updated.log != JournalLog.UNSCHEDULED) {
                    beginEventLinkForExisting(updated, calendarId)
                    return
                }
            }
            // Still an event with a calendar link: push title change; maybe move calendar.
            type == BulletType.EVENT && updated.calendarEventId != null -> {
                if (updated.log == JournalLog.UNSCHEDULED) {
                    CalendarSyncHelper.deleteEvent(
                        requireContext(),
                        updated.calendarEventId,
                        fromCalendar = updated.fromCalendar,
                    )
                    journalStore.setCalendarLink(updated.id, null, null, fromCalendar = false)
                } else if (calendarId != null && calendarId != updated.calendarId) {
                    CalendarSyncHelper.deleteEvent(
                        requireContext(),
                        updated.calendarEventId,
                        fromCalendar = updated.fromCalendar,
                    )
                    journalStore.setCalendarLink(updated.id, null, null, fromCalendar = false)
                    beginEventLinkForExisting(
                        journalStore.getById(updated.id) ?: updated,
                        calendarId,
                    )
                    return
                } else {
                    CalendarSyncHelper.updateEvent(requireContext(), updated)
                }
            }
            // Was an event, now something else: drop the calendar event.
            wasEvent && type != BulletType.EVENT -> {
                CalendarSyncHelper.deleteEvent(
                    requireContext(),
                    original.calendarEventId,
                    fromCalendar = original.fromCalendar,
                )
                journalStore.setCalendarLink(updated.id, null, null, fromCalendar = false)
            }
        }

        // Sync Google Tasks changes.
        when {
            syncGoogleTaskConfirmed && type == BulletType.TASK && !updated.googleTaskId.isNullOrBlank() -> {
                pushUpdateGoogleTask(updated)
            }
            syncGoogleTaskConfirmed && type != BulletType.TASK && !original.googleTaskId.isNullOrBlank() -> {
                journalStore.setGoogleTaskLink(updated.id, null, null, fromGoogleTasks = false)
                pushDeleteGoogleTask(original.googleTaskId, original.googleTaskListId)
            }
            type == BulletType.TASK && updated.googleTaskId.isNullOrBlank() -> {
                pushNewGoogleTask(updated)
            }
        }
        refreshJournal()
    }

    private fun beginEventLinkForExisting(entry: JournalEntry, calendarId: Long? = null) {
        val draft = PendingEventDraft(
            text = entry.text,
            priority = entry.priority,
            log = entry.log,
            dateKey = entry.dateKey,
            existingId = entry.id,
            calendarId = calendarId,
            timeMinutes = entry.timeMinutes,
        )
        if (entry.log == JournalLog.UNSCHEDULED) {
            refreshJournal()
            return
        }
        if (!CalendarSyncHelper.hasCalendarPermissions(requireContext())) {
            pendingEventDraft = draft
            calendarPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_CALENDAR,
                    Manifest.permission.WRITE_CALENDAR,
                )
            )
            refreshJournal()
            return
        }
        finishEventSave(draft)
    }

    private fun beginEventSave(
        text: String,
        priority: Boolean,
        log: JournalLog,
        dateKey: String,
        calendarId: Long? = null,
        timeMinutes: Int? = null,
    ) {
        val draft = PendingEventDraft(
            text = text,
            priority = priority,
            log = log,
            dateKey = dateKey,
            calendarId = calendarId,
            timeMinutes = timeMinutes,
        )
        if (log == JournalLog.UNSCHEDULED) {
            // No date yet — keep local only; Index → Unscheduled.
            ensureLocalEventEntry(draft)
            refreshJournal()
            return
        }
        if (!CalendarSyncHelper.hasCalendarPermissions(requireContext())) {
            pendingEventDraft = draft
            calendarPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_CALENDAR,
                    Manifest.permission.WRITE_CALENDAR,
                )
            )
            return
        }
        finishEventSave(draft)
    }

    private fun finishEventSave(draft: PendingEventDraft) {
        val calendars = CalendarSyncHelper.listEnabledWritableCalendars(requireContext(), prefs)
        if (calendars.isEmpty()) {
            ensureLocalEventEntry(draft)
            refreshJournal()
            requireContext().showToast(R.string.event_calendar_none)
            return
        }
        val chosenId = draft.calendarId?.takeIf { id -> calendars.any { it.id == id } }
        if (chosenId != null) {
            prefs.preferredCalendarId = chosenId
            saveEventToJournalAndCalendar(draft, chosenId)
            return
        }
        // Fallback: previous post-save picker when no calendar was chosen in the sheet.
        CalendarPickerDialog.show(
            context = requireContext(),
            calendars = calendars,
            preferredId = prefs.preferredCalendarId,
            onPick = { calendar ->
                prefs.preferredCalendarId = calendar.id
                saveEventToJournalAndCalendar(draft, calendar.id)
            },
            onCancel = {
                ensureLocalEventEntry(draft)
                refreshJournal()
            },
        )
    }

    private fun showCalendarPickerAndSave(draft: PendingEventDraft) {
        finishEventSave(draft)
    }

    private fun ensureLocalEventEntry(draft: PendingEventDraft): JournalEntry {
        val existingId = draft.existingId
        if (existingId != null) {
            return journalStore.update(
                id = existingId,
                text = draft.text,
                type = BulletType.EVENT,
                priority = draft.priority,
                log = draft.log,
                dateKey = draft.dateKey,
                timeMinutes = draft.timeMinutes,
                clearTime = draft.timeMinutes == null,
            ) ?: journalStore.add(
                text = draft.text,
                type = BulletType.EVENT,
                log = draft.log,
                dateKey = draft.dateKey,
                priority = draft.priority,
                timeMinutes = draft.timeMinutes,
            )
        }
        return journalStore.add(
            text = draft.text,
            type = BulletType.EVENT,
            log = draft.log,
            dateKey = draft.dateKey,
            priority = draft.priority,
            timeMinutes = draft.timeMinutes,
        )
    }

    private fun saveEventToJournalAndCalendar(draft: PendingEventDraft, calendarId: Long) {
        val entry = ensureLocalEventEntry(draft)
        val eventId = CalendarSyncHelper.insertEvent(requireContext(), entry, calendarId)
        if (eventId != null) {
            journalStore.setCalendarLink(entry.id, eventId, calendarId, fromCalendar = false)
            requireContext().showToast(R.string.event_synced_to_calendar)
        } else {
            requireContext().showToast(R.string.event_calendar_sync_failed)
        }
        pullCalendarEventsIntoJournal()
        refreshJournal()
    }

    private fun pullCalendarEventsIntoJournal() {
        if (!::journalStore.isInitialized) return
        if (!CalendarSyncHelper.hasCalendarPermissions(requireContext())) return
        CalendarSyncHelper.syncIntoJournal(requireContext(), journalStore)
    }

    private fun pullGoogleTasksIntoJournal() {
        if (!::journalStore.isInitialized || !prefs.googleTasksConnected) return
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val token = GoogleTasksAuthHelper.getAccessTokenSilently(ctx) ?: return@launch
            val changed = GoogleTasksSyncHelper.syncIntoJournal(
                store = journalStore,
                accessToken = token,
                taskListId = prefs.googleTasksListId,
            )
            if (changed && isAdded && _binding != null) {
                refreshJournal()
            }
        }
    }

    private fun pushNewGoogleTask(entry: JournalEntry) {
        if (!prefs.googleTasksConnected || entry.type != BulletType.TASK) return
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val token = GoogleTasksAuthHelper.getAccessTokenSilently(ctx) ?: return@launch
            val listId = prefs.googleTasksListId
            val remoteId = GoogleTasksSyncHelper.createTask(token, listId, entry)
            if (!remoteId.isNullOrBlank()) {
                journalStore.setGoogleTaskLink(
                    id = entry.id,
                    googleTaskId = remoteId,
                    googleTaskListId = listId,
                    fromGoogleTasks = false,
                )
            }
        }
    }

    private fun pushUpdateGoogleTask(entry: JournalEntry) {
        if (!prefs.googleTasksConnected || entry.googleTaskId.isNullOrBlank()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val token = GoogleTasksAuthHelper.getAccessTokenSilently(ctx) ?: return@launch
            val listId = entry.googleTaskListId ?: prefs.googleTasksListId
            GoogleTasksSyncHelper.updateTask(token, listId, entry)
        }
    }

    private fun pushDeleteGoogleTask(googleTaskId: String?, googleTaskListId: String?) {
        if (!prefs.googleTasksConnected || googleTaskId.isNullOrBlank()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val token = GoogleTasksAuthHelper.getAccessTokenSilently(ctx) ?: return@launch
            val listId = googleTaskListId ?: prefs.googleTasksListId
            GoogleTasksSyncHelper.deleteTask(token, listId, googleTaskId)
        }
    }

    private fun toggleJournalEntry(entry: JournalEntry) {
        if (entry.type != BulletType.TASK) return
        if (!entry.googleTaskId.isNullOrBlank() && prefs.googleTasksConnected) {
            val message = if (entry.completed) {
                getString(R.string.google_tasks_confirm_reopen, entry.text)
            } else {
                getString(R.string.google_tasks_confirm_complete, entry.text)
            }
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.google_tasks_confirm_title)
                .setMessage(message)
                .setPositiveButton(R.string.google_tasks_confirm_action) { _, _ ->
                    val updated = journalStore.toggleCompleted(entry.id)
                    refreshJournal()
                    if (updated != null) pushUpdateGoogleTask(updated)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        journalStore.toggleCompleted(entry.id)
        refreshJournal()
    }

    private fun startShakeToClear() {
        if (shakeDetector != null) return
        val sensorManager = requireContext().getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return
        shakeDetector = ShakeDetector(
            sensorManager,
            onShake = {
                if (!isAdded || _binding == null) return@ShakeDetector
                if (!requireActivity().hasWindowFocus()) return@ShakeDetector
                if (clearFinishedDialog?.isShowing == true) return@ShakeDetector
                showClearFinishedDialog()
            },
        ).also { it.start() }
    }

    private fun stopShakeToClear() {
        shakeDetector?.stop()
        shakeDetector = null
    }

    private fun showClearFinishedDialog() {
        val finishedEntries = journalStore.getAll().filter { it.isFinishedTask() }
        val linkedGoogleTasks = if (prefs.googleTasksConnected) {
            finishedEntries.filter { !it.googleTaskId.isNullOrBlank() }
        } else {
            emptyList()
        }
        clearFinishedDialog = ClearFinishedDialog.show(
            context = requireContext(),
            finishedCount = finishedEntries.size,
            googleTasksCount = linkedGoogleTasks.size,
        ) {
            val removed = journalStore.deleteCompletedTasks()
            refreshJournal()
            if (linkedGoogleTasks.isNotEmpty()) {
                viewLifecycleOwner.lifecycleScope.launch {
                    val ctx = context ?: return@launch
                    val token = GoogleTasksAuthHelper.getAccessTokenSilently(ctx) ?: return@launch
                    linkedGoogleTasks.forEach { entry ->
                        val listId = entry.googleTaskListId ?: prefs.googleTasksListId
                        GoogleTasksSyncHelper.deleteTask(token, listId, entry.googleTaskId)
                    }
                }
            }
            if (removed > 0) {
                requireContext().showToast(
                    resources.getQuantityString(R.plurals.clear_finished_deleted, removed, removed),
                )
            }
        }.also { dialog ->
            dialog.setOnDismissListener {
                if (clearFinishedDialog === dialog) clearFinishedDialog = null
            }
        }
    }

    private fun deleteJournalEntry(entry: JournalEntry) {
        if (entry.type == BulletType.TASK && !entry.googleTaskId.isNullOrBlank() && prefs.googleTasksConnected) {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.google_tasks_confirm_title)
                .setMessage(getString(R.string.google_tasks_confirm_delete, entry.text))
                .setPositiveButton(R.string.delete_entry) { _, _ ->
                    journalStore.deleteUserEntry(entry.id)
                    pushDeleteGoogleTask(entry.googleTaskId, entry.googleTaskListId)
                    requireContext().showToast(R.string.entry_deleted)
                    refreshJournal()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        if (entry.type == BulletType.EVENT) {
            CalendarSyncHelper.deleteEvent(
                requireContext(),
                entry.calendarEventId,
                fromCalendar = entry.fromCalendar,
            )
        }
        journalStore.deleteUserEntry(entry.id)
        requireContext().showToast(R.string.entry_deleted)
        refreshJournal()
    }

    private fun applyHomeScrim() {
        binding.homeScrim.isVisible = prefs.homeScrimEnabled
    }

    private fun populateDateTime() {
        val showClock = prefs.dateTimeVisibility != Constants.DateTime.OFF
        binding.dateTimeLayout.isVisible = showClock
        binding.clock.isVisible = showClock
        binding.date.isVisible = false

        if (showClock) {
            WeatherHelper.cachedDisplayText(prefs)?.let { text ->
                binding.weather.text = text
                binding.weather.isVisible = true
            }
            ensureWeatherPermissionAndRefresh()
        } else {
            binding.weather.isVisible = false
        }
        updateAddButtonMargin()
    }

    private fun ensureWeatherPermissionAndRefresh() {
        if (WeatherHelper.hasLocationPermission(requireContext())) {
            refreshWeather()
            return
        }
        // Ask once per process session when the clock header is visible.
        if (!locationPermissionRequested) {
            locationPermissionRequested = true
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                )
            )
        }
    }

    private fun refreshWeather() {
        viewLifecycleOwner.lifecycleScope.launch {
            val text = WeatherHelper.refresh(requireContext(), prefs)
            if (!isAdded || _binding == null) return@launch
            if (text.isNullOrBlank() || prefs.dateTimeVisibility == Constants.DateTime.OFF) {
                binding.weather.isVisible = false
            } else {
                binding.weather.text = text
                binding.weather.isVisible = true
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun populateScreenTime() {
        if (requireContext().appUsagePermissionGranted().not()) return

        viewModel.getTodaysScreenTime()
        binding.tvScreenTime.visibility = View.VISIBLE

        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val horizontalMargin = if (isLandscape) 64.dpToPx() else 10.dpToPx()
        val marginTop = if (isLandscape) 40.dpToPx() else 44.dpToPx()
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = marginTop
            marginStart = horizontalMargin
            marginEnd = horizontalMargin
            // Keep screen time away from the weather on the right edge.
            gravity = Gravity.START
        }
        binding.tvScreenTime.layoutParams = params
        binding.tvScreenTime.setPadding(10.dpToPx())
    }

    private fun populateHomeScreen(appCountUpdated: Boolean) {
        if (appCountUpdated) hideHomeApps()
        applyHomeScrim()
        populateDateTime()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            populateScreenTime()

        // Always show the 5×3 home apps sheet (ranked by most-used / most-opened apps).
        if (prefs.homeAppsNum <= 0) prefs.homeAppsNum = Constants.MAX_HOME_APPS
        binding.homeAppsBottomSheet.isVisible = true

        renderHomeAppsDock()
        applyHomeAppsSheetExpanded(prefs.homeAppsSheetExpanded)
    }

    private fun renderHomeAppsDock() {
        if (!::homeAppViews.isInitialized) return
        if (dockApps.isNotEmpty()) {
            for (index in 0 until Constants.MAX_HOME_APPS) {
                val appView = homeAppViews[index]
                val app = dockApps.getOrNull(index)
                if (app != null) {
                    setHomeAppIcon(
                        imageView = appView,
                        appName = app.appLabel,
                        packageName = app.appPackage,
                        activityClassName = app.activityClassName,
                        userString = app.user.toString(),
                        isShortcut = false,
                        shortcutId = null,
                    )
                } else {
                    showEmptyHomeAppSlot(appView)
                }
            }
        } else {
            for (location in 1..Constants.MAX_HOME_APPS) {
                val appView = homeAppViews[location - 1]
                if (!setHomeAppIcon(
                        appView,
                        prefs.getAppName(location),
                        prefs.getAppPackage(location),
                        prefs.getAppActivityClassName(location),
                        prefs.getAppUser(location),
                        prefs.getIsShortcut(location),
                        prefs.getShortcutId(location),
                    )
                ) {
                    prefs.clearHomeApp(location)
                }
            }
        }
    }

    private fun initHomeAppsSheet() {
        val handleGestures = object : OnSwipeTouchListener(requireContext()) {
            override fun onSwipeUp() {
                super.onSwipeUp()
                handleSwipeUp()
            }

            override fun onSwipeDown() {
                super.onSwipeDown()
                if (binding.appDrawerOverlay.isVisible) {
                    closeAppDrawerOverlay()
                } else if (prefs.homeAppsSheetExpanded) {
                    setHomeAppsSheetExpanded(false)
                }
            }

            override fun onClick() {
                super.onClick()
                if (binding.appDrawerOverlay.isVisible) {
                    closeAppDrawerOverlay()
                    return
                }
                setHomeAppsSheetExpanded(!prefs.homeAppsSheetExpanded)
            }
        }
        binding.homeAppsSheetHandleArea.setOnTouchListener(handleGestures)
        binding.mainLayout.layoutTransition?.apply {
            disableTransitionType(LayoutTransition.CHANGE_APPEARING)
            disableTransitionType(LayoutTransition.CHANGE_DISAPPEARING)
        }
        binding.homeAppsBottomSheet.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (!isAdded || _binding == null) return@addOnLayoutChangeListener
            if (bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener
            updateDrawerOverlayPadding()
            updateAddButtonMargin()
        }
    }

    private fun setHomeAppsSheetExpanded(expanded: Boolean) {
        if (prefs.homeAppsNum <= 0) return
        prefs.homeAppsSheetExpanded = expanded
        applyHomeAppsSheetExpanded(expanded)
    }

    private fun applyHomeAppsSheetExpanded(expanded: Boolean) {
        val visibleCount = if (expanded) Constants.MAX_HOME_APPS else Constants.HOME_APPS_COLLAPSED_COUNT
        homeAppViews.forEachIndexed { index, appView ->
            appView.isVisible = index < visibleCount
        }
        binding.homeAppsRow2.isVisible = expanded
        binding.homeAppsRow3.isVisible = expanded
        binding.homeAppsSheetHandleArea.contentDescription = getString(
            if (expanded) R.string.collapse_apps_sheet else R.string.expand_apps_sheet
        )
        binding.homeAppsBottomSheet.requestLayout()
    }

    private fun dockLaidOutHeight(): Int {
        if (!binding.homeAppsBottomSheet.isVisible) return 0
        val measured = binding.homeAppsBottomSheet.measuredHeight
        return if (measured > 0) measured else binding.homeAppsBottomSheet.height
    }

    private fun updateAddButtonMargin() {
        val sheetVisible = binding.homeAppsBottomSheet.isVisible
        val sheetHeight = dockLaidOutHeight()
        val fabMargin = if (sheetVisible) {
            (if (sheetHeight > 0) sheetHeight else collapsedSheetFallbackMargin()) + 12.dpToPx()
        } else {
            48.dpToPx()
        }
        val pagerMargin = if (sheetVisible) {
            (if (sheetHeight > 0) sheetHeight else collapsedSheetFallbackMargin()) + 24.dpToPx()
        } else {
            72.dpToPx()
        }
        val params = binding.addBulletButton.layoutParams as FrameLayout.LayoutParams
        if (params.bottomMargin != fabMargin) {
            params.bottomMargin = fabMargin
            binding.addBulletButton.layoutParams = params
        }
        val pagerParams = binding.journalPager.layoutParams as FrameLayout.LayoutParams
        val topMargin = if (binding.dateTimeLayout.isVisible) {
            resources.getDimensionPixelSize(R.dimen.journal_pager_top_with_clock)
        } else {
            resources.getDimensionPixelSize(R.dimen.journal_pager_top)
        }
        if (pagerParams.bottomMargin != pagerMargin || pagerParams.topMargin != topMargin) {
            pagerParams.bottomMargin = pagerMargin
            pagerParams.topMargin = topMargin
            binding.journalPager.layoutParams = pagerParams
        }
        val collectionParams = binding.collectionOverlay.layoutParams as FrameLayout.LayoutParams
        if (collectionParams.bottomMargin != pagerMargin || collectionParams.topMargin != topMargin) {
            collectionParams.bottomMargin = pagerMargin
            collectionParams.topMargin = topMargin
            binding.collectionOverlay.layoutParams = collectionParams
        }
    }

    private fun collapsedSheetFallbackMargin(): Int =
        if (prefs.homeAppsSheetExpanded) 240.dpToPx() else 110.dpToPx()

    private fun setHomeAppIcon(
        imageView: ImageView,
        appName: String,
        packageName: String,
        activityClassName: String?,
        userString: String,
        isShortcut: Boolean,
        shortcutId: String?,
    ): Boolean {
        val userHandle = getUserHandleFromString(requireContext(), userString)
        imageView.contentDescription = appName.ifBlank { getString(R.string.app) }
        imageView.imageTintList = null

        if (isShortcut) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) {
                showEmptyHomeAppSlot(imageView)
                return false
            }
            val launcherApps = requireContext().getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
            val query = LauncherApps.ShortcutQuery().apply {
                setPackage(packageName)
                setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
            }

            try {
                val shortcuts = launcherApps.getShortcuts(query, userHandle)
                if (shortcuts?.any { it.id == shortcutId } == true) {
                    val icon = requireContext().getShortcutIconDrawable(
                        packageName,
                        shortcutId.orEmpty(),
                        userHandle
                    )
                    if (icon != null) {
                        imageView.setImageDrawable(icon)
                        imageView.setBlackAndWhite(true)
                    } else {
                        showEmptyHomeAppSlot(imageView)
                    }
                    return true
                }
                showEmptyHomeAppSlot(imageView)
                return false
            } catch (e: Exception) {
                e.printStackTrace()
                showEmptyHomeAppSlot(imageView)
                return false
            }
        }

        if (packageName.isNotBlank() && isPackageInstalled(requireContext(), packageName, userString)) {
            val icon = requireContext().getAppIconDrawable(
                packageName,
                userHandle,
                activityClassName,
                prefs.iconPackPackage,
            )
            if (icon != null) {
                imageView.setImageDrawable(icon)
                imageView.setBlackAndWhite(true)
            } else {
                showEmptyHomeAppSlot(imageView)
            }
            return true
        }

        showEmptyHomeAppSlot(imageView)
        return packageName.isBlank()
    }

    private fun showEmptyHomeAppSlot(imageView: ImageView) {
        imageView.imageTintList = null
        imageView.setImageResource(R.drawable.ic_home_app_empty)
        imageView.setBlackAndWhite(false)
        imageView.contentDescription = getString(R.string.app)
    }

    private fun hideHomeApps() {
        homeAppViews.forEach {
            it.visibility = View.GONE
            it.setImageDrawable(null)
        }
        binding.homeAppsBottomSheet.isVisible = false
        updateAddButtonMargin()
    }

    private fun launchAppOrShortcut(
        appName: String,
        packageName: String,
        activityClassName: String?,
        shortcutId: String?,
        isShortcut: Boolean,
        userString: String,
        fallback: (() -> Unit)? = null,
    ) {
        if (appName.isEmpty()) {
            showLongPressToast()
            return
        }
        if (isShortcut && !shortcutId.isNullOrEmpty()) {
            launchShortcut(
                packageName = packageName,
                shortcutId = shortcutId,
                shortcutLabel = appName,
                userString = userString
            )
        } else if (packageName.isNotEmpty()) {
            launchApp(
                appName = appName,
                packageName = packageName,
                activityClassName = activityClassName,
                userString = userString
            )
        } else {
            fallback?.invoke()
        }
    }

    private fun launchShortcut(shortcutId: String, packageName: String, shortcutLabel: String, userString: String) {
        collapseHomeAppsSheet()
        viewModel.selectedApp(
            AppModel.PinnedShortcut(
                shortcutId = shortcutId,
                appLabel = shortcutLabel,
                user = getUserHandleFromString(requireContext(), userString),
                key = null,
                appPackage = packageName,
                isNew = false,
            ),
            Constants.FLAG_LAUNCH_APP
        )
    }

    private fun launchApp(appName: String, packageName: String, activityClassName: String?, userString: String) {
        collapseHomeAppsSheet()
        viewModel.selectedApp(
            AppModel.App(
                appLabel = appName,
                key = null,
                appPackage = packageName,
                activityClassName = activityClassName,
                isNew = false,
                user = getUserHandleFromString(requireContext(), userString)
            ),
            Constants.FLAG_LAUNCH_APP
        )
    }

    private fun homeAppClicked(location: Int) {
        val rankedApp = dockApps.getOrNull(location - 1)
        if (rankedApp != null) {
            launchApp(
                appName = rankedApp.appLabel,
                packageName = rankedApp.appPackage,
                activityClassName = rankedApp.activityClassName,
                userString = rankedApp.user.toString(),
            )
            return
        }
        launchAppOrShortcut(
            appName = prefs.getAppName(location),
            packageName = prefs.getAppPackage(location),
            activityClassName = prefs.getAppActivityClassName(location),
            shortcutId = prefs.getShortcutId(location),
            isShortcut = prefs.getIsShortcut(location),
            userString = prefs.getAppUser(location)
        )
    }

    private fun collapseHomeAppsSheet() {
        if (prefs.homeAppsSheetExpanded) setHomeAppsSheetExpanded(false)
    }

    private fun openSwipeRightApp() {
        if (!prefs.swipeRightEnabled) return
        launchAppOrShortcut(
            appName = prefs.appNameSwipeRight,
            packageName = prefs.appPackageSwipeRight,
            activityClassName = prefs.appActivityClassNameRight,
            shortcutId = prefs.shortcutIdSwipeRight,
            isShortcut = prefs.isShortcutSwipeRight,
            userString = prefs.appUserSwipeRight,
            fallback = { openDialerApp(requireContext()) }
        )
    }

    private fun openSwipeLeftApp() {
        if (!prefs.swipeLeftEnabled) return
        launchAppOrShortcut(
            appName = prefs.appNameSwipeLeft,
            packageName = prefs.appPackageSwipeLeft,
            activityClassName = prefs.appActivityClassNameSwipeLeft,
            shortcutId = prefs.shortcutIdSwipeLeft,
            isShortcut = prefs.isShortcutSwipeLeft,
            userString = prefs.appUserSwipeLeft,
            fallback = { openCameraApp(requireContext()) }
        )
    }

    private fun showAppList(flag: Int, rename: Boolean = false, includeHiddenApps: Boolean = false) {
        // Clock/calendar/screen-time and settings still use the nav drawer.
        // Home grid launch + home-slot assignment use the overlay so the dock stays droppable.
        if (flag == Constants.FLAG_LAUNCH_APP || flag in Constants.FLAG_SET_HOME_APP_1..Constants.FLAG_SET_HOME_APP_15) {
            openAppDrawerOverlay(flag, rename, includeHiddenApps)
            return
        }
        viewModel.getAppList(includeHiddenApps)
        try {
            findNavController().navigate(
                R.id.action_mainFragment_to_appListFragment,
                bundleOf(
                    Constants.Key.FLAG to flag,
                    Constants.Key.RENAME to rename
                )
            )
        } catch (e: Exception) {
            findNavController().navigate(
                R.id.appListFragment,
                bundleOf(
                    Constants.Key.FLAG to flag,
                    Constants.Key.RENAME to rename
                )
            )
            e.printStackTrace()
        }
    }

    fun openAppDrawerOverlay(
        flag: Int = Constants.FLAG_LAUNCH_APP,
        rename: Boolean = false,
        includeHiddenApps: Boolean = false,
        forceShowKeyboard: Boolean = false,
    ) {
        viewModel.getAppList(includeHiddenApps)
        val drawer = AppDrawerFragment().apply {
            arguments = bundleOf(
                Constants.Key.FLAG to flag,
                Constants.Key.RENAME to rename,
                Constants.Key.OVERLAY to true,
                Constants.Key.SHOW_KEYBOARD to forceShowKeyboard,
            )
        }
        childFragmentManager.beginTransaction()
            .replace(R.id.appDrawerOverlay, drawer, "home_app_drawer")
            .commitAllowingStateLoss()
        binding.appDrawerOverlay.isVisible = true
        if (flag in Constants.FLAG_SET_HOME_APP_1..Constants.FLAG_SET_HOME_APP_15) {
            if (!prefs.homeAppsSheetExpanded) setHomeAppsSheetExpanded(true)
        } else if (flag == Constants.FLAG_LAUNCH_APP) {
            collapseHomeAppsSheet()
        }
        updateDrawerOverlayPadding()
    }

    fun closeAppDrawerOverlay() {
        val existing = childFragmentManager.findFragmentByTag("home_app_drawer")
        if (existing != null) {
            childFragmentManager.beginTransaction()
                .remove(existing)
                .commitAllowingStateLoss()
        }
        binding.appDrawerOverlay.isVisible = false
    }

    private fun updateDrawerOverlayPadding() {
        val sheetHeight = dockLaidOutHeight()
        if (sheetHeight > 0) {
            binding.appDrawerOverlay.setPadding(0, 0, 0, sheetHeight)
        }
    }

    private fun initHomeAppDragListeners() {
        homeAppViews.forEach { appView ->
            appView.setOnDragListener { view, event ->
                val location = view.tag?.toString()?.toIntOrNull() ?: return@setOnDragListener false
                when (event.action) {
                    DragEvent.ACTION_DRAG_STARTED ->
                        event.clipDescription?.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) == true

                    DragEvent.ACTION_DRAG_ENTERED -> {
                        view.alpha = 0.45f
                        true
                    }

                    DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                        view.alpha = 1f
                        true
                    }

                    DragEvent.ACTION_DROP -> {
                        view.alpha = 1f
                        val appModel = event.localState as? AppModel ?: return@setOnDragListener false
                        if (appModel is AppModel.PrivateSpaceHeader) return@setOnDragListener false
                        viewModel.selectedApp(appModel, location)
                        closeAppDrawerOverlay()
                        true
                    }

                    else -> true
                }
            }
        }
    }

    private fun swipeDownAction() {
        // Drawer / expanded sheet consume swipe-down; system notifications only when closed.
        if (binding.appDrawerOverlay.isVisible) {
            closeAppDrawerOverlay()
            return
        }
        if (prefs.homeAppsSheetExpanded) {
            setHomeAppsSheetExpanded(false)
            return
        }
        when (prefs.swipeDownAction) {
            Constants.SwipeDownAction.SEARCH -> openSearch(requireContext())
            else -> expandNotificationDrawer(requireContext())
        }
    }

    private fun lockPhone() {
        requireActivity().runOnUiThread {
            try {
                deviceManager.lockNow()
            } catch (e: SecurityException) {
                requireContext().showToast(getString(R.string.please_turn_on_double_tap_to_unlock), Toast.LENGTH_LONG)
                findNavController().navigate(R.id.action_mainFragment_to_settingsFragment)
            } catch (e: Exception) {
                requireContext().showToast(getString(R.string.launcher_failed_to_lock_device), Toast.LENGTH_LONG)
                prefs.lockModeOn = false
            }
        }
    }

    private fun showStatusBar() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            requireActivity().window.insetsController?.show(WindowInsets.Type.statusBars())
        else
            @Suppress("DEPRECATION", "InlinedApi")
            requireActivity().window.decorView.apply {
                systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            }
    }

    private fun hideStatusBar() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            requireActivity().window.insetsController?.hide(WindowInsets.Type.statusBars())
        else {
            @Suppress("DEPRECATION")
            requireActivity().window.decorView.apply {
                systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE or View.SYSTEM_UI_FLAG_FULLSCREEN
            }
        }
    }

    private fun changeAppTheme() {
        if (prefs.dailyWallpaper.not()) return
        val changedAppTheme = getChangedAppTheme(requireContext(), prefs.appTheme)
        prefs.appTheme = changedAppTheme
        if (prefs.dailyWallpaper) {
            setPlainWallpaperByTheme(requireContext(), changedAppTheme)
            viewModel.setWallpaperWorker()
        }
        requireActivity().recreate()
    }

    private fun openScreenTimeDigitalWellbeing() {
        if (prefs.screenTimeAppPackage.isNotBlank()) {
            launchApp(
                "Screen Time",
                prefs.screenTimeAppPackage,
                prefs.screenTimeAppClassName,
                prefs.screenTimeAppUser
            )
            return
        }
        val intent = Intent()
        try {
            intent.setClassName(
                Constants.DIGITAL_WELLBEING_PACKAGE_NAME,
                Constants.DIGITAL_WELLBEING_ACTIVITY
            )
            startActivity(intent)
        } catch (e: Exception) {
            e.printStackTrace()
            try {
                intent.setClassName(
                    Constants.DIGITAL_WELLBEING_SAMSUNG_PACKAGE_NAME,
                    Constants.DIGITAL_WELLBEING_SAMSUNG_ACTIVITY
                )
                startActivity(intent)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun showLongPressToast() = requireContext().showToast(getString(R.string.long_press_to_select_app))

    private fun textOnClick(view: View) = onClick(view)

    private fun textOnLongClick(view: View) = onLongClick(view)

    private fun getSwipeGestureListener(context: Context): View.OnTouchListener {
        return object : OnSwipeTouchListener(context) {
            // Horizontal swipes navigate journal pages via ViewPager2.
            // Left/right app shortcuts remain available from dock icon swipes.

            override fun onSwipeUp() {
                super.onSwipeUp()
                handleSwipeUp()
            }

            override fun onSwipeDown() {
                super.onSwipeDown()
                swipeDownAction()
            }

            override fun onLongClick() {
                super.onLongClick()
                openSettings()
            }

            override fun onDoubleClick() {
                super.onDoubleClick()
                if (!prefs.lockModeOn) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                    binding.lock.performClick()
                else
                    lockPhone()
            }

            override fun onClick() {
                super.onClick()
                viewModel.checkForMessages.call()
            }
        }
    }

    private fun getViewSwipeTouchListener(context: Context, view: View): View.OnTouchListener {
        return object : ViewSwipeTouchListener(context, view) {
            override fun onSwipeLeft() {
                super.onSwipeLeft()
                if (binding.appDrawerOverlay.isVisible) return
                openSwipeLeftApp()
            }

            override fun onSwipeRight() {
                super.onSwipeRight()
                if (binding.appDrawerOverlay.isVisible) return
                openSwipeRightApp()
            }

            override fun onSwipeUp() {
                super.onSwipeUp()
                handleSwipeUp()
            }

            override fun onSwipeDown() {
                super.onSwipeDown()
                swipeDownAction()
            }

            override fun onLongClick(view: View) {
                super.onLongClick(view)
                textOnLongClick(view)
            }

            override fun onClick(view: View) {
                super.onClick(view)
                textOnClick(view)
            }
        }
    }

    override fun onDestroyView() {
        clearFinishedDialog?.dismiss()
        clearFinishedDialog = null
        stopShakeToClear()
        super.onDestroyView()
        _binding = null
    }
}