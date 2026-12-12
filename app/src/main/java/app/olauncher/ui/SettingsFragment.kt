package app.olauncher.ui

import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import app.olauncher.BuildConfig
import app.olauncher.MainViewModel
import app.olauncher.R
import app.olauncher.data.Constants
import app.olauncher.data.JournalStore
import app.olauncher.data.Prefs
import app.olauncher.databinding.FragmentSettingsBinding
import app.olauncher.helper.GoogleCalendarSyncHelper
import app.olauncher.helper.GoogleTasksAuthHelper
import app.olauncher.helper.GoogleTasksSyncHelper
import app.olauncher.helper.IconPackHelper
import app.olauncher.helper.animateAlpha
import app.olauncher.helper.appUsagePermissionGranted
import app.olauncher.helper.getColorFromAttr
import app.olauncher.helper.isAccessServiceEnabled
import app.olauncher.helper.isDarkThemeOn
import app.olauncher.helper.isEinkDisplay
import app.olauncher.helper.isOlauncherDefault
import app.olauncher.helper.isTablet
import app.olauncher.helper.openAppInfo
import app.olauncher.helper.openUrl
import app.olauncher.helper.setPlainWallpaper
import app.olauncher.helper.showToast
import app.olauncher.listener.DeviceAdmin
import kotlinx.coroutines.launch

class SettingsFragment : BaseFragment(), View.OnClickListener, View.OnLongClickListener {

    private lateinit var prefs: Prefs
    private lateinit var viewModel: MainViewModel
    private lateinit var deviceManager: DevicePolicyManager
    private lateinit var componentName: ComponentName

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private val googleTasksConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (::viewModel.isInitialized) {
            viewModel.isGoogleAuthInProgress = false
        }
        when (val outcome = GoogleTasksAuthHelper.handleAuthorizationResultOutcome(
            requireContext(),
            result.resultCode,
            result.data,
        )) {
            is GoogleTasksAuthHelper.AuthOutcome.Authorized -> {
                onGoogleTasksAuthorized(outcome.accessToken)
            }
            is GoogleTasksAuthHelper.AuthOutcome.Failed -> {
                populateGoogleTasks()
                populateSyncCalendars()
                requireContext().showToast(outcome.message, Toast.LENGTH_LONG)
            }
            is GoogleTasksAuthHelper.AuthOutcome.NeedsConsent -> {
                populateGoogleTasks()
                populateSyncCalendars()
                requireContext().showToast(R.string.google_tasks_auth_failed, Toast.LENGTH_LONG)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = Prefs(requireContext())
        viewModel = activity?.run {
            ViewModelProvider(this)[MainViewModel::class.java]
        } ?: throw Exception("Invalid Activity")
        viewModel.isOlauncherDefault()

        deviceManager = requireContext().getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        componentName = ComponentName(requireContext(), DeviceAdmin::class.java)
        checkAdminPermission()

        populateKeyboardText()
        populateScreenTimeOnOff()
        populateLockSettings()
        populateWallpaperText()
        populateAppThemeText()
        populateIconPackText()
        populateTextSize()
        populateStatusBar()
        populateDateTime()
        populateJournalTimeFormat()
        populateHomeScrim()
        populateSyncCalendars()
        populateGoogleTasks()
        populateSwipeApps()
        populateSwipeDownAction()
        initClickListeners()
        initObservers()
    }

    override fun onClick(view: View) {
        binding.dateTimeSelectLayout.visibility = View.GONE
        binding.journalTimeFormatSelectLayout.visibility = View.GONE
        binding.appThemeSelectLayout.visibility = View.GONE
        binding.swipeDownSelectLayout.visibility = View.GONE
        if (view.id != R.id.textSizeMinus && view.id != R.id.textSizePlus) {
            if (binding.textSizesLayout.isVisible) {
                binding.textSizesLayout.visibility = View.GONE
                applyTextSizeScale()
            }
        }

        when (view.id) {
            R.id.olauncherHiddenApps -> showHiddenApps()
            R.id.screenTimeOnOff -> viewModel.showDialog.postValue(Constants.Dialog.DIGITAL_WELLBEING)
            R.id.appInfo -> openAppInfo(requireContext(), Process.myUserHandle(), BuildConfig.APPLICATION_ID)
            R.id.setLauncher -> viewModel.resetLauncherLiveData.call()
            R.id.toggleLock -> toggleLockMode()
            R.id.autoShowKeyboard -> toggleKeyboardText()
            R.id.dailyWallpaperUrl -> requireContext().openUrl(prefs.dailyWallpaperUrl)
            R.id.dailyWallpaper -> toggleDailyWallpaperUpdate()
            R.id.homeScrim -> toggleHomeScrim()
            R.id.syncCalendars -> openSyncCalendarPicker()
            R.id.googleTasksSignInButton -> startGoogleTasksSignIn()
            R.id.googleTasksStatus -> handleGoogleTasksStatusClick()
            R.id.statusBar -> toggleStatusBar()
            R.id.dateTime -> binding.dateTimeSelectLayout.visibility = View.VISIBLE
            R.id.dateTimeOn -> toggleDateTime(Constants.DateTime.ON)
            R.id.dateTimeOff -> toggleDateTime(Constants.DateTime.OFF)
            R.id.journalTimeFormat -> binding.journalTimeFormatSelectLayout.visibility = View.VISIBLE
            R.id.journalTimeMilitary -> toggleJournalTimeFormat(military = true)
            R.id.journalTime12Hour -> toggleJournalTimeFormat(military = false)
            R.id.appThemeText -> binding.appThemeSelectLayout.visibility = View.VISIBLE
            R.id.iconPackText -> showIconPackPicker()
            R.id.themeLight -> updateTheme(AppCompatDelegate.MODE_NIGHT_NO)
            R.id.themeDark -> updateTheme(AppCompatDelegate.MODE_NIGHT_YES)
            R.id.themeSystem -> updateTheme(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
            R.id.textSizeValue -> binding.textSizesLayout.visibility = View.VISIBLE
            R.id.actionAccessibility -> openAccessibilityService()
            R.id.closeAccessibility -> toggleAccessibilityVisibility(false)
            R.id.notWorking -> requireContext().openUrl(Constants.URL_DOUBLE_TAP)
            R.id.tvGestures -> binding.flSwipeDown.visibility = View.VISIBLE
            R.id.textSizeMinus -> adjustTextSizePreview(-0.1f)
            R.id.textSizePlus -> adjustTextSizePreview(0.1f)
            R.id.swipeLeftApp -> showAppListIfEnabled(Constants.FLAG_SET_SWIPE_LEFT_APP)
            R.id.swipeRightApp -> showAppListIfEnabled(Constants.FLAG_SET_SWIPE_RIGHT_APP)
            R.id.swipeDownAction -> binding.swipeDownSelectLayout.visibility = View.VISIBLE
            R.id.notifications -> updateSwipeDownAction(Constants.SwipeDownAction.NOTIFICATIONS)
            R.id.search -> updateSwipeDownAction(Constants.SwipeDownAction.SEARCH)
        }
    }

    override fun onLongClick(view: View): Boolean {
        when (view.id) {
            R.id.dailyWallpaper -> removeWallpaper()
            R.id.appThemeText -> {
                binding.appThemeSelectLayout.visibility = View.VISIBLE
                binding.themeSystem.visibility = View.VISIBLE
            }
            R.id.swipeLeftApp -> toggleSwipeLeft()
            R.id.swipeRightApp -> toggleSwipeRight()
            R.id.toggleLock -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        return true
    }

    private fun initClickListeners() {
        binding.olauncherHiddenApps.setOnClickListener(this)
        binding.scrollLayout.setOnClickListener(this)
        binding.appInfo.setOnClickListener(this)
        binding.setLauncher.setOnClickListener(this)
        binding.autoShowKeyboard.setOnClickListener(this)
        binding.toggleLock.setOnClickListener(this)
        binding.screenTimeOnOff.setOnClickListener(this)
        binding.dailyWallpaperUrl.setOnClickListener(this)
        binding.dailyWallpaper.setOnClickListener(this)
        binding.homeScrim.setOnClickListener(this)
        binding.syncCalendars.setOnClickListener(this)
        binding.googleTasksSignInButton.setOnClickListener(this)
        binding.googleTasksStatus.setOnClickListener(this)
        binding.statusBar.setOnClickListener(this)
        binding.dateTime.setOnClickListener(this)
        binding.dateTimeOn.setOnClickListener(this)
        binding.dateTimeOff.setOnClickListener(this)
        binding.journalTimeFormat.setOnClickListener(this)
        binding.journalTimeMilitary.setOnClickListener(this)
        binding.journalTime12Hour.setOnClickListener(this)
        binding.swipeLeftApp.setOnClickListener(this)
        binding.swipeRightApp.setOnClickListener(this)
        binding.swipeDownAction.setOnClickListener(this)
        binding.search.setOnClickListener(this)
        binding.notifications.setOnClickListener(this)
        binding.appThemeText.setOnClickListener(this)
        binding.iconPackText.setOnClickListener(this)
        binding.themeLight.setOnClickListener(this)
        binding.themeDark.setOnClickListener(this)
        binding.themeSystem.setOnClickListener(this)
        binding.textSizeValue.setOnClickListener(this)
        binding.actionAccessibility.setOnClickListener(this)
        binding.closeAccessibility.setOnClickListener(this)
        binding.notWorking.setOnClickListener(this)
        binding.textSizeMinus.setOnClickListener(this)
        binding.textSizePlus.setOnClickListener(this)

        binding.dailyWallpaper.setOnLongClickListener(this)
        binding.appThemeText.setOnLongClickListener(this)
        binding.swipeLeftApp.setOnLongClickListener(this)
        binding.swipeRightApp.setOnLongClickListener(this)
        binding.toggleLock.setOnLongClickListener(this)
    }

    private fun initObservers() {
        if (prefs.firstSettingsOpen) {
            prefs.firstSettingsOpen = false
        }
        viewModel.isOlauncherDefault.observe(viewLifecycleOwner) {
            if (it) {
                binding.setLauncher.text = getString(R.string.change_default_launcher)
                prefs.toShowHintCounter += 1
            }
        }
        viewModel.updateSwipeApps.observe(viewLifecycleOwner) {
            populateSwipeApps()
        }
    }

    private fun toggleSwipeLeft() {
        prefs.swipeLeftEnabled = !prefs.swipeLeftEnabled
        if (prefs.swipeLeftEnabled) {
            binding.swipeLeftApp.setTextColor(requireContext().getColorFromAttr(R.attr.primaryColor))
            requireContext().showToast(getString(R.string.swipe_left_app_enabled))
        } else {
            binding.swipeLeftApp.setTextColor(requireContext().getColorFromAttr(R.attr.primaryColorTrans50))
            requireContext().showToast(getString(R.string.swipe_left_app_disabled))
        }
    }

    private fun toggleSwipeRight() {
        prefs.swipeRightEnabled = !prefs.swipeRightEnabled
        if (prefs.swipeRightEnabled) {
            binding.swipeRightApp.setTextColor(requireContext().getColorFromAttr(R.attr.primaryColor))
            requireContext().showToast(getString(R.string.swipe_right_app_enabled))
        } else {
            binding.swipeRightApp.setTextColor(requireContext().getColorFromAttr(R.attr.primaryColorTrans50))
            requireContext().showToast(getString(R.string.swipe_right_app_disabled))
        }
    }

    private fun toggleStatusBar() {
        prefs.showStatusBar = !prefs.showStatusBar
        populateStatusBar()
    }

    private fun populateStatusBar() {
        if (prefs.showStatusBar) {
            showStatusBar()
            binding.statusBar.text = getString(R.string.on)
        } else {
            hideStatusBar()
            binding.statusBar.text = getString(R.string.off)
        }
    }

    private fun toggleDateTime(selected: Int) {
        prefs.dateTimeVisibility = selected
        populateDateTime()
        viewModel.toggleDateTime()
    }

    private fun populateDateTime() {
        binding.dateTime.text = getString(
            if (prefs.dateTimeVisibility == Constants.DateTime.OFF) R.string.off else R.string.on
        )
    }

    private fun toggleJournalTimeFormat(military: Boolean) {
        prefs.journalMilitaryTime = military
        populateJournalTimeFormat()
    }

    private fun populateJournalTimeFormat() {
        binding.journalTimeFormat.text = getString(
            if (prefs.journalMilitaryTime) R.string.time_format_24h else R.string.time_format_12h
        )
    }

    private fun toggleHomeScrim() {
        prefs.homeScrimEnabled = !prefs.homeScrimEnabled
        populateHomeScrim()
        viewModel.refreshHome(false)
    }

    private fun populateHomeScrim() {
        binding.homeScrim.text = getString(
            if (prefs.homeScrimEnabled) R.string.on else R.string.off
        )
    }

    private fun populateSyncCalendars() {
        binding.syncCalendars.text = when {
            !prefs.googleTasksConnected -> getString(R.string.google_tasks_not_connected)
            !prefs.googleCalendarIdsConfigured -> getString(R.string.sync_calendars_all)
            prefs.selectedGoogleCalendarIds.isEmpty() -> getString(R.string.sync_calendars_none)
            else -> getString(R.string.sync_calendars_count, prefs.selectedGoogleCalendarIds.size)
        }
    }

    private fun openSyncCalendarPicker() {
        if (!prefs.googleTasksConnected) {
            startGoogleTasksSignIn()
            return
        }
        showGoogleCalendarPicker()
    }

    private fun showGoogleCalendarPicker() {
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val token = GoogleTasksAuthHelper.getAccessTokenSilently(ctx)
            if (token.isNullOrBlank()) {
                startGoogleTasksSignIn()
                return@launch
            }
            val calendars = GoogleCalendarSyncHelper.fetchCalendars(token)
            if (!isAdded) return@launch
            if (calendars.isEmpty()) {
                val err = GoogleCalendarSyncHelper.lastErrorMessage
                if (!err.isNullOrBlank()) {
                    ctx.showToast(err, Toast.LENGTH_LONG)
                } else {
                    ctx.showToast(R.string.sync_calendars_none_found)
                }
                return@launch
            }
            val labels = calendars.map { it.label() }.toTypedArray()
            val currentlySelected = if (prefs.googleCalendarIdsConfigured) {
                prefs.selectedGoogleCalendarIds
            } else {
                calendars.filter { it.selected || it.primary }.map { it.id }.toSet()
            }
            val checked = BooleanArray(calendars.size) { calendars[it].id in currentlySelected }
            AlertDialog.Builder(ctx)
                .setTitle(R.string.sync_calendars)
                .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                .setPositiveButton(R.string.done) { _, _ ->
                    val selected = calendars.mapIndexedNotNull { index, calendar ->
                        if (checked[index]) calendar.id else null
                    }.toSet()
                    prefs.selectedGoogleCalendarIds = selected
                    prefs.googleCalendarIdsConfigured = true
                    populateSyncCalendars()
                    syncGoogleWorkspaceNow()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun populateGoogleTasks() {
        val connected = prefs.googleTasksConnected
        binding.googleTasksSignInButton.isVisible = !connected
        binding.googleTasksStatus.text = when {
            !connected -> getString(R.string.google_tasks_not_connected)
            prefs.googleTasksListTitle.isNotBlank() ->
                getString(R.string.google_tasks_connected_list, prefs.googleTasksListTitle)
            else -> getString(R.string.google_tasks_connected_default)
        }
    }

    private fun handleGoogleTasksStatusClick() {
        if (!prefs.googleTasksConnected) {
            startGoogleTasksSignIn()
            return
        }
        val options = arrayOf(
            getString(R.string.google_tasks_sync_now),
            getString(R.string.google_tasks_choose_list),
            getString(R.string.google_calendar_choose_calendars),
            getString(R.string.google_tasks_disconnect),
        )
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.google_tasks)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> syncGoogleWorkspaceNow()
                    1 -> showGoogleTasksListPicker()
                    2 -> showGoogleCalendarPicker()
                    3 -> disconnectGoogleTasks()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startGoogleTasksSignIn() {
        viewLifecycleOwner.lifecycleScope.launch {
            when (val outcome = GoogleTasksAuthHelper.authorize(requireContext())) {
                is GoogleTasksAuthHelper.AuthOutcome.Authorized -> {
                    onGoogleTasksAuthorized(outcome.accessToken)
                }
                is GoogleTasksAuthHelper.AuthOutcome.NeedsConsent -> {
                    try {
                        viewModel.isGoogleAuthInProgress = true
                        val request = IntentSenderRequest.Builder(outcome.pendingIntent.intentSender).build()
                        googleTasksConsentLauncher.launch(request)
                    } catch (e: Exception) {
                        viewModel.isGoogleAuthInProgress = false
                        if (isAdded) {
                            requireContext().showToast(
                                e.localizedMessage ?: getString(R.string.google_tasks_auth_failed),
                                Toast.LENGTH_LONG,
                            )
                        }
                    }
                }
                is GoogleTasksAuthHelper.AuthOutcome.Failed -> {
                    if (isAdded) requireContext().showToast(outcome.message, Toast.LENGTH_LONG)
                }
            }
        }
    }

    private fun onGoogleTasksAuthorized(accessToken: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val lists = GoogleTasksSyncHelper.fetchTaskLists(accessToken)
            val chosen = lists.firstOrNull { it.id == prefs.googleTasksListId } ?: lists.firstOrNull()
            if (chosen != null) {
                prefs.googleTasksListId = chosen.id
                prefs.googleTasksListTitle = chosen.title
            }
            prefs.googleTasksConnected = true
            val store = JournalStore(ctx)
            store.purgeNonGoogleEntries()
            val fetchedTasks = GoogleTasksSyncHelper.fetchTasks(accessToken, prefs.googleTasksListId)
            val tasksError = if (fetchedTasks == null) GoogleTasksSyncHelper.lastErrorMessage else null
            if (fetchedTasks != null) {
                GoogleTasksSyncHelper.syncRemoteTasksIntoStore(store, fetchedTasks, prefs.googleTasksListId)
            }
            GoogleCalendarSyncHelper.syncIntoJournal(
                store = store,
                accessToken = accessToken,
                selectedCalendarIds = prefs.selectedGoogleCalendarIds,
                calendarSelectionConfigured = prefs.googleCalendarIdsConfigured,
            )
            val calendarError = GoogleCalendarSyncHelper.lastErrorMessage
            if (!isAdded || _binding == null) return@launch
            populateGoogleTasks()
            populateSyncCalendars()
            viewModel.refreshHome(false)
            val errors = listOfNotNull(tasksError, calendarError).filter { it.isNotBlank() }
            if (errors.isNotEmpty()) {
                ctx.showToast(errors.joinToString(" | "), Toast.LENGTH_LONG)
            } else {
                val all = store.getAll()
                val taskCount = all.count { !it.googleTaskId.isNullOrBlank() }
                val eventCount = all.count { !it.googleCalendarEventId.isNullOrBlank() }
                ctx.showToast("Connected: $taskCount tasks, $eventCount events")
            }
        }
    }

    private fun syncGoogleWorkspaceNow() {
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val token = GoogleTasksAuthHelper.getAccessTokenSilently(ctx)
            if (token.isNullOrBlank()) {
                startGoogleTasksSignIn()
                return@launch
            }
            val store = JournalStore(ctx)
            store.purgeNonGoogleEntries()
            val syncedTasks = GoogleTasksSyncHelper.fetchTasks(token, prefs.googleTasksListId)
            val tasksError = if (syncedTasks == null) GoogleTasksSyncHelper.lastErrorMessage else null
            if (syncedTasks != null) {
                GoogleTasksSyncHelper.syncRemoteTasksIntoStore(store, syncedTasks, prefs.googleTasksListId)
            }
            GoogleCalendarSyncHelper.syncIntoJournal(
                store = store,
                accessToken = token,
                selectedCalendarIds = prefs.selectedGoogleCalendarIds,
                calendarSelectionConfigured = prefs.googleCalendarIdsConfigured,
            )
            val calendarError = GoogleCalendarSyncHelper.lastErrorMessage
            if (!isAdded) return@launch
            populateSyncCalendars()
            viewModel.refreshHome(false)
            val errors = listOfNotNull(tasksError, calendarError).filter { it.isNotBlank() }
            if (errors.isNotEmpty()) {
                ctx.showToast(errors.joinToString(" | "), Toast.LENGTH_LONG)
            } else {
                val all = store.getAll()
                val taskCount = all.count { !it.googleTaskId.isNullOrBlank() }
                val eventCount = all.count { !it.googleCalendarEventId.isNullOrBlank() }
                ctx.showToast("Synced: $taskCount tasks, $eventCount events")
            }
        }
    }

    private fun showGoogleTasksListPicker() {
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            val token = GoogleTasksAuthHelper.getAccessTokenSilently(ctx)
            if (token.isNullOrBlank()) {
                startGoogleTasksSignIn()
                return@launch
            }
            val lists = GoogleTasksSyncHelper.fetchTaskLists(token)
            if (!isAdded) return@launch
            if (lists.isEmpty()) {
                val err = GoogleTasksSyncHelper.lastErrorMessage
                if (!err.isNullOrBlank()) {
                    ctx.showToast(err, Toast.LENGTH_LONG)
                } else {
                    ctx.showToast(R.string.google_tasks_no_lists)
                }
                return@launch
            }
            val labels = lists.map { it.title }.toTypedArray()
            val selected = lists.indexOfFirst { it.id == prefs.googleTasksListId }.coerceAtLeast(0)
            AlertDialog.Builder(ctx)
                .setTitle(R.string.google_tasks_choose_list)
                .setSingleChoiceItems(labels, selected) { dialog, which ->
                    val list = lists[which]
                    prefs.googleTasksListId = list.id
                    prefs.googleTasksListTitle = list.title
                    populateGoogleTasks()
                    dialog.dismiss()
                    syncGoogleWorkspaceNow()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun disconnectGoogleTasks() {
        GoogleTasksAuthHelper.signOut(requireContext())
        populateGoogleTasks()
        populateSyncCalendars()
        viewModel.refreshHome(false)
        requireContext().showToast(R.string.google_tasks_disconnected_toast)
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

    private fun showHiddenApps() {
        if (prefs.hiddenApps.isEmpty()) {
            requireContext().showToast(getString(R.string.no_hidden_apps))
            return
        }
        viewModel.getHiddenApps()
        findNavController().navigate(
            R.id.action_settingsFragment_to_appListFragment,
            bundleOf(Constants.Key.FLAG to Constants.FLAG_HIDDEN_APPS)
        )
    }

    private fun checkAdminPermission() {
        val isAdmin: Boolean = deviceManager.isAdminActive(componentName)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P)
            prefs.lockModeOn = isAdmin
    }

    private fun toggleAccessibilityVisibility(show: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            binding.notWorking.visibility = View.VISIBLE
        if (isAccessServiceEnabled(requireContext()))
            binding.actionAccessibility.text = getString(R.string.disable)
        binding.accessibilityLayout.isVisible = show
        binding.scrollView.animateAlpha(if (show) 0.5f else 1f)
    }

    private fun openAccessibilityService() {
        toggleAccessibilityVisibility(false)
        populateLockSettings()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun toggleLockMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (!prefs.lockModeOn && !isAccessServiceEnabled(requireContext())) {
                toggleAccessibilityVisibility(true)
                return
            }
            prefs.lockModeOn = !prefs.lockModeOn
        } else {
            val isAdmin: Boolean = deviceManager.isAdminActive(componentName)
            if (isAdmin) {
                removeActiveAdmin("Admin permission removed.")
                prefs.lockModeOn = false
            } else {
                val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName)
                intent.putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    getString(R.string.admin_permission_message)
                )
                @Suppress("DEPRECATION")
                requireActivity().startActivityForResult(intent, Constants.REQUEST_CODE_ENABLE_ADMIN)
            }
        }
        populateLockSettings()
    }

    private fun removeActiveAdmin(toastMessage: String? = null) {
        try {
            deviceManager.removeActiveAdmin(componentName)
            requireContext().showToast(toastMessage)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun removeWallpaper() {
        if (requireContext().isEinkDisplay()) {
            prefs.appTheme = AppCompatDelegate.MODE_NIGHT_NO
            setPlainWallpaper(requireContext(), android.R.color.white)
        } else {
            prefs.appTheme = AppCompatDelegate.MODE_NIGHT_YES
            setPlainWallpaper(requireContext(), android.R.color.black)
        }
        if (!prefs.dailyWallpaper) return
        prefs.dailyWallpaper = false
        populateWallpaperText()
        viewModel.cancelWallpaperWorker()
    }

    private fun toggleDailyWallpaperUpdate() {
        if (prefs.dailyWallpaper.not() && prefs.appTheme == AppCompatDelegate.MODE_NIGHT_YES && viewModel.isOlauncherDefault.value == false) {
            requireContext().showToast(R.string.set_as_default_launcher_first)
            return
        }
        prefs.dailyWallpaper = !prefs.dailyWallpaper
        populateWallpaperText()
        if (prefs.dailyWallpaper) {
            viewModel.setWallpaperWorker()
            showWallpaperToasts()
        } else viewModel.cancelWallpaperWorker()
    }

    private fun showWallpaperToasts() {
        if (isOlauncherDefault(requireContext()))
            requireContext().showToast(getString(R.string.your_wallpaper_will_update_shortly))
        else
            requireContext().showToast(getString(R.string.olauncher_is_not_default_launcher), Toast.LENGTH_LONG)
    }

    private var pendingTextSizeScale: Float = -1f

    private fun adjustTextSizePreview(delta: Float) {
        val maxScale = if (isTablet(requireContext())) 2.0f else 1.5f
        val current = if (pendingTextSizeScale > 0) pendingTextSizeScale else prefs.textSizeScale
        val newScale = Math.round((current + delta) * 10f) / 10f
        val clamped = newScale.coerceIn(0.5f, maxScale)
        if (clamped == current) return
        pendingTextSizeScale = clamped
        val formatted = String.format("%.1f", clamped)
        binding.textSizeValue.text = formatted
        binding.textSizeCurrent.text = formatted
    }

    private fun applyTextSizeScale() {
        if (pendingTextSizeScale < 0 || prefs.textSizeScale == pendingTextSizeScale) {
            pendingTextSizeScale = -1f
            return
        }
        prefs.textSizeScale = pendingTextSizeScale
        pendingTextSizeScale = -1f
        requireActivity().recreate()
    }

    private fun toggleKeyboardText() {
        if (prefs.autoShowKeyboard && prefs.keyboardMessageShown.not()) {
            viewModel.showDialog.postValue(Constants.Dialog.KEYBOARD)
            prefs.keyboardMessageShown = true
        } else {
            prefs.autoShowKeyboard = !prefs.autoShowKeyboard
            populateKeyboardText()
        }
    }

    private fun updateTheme(appTheme: Int) {
        if (AppCompatDelegate.getDefaultNightMode() == appTheme) return
        prefs.appTheme = appTheme
        populateAppThemeText(appTheme)
        setAppTheme(appTheme)
    }

    private fun setAppTheme(theme: Int) {
        if (AppCompatDelegate.getDefaultNightMode() == theme) return
        if (prefs.dailyWallpaper) {
            setPlainWallpaper(theme)
            viewModel.setWallpaperWorker()
        }
        requireActivity().recreate()
    }

    private fun setPlainWallpaper(appTheme: Int) {
        when (appTheme) {
            AppCompatDelegate.MODE_NIGHT_YES -> setPlainWallpaper(requireContext(), android.R.color.black)
            AppCompatDelegate.MODE_NIGHT_NO -> setPlainWallpaper(requireContext(), android.R.color.white)
            else -> {
                if (requireContext().isDarkThemeOn())
                    setPlainWallpaper(requireContext(), android.R.color.black)
                else setPlainWallpaper(requireContext(), android.R.color.white)
            }
        }
    }

    private fun populateAppThemeText(appTheme: Int = prefs.appTheme) {
        when (appTheme) {
            AppCompatDelegate.MODE_NIGHT_YES -> binding.appThemeText.text = getString(R.string.dark)
            AppCompatDelegate.MODE_NIGHT_NO -> binding.appThemeText.text = getString(R.string.light)
            else -> binding.appThemeText.text = getString(R.string.system_default)
        }
    }

    private fun populateIconPackText() {
        val pack = prefs.iconPackPackage
        binding.iconPackText.text = if (pack.isBlank()) {
            getString(R.string.system_default)
        } else {
            IconPackHelper.getInstalledIconPacks(requireContext())
                .find { it.packageName == pack }?.label ?: pack
        }
    }

    private fun showIconPackPicker() {
        val packs = IconPackHelper.getInstalledIconPacks(requireContext())
        val labels = mutableListOf(getString(R.string.system_default))
        val packages = mutableListOf("")
        packs.forEach {
            labels += it.label
            packages += it.packageName
        }
        val selected = packages.indexOf(prefs.iconPackPackage).coerceAtLeast(0)
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.icon_pack)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, which ->
                prefs.iconPackPackage = packages[which]
                IconPackHelper.clearCache()
                populateIconPackText()
                viewModel.refreshHome(false)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun populateTextSize() {
        val formatted = String.format("%.1f", prefs.textSizeScale)
        binding.textSizeValue.text = formatted
        binding.textSizeCurrent.text = formatted
    }

    private fun populateScreenTimeOnOff() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (requireContext().appUsagePermissionGranted()) binding.screenTimeOnOff.text = getString(R.string.on)
            else binding.screenTimeOnOff.text = getString(R.string.off)
        } else binding.screenTimeLayout.visibility = View.GONE
    }

    private fun populateKeyboardText() {
        if (prefs.autoShowKeyboard) binding.autoShowKeyboard.text = getString(R.string.on)
        else binding.autoShowKeyboard.text = getString(R.string.off)
    }

    private fun populateWallpaperText() {
        if (prefs.dailyWallpaper) binding.dailyWallpaper.text = getString(R.string.on)
        else binding.dailyWallpaper.text = getString(R.string.off)
    }

    private fun populateLockSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            binding.toggleLock.text = getString(
                if (prefs.lockModeOn && isAccessServiceEnabled(requireContext())) R.string.on
                else R.string.off
            )
        } else {
            binding.toggleLock.text = getString(
                if (prefs.lockModeOn) R.string.on
                else R.string.off
            )
        }
    }

    private fun populateSwipeDownAction() {
        binding.swipeDownAction.text = when (prefs.swipeDownAction) {
            Constants.SwipeDownAction.NOTIFICATIONS -> getString(R.string.notifications)
            else -> getString(R.string.search)
        }
    }

    private fun updateSwipeDownAction(swipeDownFor: Int) {
        if (prefs.swipeDownAction == swipeDownFor) return
        prefs.swipeDownAction = swipeDownFor
        populateSwipeDownAction()
    }

    private fun populateSwipeApps() {
        binding.swipeLeftApp.text = prefs.appNameSwipeLeft
        binding.swipeRightApp.text = prefs.appNameSwipeRight
        if (!prefs.swipeLeftEnabled)
            binding.swipeLeftApp.setTextColor(requireContext().getColorFromAttr(R.attr.primaryColorTrans50))
        if (!prefs.swipeRightEnabled)
            binding.swipeRightApp.setTextColor(requireContext().getColorFromAttr(R.attr.primaryColorTrans50))
    }

    private fun showAppListIfEnabled(flag: Int) {
        if ((flag == Constants.FLAG_SET_SWIPE_LEFT_APP) and !prefs.swipeLeftEnabled) {
            requireContext().showToast(getString(R.string.long_press_to_enable))
            return
        }
        if ((flag == Constants.FLAG_SET_SWIPE_RIGHT_APP) and !prefs.swipeRightEnabled) {
            requireContext().showToast(getString(R.string.long_press_to_enable))
            return
        }
        viewModel.getAppList(true)
        findNavController().navigate(
            R.id.action_settingsFragment_to_appListFragment,
            bundleOf(Constants.Key.FLAG to flag)
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onDestroy() {
        viewModel.checkForMessages.call()
        super.onDestroy()
    }
}
