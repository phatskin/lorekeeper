package local.oss.chronicle.application

import android.annotation.SuppressLint
import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.GestureDetector
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.databinding.DataBindingUtil
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.core.view.MenuHost
import androidx.core.view.MenuProvider
import androidx.core.view.MenuItemCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.oss.chronicle.R
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.application.MainActivityViewModel.BottomSheetState.COLLAPSED
import local.oss.chronicle.application.MainActivityViewModel.BottomSheetState.EXPANDED
import local.oss.chronicle.application.MainActivityViewModel.BottomSheetState.HIDDEN
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.model.EMPTY_AUDIOBOOK
import local.oss.chronicle.data.model.NO_AUDIOBOOK_FOUND_ID
import local.oss.chronicle.data.sources.plex.IPlexLoginRepo
import local.oss.chronicle.data.sources.plex.IPlexLoginRepo.LoginState.LOGGED_IN_FULLY
import local.oss.chronicle.data.sources.plex.PlexPrefsRepo
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.databinding.ActivityMainBinding
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlayingFragment
import local.oss.chronicle.features.currentlyplaying.NowPlayingIntent
import local.oss.chronicle.features.appearance.AppearanceManager
import local.oss.chronicle.features.player.MediaPlayerService
import local.oss.chronicle.features.player.MediaPlayerService.Companion.ACTION_PLAYBACK_ERROR
import local.oss.chronicle.features.player.MediaPlayerService.Companion.PLAYBACK_ERROR_MESSAGE
import local.oss.chronicle.features.player.MediaServiceConnection
import local.oss.chronicle.features.player.ProgressCandidatePresentation
import local.oss.chronicle.features.player.ProgressCandidateSource
import local.oss.chronicle.features.player.ProgressConflict
import local.oss.chronicle.features.player.ProgressConflictChoice
import local.oss.chronicle.features.player.ProgressConflictStore
import local.oss.chronicle.features.player.ProgressBadge
import local.oss.chronicle.features.player.ProgressDiagnostics
import local.oss.chronicle.features.player.ProgressPositionProvenance
import local.oss.chronicle.features.player.ProgressWritePolicy
import local.oss.chronicle.features.player.MediaPlayerService.Companion.PLEX_STATE_PAUSED
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.features.feedback.QuickBugReportBottomSheet
import local.oss.chronicle.injection.components.ActivityComponent
import local.oss.chronicle.injection.components.DaggerActivityComponent
import local.oss.chronicle.injection.modules.ActivityModule
import local.oss.chronicle.injection.scopes.ActivityScope
import local.oss.chronicle.navigation.Navigator
import local.oss.chronicle.util.observeEvent
import local.oss.chronicle.util.ServiceUtils
import timber.log.Timber
import javax.inject.Inject
import android.text.format.DateUtils

@ActivityScope
class MainActivity : AppCompatActivity() {
    @Inject
    lateinit var localBroadcastManager: LocalBroadcastManager

    @Inject
    lateinit var mainActivityViewModelFactory: MainActivityViewModel.Factory

    private val viewModel: MainActivityViewModel by lazy {
        ViewModelProvider(this, mainActivityViewModelFactory).get(MainActivityViewModel::class.java)
    }

    @Inject
    lateinit var plexLoginRepo: IPlexLoginRepo

    @Inject
    lateinit var navigator: Navigator

    @Inject
    lateinit var plexPrefsRepo: PlexPrefsRepo

    @Inject
    lateinit var bookRepository: IBookRepository

    @Inject
    lateinit var trackRepository: ITrackRepository

    @Inject
    lateinit var mediaServiceConnection: MediaServiceConnection

    var activityComponent: ActivityComponent? = null
    private var authCallbackRecoveryStarted = false
    private lateinit var progressConflictStore: ProgressConflictStore
    private var progressConflictDialog: AlertDialog? = null
    private var presentedConflictId: String? = null
    private var selectedNavigationItemId = R.id.nav_home

    override fun onDestroy() {
        activityComponent = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_SELECTED_NAVIGATION_ITEM, selectedNavigationItemId)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Timber.i("MainActivity onCreate()")
        // Select the persisted palette before the activity hierarchy is inflated. Recreation
        // preserves the media service and playback session; only the activity theme changes.
        setTheme(
            AppearanceManager.themeRes(
                this,
                (application as ChronicleApplication).appComponent.prefsRepo(),
            ),
        )
        activityComponent =
            DaggerActivityComponent.builder()
                .appComponent((application as ChronicleApplication).appComponent)
                .activityModule(ActivityModule(this))
                .build()
        activityComponent!!.inject(this)
        val serviceAlreadyRunning =
            ServiceUtils.isServiceRunning(
                applicationContext,
                MediaPlayerService::class.java,
            )
        Timber.i("Connecting to existing service? $serviceAlreadyRunning")
        if (serviceAlreadyRunning) mediaServiceConnection.connect()
        progressConflictStore = (application as ChronicleApplication).appComponent.progressConflictStore()

        super.onCreate(savedInstanceState)

        // Enable edge-to-edge display for MD3
        WindowCompat.setDecorFitsSystemWindows(window, false)

        localBroadcastManager = LocalBroadcastManager.getInstance(this)

        val binding =
            DataBindingUtil.setContentView<ActivityMainBinding>(this, R.layout.activity_main)
        binding.lifecycleOwner = this
        binding.viewModel = viewModel

        val updateCoordinator = (application as ChronicleApplication).appComponent.updateCoordinator()
        updateCoordinator.attach(binding.updateNotificationBar, this)

        val prefsRepo = (application as ChronicleApplication).appComponent.prefsRepo()
        addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    val feedbackItem = menu.add(Menu.NONE, R.id.menu_report_bug, 10_000, R.string.help_feedback_menu)
                    feedbackItem.setIcon(R.drawable.ic_bug_report)
                    feedbackItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    MenuItemCompat.setIconTintList(feedbackItem, null)
                }

                override fun onPrepareMenu(menu: Menu) {
                    menu.findItem(R.id.menu_report_bug)?.isVisible =
                        viewModel.isLoggedIn.value == true &&
                            prefsRepo.getBoolean(
                                PrefsRepo.KEY_SHOW_BUG_REPORT_ICON,
                                BuildConfig.DEBUG || BuildConfig.BUILD_TYPE == "beta",
                            )
                }

                override fun onMenuItemSelected(item: MenuItem): Boolean {
                    if (item.itemId != R.id.menu_report_bug) return false
                    QuickBugReportBottomSheet.show(supportFragmentManager)
                    return true
                }
            },
            this,
            Lifecycle.State.RESUMED,
        )

        // The activity owns the persistent shell, but its display state comes only from the
        // controller-backed presentation stream. This also hydrates restored paused state without
        // waiting for MediaSession metadata or starting playback.
        viewModel.nowPlayingPresentation.observe(this) { presentation ->
            if (!presentation.hasMedia) {
                viewModel.setBottomSheetState(HIDDEN)
            } else if (viewModel.currentlyPlayingLayoutState.value == HIDDEN) {
                viewModel.setBottomSheetState(COLLAPSED)
            }
        }

        observeProgressConflicts()

        // Apply window insets to bottom navigation for edge-to-edge
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        binding.currentlyPlayingHandle.setOnClickListener {
            viewModel.handleNowPlayingIntent(NowPlayingIntent.OpenNowPlaying)
        }
        binding.pausePlayButton.setOnClickListener {
            viewModel.handleNowPlayingIntent(NowPlayingIntent.TogglePlayPause)
        }

        viewModel.errorMessage.observeEvent(this) { errorMessage ->
            Toast.makeText(this, errorMessage, Toast.LENGTH_LONG).show()
        }

        binding.bottomNav.setOnItemSelectedListener {
            selectedNavigationItemId = it.itemId
            when (it.itemId) {
                R.id.nav_settings -> navigator.showSettings()
                R.id.nav_library -> navigator.showLibrary()
                R.id.nav_collections -> navigator.showCollections()
                R.id.nav_home -> navigator.showHome()
                else -> throw NoWhenBranchMatchedException("Unknown bottom tab id: ${it.itemId}")
            }
            viewModel.minimizeCurrentlyPlaying()
            return@setOnItemSelectedListener true
        }

        savedInstanceState
            ?.getInt(STATE_SELECTED_NAVIGATION_ITEM, R.id.nav_home)
            ?.takeIf { binding.bottomNav.menu.findItem(it) != null }
            ?.let { restoredItemId ->
                selectedNavigationItemId = restoredItemId
                binding.bottomNav.menu.findItem(restoredItemId).isChecked = true
            }

        if (savedInstanceState == null) {
            setupCurrentlyPlaying()
            // Re-post a fresh login state event for this new activity instance
            plexLoginRepo.determineLoginState()
            plexLoginRepo.loginEvent.value?.let {
                if (it.peekContent() == LOGGED_IN_FULLY) {
                    navigator.showHome()
                }
            }
        }

        if (intent.getBooleanExtra(EXTRA_AUTH_CALLBACK_RECEIVED, false)) {
            resumeAuthenticationAfterCallback()
        }

        // Handle back button press with modern OnBackPressedCallback
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // If currently playing view is over fragments, close it via back button
                    if (viewModel.currentlyPlayingLayoutState.value == EXPANDED) {
                        viewModel.setBottomSheetState(COLLAPSED)
                        return
                    }
                    // default to activity back stack if navigator did not handle anything
                    if (!navigator.onBackPressed()) {
                        Timber.i("MainActivity handleOnBackPressed()")
                        if (supportFragmentManager.backStackEntryCount == 0) {
                            // The prevent Q+ from leaking the activity internally, don't call
                            // super.onBackPressed() if at base fragment, manually end...
                            finishAfterTransition()
                        } else {
                            // Let the system handle the back press
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                }
            },
        )

        // If the app is being launched by voice assistant with a query
        val query = intent.getStringExtra(SearchManager.QUERY)
        if (!query.isNullOrEmpty()) {
            mediaServiceConnection.connect {
                mediaServiceConnection.transportControls?.playFromSearch(query, Bundle())
            }
        }

        handleNotificationIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        invalidateOptionsMenu()
    }

    private fun observeProgressConflicts() {
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                progressConflictStore.active.collect { conflict ->
                    if (conflict == null) {
                        progressConflictDialog?.dismiss()
                        progressConflictDialog = null
                        presentedConflictId = null
                    } else if (
                        conflict.id != presentedConflictId &&
                        progressConflictDialog == null
                    ) {
                        showProgressConflict(conflict)
                    }
                }
            }
        }
    }

    private fun showProgressConflict(conflict: ProgressConflict) {
        presentedConflictId = conflict.id
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 0, 32, 0)
        }
        val localButton = Button(this)
        val remoteButton = Button(this)
        content.addView(candidateSection(conflict.reconciliation.local, "Use this device", localButton))
        content.addView(candidateSection(conflict.reconciliation.remote, "Use Plex position", remoteButton))

        val dialog = AlertDialog.Builder(this)
            .setTitle("Listening position conflict")
            .setMessage("Choose where you want to continue. Both saved candidates are shown.")
            .setView(content)
            .setNeutralButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            localButton.setOnClickListener {
                persistProgressChoice(conflict, ProgressConflictChoice.LOCAL)
                dialog.dismiss()
            }
            remoteButton.setOnClickListener {
                persistProgressChoice(conflict, ProgressConflictChoice.REMOTE)
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                progressConflictStore.cancel(conflict.id)
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            progressConflictDialog = null
        }
        progressConflictDialog = dialog
        dialog.show()
    }

    private fun candidateSection(
        presentation: ProgressCandidatePresentation,
        actionLabel: String,
        actionButton: Button,
    ): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(candidateView(presentation))
        actionButton.text = actionLabel
        actionButton.contentDescription = actionLabel
        actionButton.minHeight = (48 * resources.displayMetrics.density).toInt()
        actionButton.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        section.addView(actionButton)
        return section
    }

    private fun candidateView(presentation: ProgressCandidatePresentation): TextView {
        val candidate = presentation.candidate
        val source = when (candidate.source) {
            ProgressCandidateSource.LOCAL_DEVICE -> "THIS DEVICE"
            ProgressCandidateSource.PLEX -> "PLEX"
        }
        val chapter = candidate.chapterTitle
            ?: candidate.chapterIndex?.let { "Track ${it + 1}" }
            ?: "Chapter unavailable"
        val chapterTime = candidate.chapterRelativePositionMs?.let(::formatElapsed)
            ?: "Time unavailable"
        val overall = formatElapsed(candidate.overallPositionMs)
        val saved = formatSavedAt(candidate.updatedAtMs, candidate.timestampQuality)
        val labels = presentation.badges.map { badge ->
            when (badge) {
                ProgressBadge.MOST_RECENT -> "MOST RECENT"
                ProgressBadge.FURTHEST_PROGRESS -> "FURTHEST PROGRESS"
                ProgressBadge.RECOMMENDED -> "RECOMMENDED"
            }
        }
        return TextView(this).apply {
            text = buildString {
                append(source)
                append('\n')
                append(chapter)
                append('\n')
                append("Physical track: ")
                append(formatElapsed(candidate.trackPositionMs))
                append('\n')
                if (candidate.chapterRelativePositionMs != null) {
                    append(chapterTime)
                    append(" into chapter\n")
                } else {
                    append("Position within chapter unavailable\n")
                }
                append("Overall: ")
                append(overall)
                append('\n')
                append(saved)
                if (labels.isNotEmpty()) {
                    append('\n')
                    append(labels.joinToString(" • "))
                }
            }
            contentDescription = "${presentation.accessibilityDescription}; $saved"
            textSize = 16f
            setPadding(0, 20, 0, 20)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    private fun persistProgressChoice(
        conflict: ProgressConflict,
        choice: ProgressConflictChoice,
    ) {
        val selected = when (choice) {
            ProgressConflictChoice.LOCAL -> conflict.reconciliation.local.candidate
            ProgressConflictChoice.REMOTE -> conflict.reconciliation.remote.candidate
            ProgressConflictChoice.CANCEL -> return
        }
        lifecycleScope.launch {
            val persistedAt = System.currentTimeMillis()
            val book = bookRepository.getAudiobookAsync(selected.bookId)
            val tracks = trackRepository.getTracksForAudiobookAsync(selected.bookId)
            val validation =
                ProgressWritePolicy.validate(
                    expectedTrackId = selected.trackId,
                    trackId = selected.trackId,
                    bookId = selected.bookId,
                    trackPositionMs = selected.trackPositionMs,
                    trackDurationMs = selected.durationMs,
                    bookPositionMs = selected.overallPositionMs,
                    bookDurationMs = tracks.getDuration().takeIf { it > 0L } ?: book?.duration ?: 0L,
                    provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION,
                )
            if (!validation.accepted || book == null) {
                ProgressDiagnostics.record(
                    event = "POSITION_WRITE_REJECTED",
                    trackId = selected.trackId,
                    bookId = selected.bookId,
                    positionMs = selected.trackPositionMs,
                    reason = validation.reason,
                    provenance = ProgressPositionProvenance.EXPLICIT_USER_NAVIGATION.name,
                )
                return@launch
            }
            trackRepository.updateTrackProgress(selected.trackPositionMs, selected.trackId, persistedAt)
            bookRepository.updateProgress(selected.bookId, persistedAt, selected.overallPositionMs)
            Timber.i(
                "[ProgressIntegrity] CONFLICT_RESOLUTION_SELECTED " +
                    "id=${conflict.id} choice=$choice " +
                    "track=${selected.trackId.substringAfterLast(':')} " +
                    "trackPositionMs=${selected.trackPositionMs} " +
                    "bookPositionMs=${selected.overallPositionMs}",
            )

            val queued =
                if (choice == ProgressConflictChoice.LOCAL) {
                    (application as ChronicleApplication).appComponent.progressSyncScheduler().enqueue(
                                trackId = selected.trackId,
                                playbackState = PLEX_STATE_PAUSED,
                                trackProgressMs = selected.trackPositionMs,
                                bookProgressMs = selected.overallPositionMs,
                                libraryId = book.libraryId,
                                savedAtMs = persistedAt,
                                bookId = selected.bookId,
                                writeSource = "CONFLICT_RESOLUTION",
                                verifyAfterWrite = true,
                            )
                } else {
                    true
                }

            // The intentional choice is durable even when WorkManager enqueue is temporarily
            // unavailable; the persisted sync intent is recovered on the next connection.
            progressConflictStore.resolved(conflict.id, choice)
            if (queued) {
                Timber.i("[ProgressIntegrity] CONFLICT_RECONCILIATION_COMPLETED id=${conflict.id} choice=$choice")
            } else {
                Timber.w(
                    "[ProgressIntegrity] CONFLICT_RECONCILIATION_DEFERRED " +
                        "id=${conflict.id} reason=QUEUE_FAILED",
                )
                Toast.makeText(this@MainActivity, "Plex progress will retry when connected", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun formatElapsed(positionMs: Long): String =
        DateUtils.formatElapsedTime((positionMs.coerceAtLeast(0L) / 1_000L))

    private fun formatSavedAt(
        timestampMs: Long?,
        quality: local.oss.chronicle.features.player.ProgressTimestampQuality,
    ): String =
        if (quality == local.oss.chronicle.features.player.ProgressTimestampQuality.TRUSTED && timestampMs != null) {
            "Saved " + DateUtils.getRelativeTimeSpanString(
                timestampMs,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE,
            )
        } else {
            "Save time unavailable"
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCurrentlyPlaying() {
        val transaction = supportFragmentManager.beginTransaction()
        transaction.replace(
            R.id.currently_playing_fragment_container,
            CurrentlyPlayingFragment.newInstance(),
        )
        transaction.commit()
        val handle = findViewById<View>(R.id.currently_playing_handle)
        val gd =
            GestureDetector(
                this,
                object : GestureDetector.SimpleOnGestureListener() {
                    override fun onScroll(
                        e1: MotionEvent?,
                        e2: MotionEvent,
                        distanceX: Float,
                        distanceY: Float,
                    ): Boolean {
                        if (distanceY > distanceX) {
                            viewModel.onCurrentlyPlayingHandleDragged()
                        }
                        return super.onScroll(e1, e2, distanceX, distanceY)
                    }
                },
            )
        handle.setOnTouchListener { v, event ->
            gd.onTouchEvent(event)
            v.onTouchEvent(event)
        }
    }

    interface CurrentlyPlayingInterface {
        fun setBottomSheetState(state: MainActivityViewModel.BottomSheetState)
    }

    fun getCurrentlyPlayingInterface(): CurrentlyPlayingInterface {
        return viewModel
    }

    override fun onStart() {
        super.onStart()
        Timber.i("MainActivity onStart()")
        (application as ChronicleApplication).appComponent.updateCoordinator().onActivityStarted(this)
        localBroadcastManager.registerReceiver(onPlaybackError, IntentFilter(ACTION_PLAYBACK_ERROR))
    }

    override fun onStop() {
        Timber.i("MainActivity onStop()")
        (application as ChronicleApplication).appComponent.updateCoordinator().onActivityStopped()
        localBroadcastManager.unregisterReceiver(onPlaybackError)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_AUTH_CALLBACK_RECEIVED, false) == true) {
            resumeAuthenticationAfterCallback()
        }
    }

    private fun resumeAuthenticationAfterCallback() {
        if (authCallbackRecoveryStarted) return
        authCallbackRecoveryStarted = true
        lifecycleScope.launch {
            // This is a recovery handoff for the case where Activity/process recreation removed
            // the polling ViewModel. An active coordinator may also perform the same check; the
            // repository serializes the operation and persisted login state makes it idempotent.
            plexLoginRepo.checkForOAuthAccessToken()
            plexLoginRepo.determineLoginState()
        }
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val openCurrentlyPlaying =
            intent?.extras?.getBoolean(
                FLAG_OPEN_ACTIVITY_TO_CURRENTLY_PLAYING, false,
            ) == true
        if (openCurrentlyPlaying) {
            viewModel.maximizeCurrentlyPlaying()
        }

        val openAudiobookWithId =
            intent?.extras?.getString(
                FLAG_OPEN_ACTIVITY_TO_AUDIOBOOK_WITH_ID,
            ) ?: NO_AUDIOBOOK_FOUND_ID
        if (openAudiobookWithId != NO_AUDIOBOOK_FOUND_ID) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    val audiobook = bookRepository.getAudiobookAsync(openAudiobookWithId)
                    if (audiobook != null && audiobook != EMPTY_AUDIOBOOK) {
                        navigator.showDetails(audiobook.id, audiobook.title, audiobook.isCached)
                    }
                }
            }
        }
    }

    private val onPlaybackError =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                when (intent.action) {
                    ACTION_PLAYBACK_ERROR -> {
                        val errorMessage =
                            intent.getStringExtra(PLAYBACK_ERROR_MESSAGE)
                                ?: getString(R.string.playback_error_unknown)
                        val userMessage =
                            when {
                                errorMessage.contains(
                                    "404",
                                ) -> getString(R.string.playback_error_404)
                                errorMessage.contains(
                                    "503",
                                ) -> getString(R.string.playback_error_503)
                                errorMessage.contains(
                                    "401",
                                ) -> getString(R.string.playback_error_401)
                                else -> errorMessage
                            }
                        viewModel.showUserMessage(userMessage)
                    }
                    else -> throw NoWhenBranchMatchedException(
                        getString(R.string.playback_error_unknown),
                    )
                }
            }
        }

    companion object {
        private const val STATE_SELECTED_NAVIGATION_ITEM = "selected_navigation_item"
        const val EXTRA_AUTH_CALLBACK_RECEIVED = "AUTH_CALLBACK_RECEIVED"
        const val FLAG_OPEN_ACTIVITY_TO_CURRENTLY_PLAYING = "OPEN_ACTIVITY_TO_AUDIOBOOK"
        const val REQUEST_CODE_OPEN_APP_TO_CURRENTLY_PLAYING = -12
        const val FLAG_OPEN_ACTIVITY_TO_AUDIOBOOK_WITH_ID = "OPEN_ACTIVITY_TO_AUDIOBOOK_WITH_ID"

        // add audiobook id to this number to avoid repeats
        const val REQUEST_CODE_PREFIX_OPEN_ACTIVITY_TO_AUDIOBOOK_WITH_ID = -1001110
    }
}
