package com.moviebox.tv.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.format.Formatter
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.moviebox.tv.BuildConfig
import com.moviebox.tv.MovieBoxApp
import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaType
import com.moviebox.tv.core.storage.BackupManager
import com.moviebox.tv.core.storage.FavoriteEntity
import com.moviebox.tv.core.theme.APP_THEMES
import com.moviebox.tv.core.theme.AppTheme
import com.moviebox.tv.core.theme.ThemeSpec
import com.moviebox.tv.core.theme.ThemeViews
import com.moviebox.tv.core.util.AddonWebServer
import com.moviebox.tv.core.util.AppLogger
import com.moviebox.tv.core.util.UpdateManager
import com.moviebox.tv.databinding.ActivityMainBinding
import com.moviebox.tv.livetv.LiveTvChannel
import com.moviebox.tv.playback.DownloadManager
import com.moviebox.tv.playback.Media3PlayerActivity
import com.moviebox.tv.playback.PlayerBridge
import com.moviebox.tv.ui.details.DetailsActivity
import com.moviebox.tv.ui.home.HoldMenuDialog
import com.moviebox.tv.ui.home.HomeRowAdapter
import com.moviebox.tv.ui.home.PosterAdapter
import com.moviebox.tv.ui.livetv.LiveTvActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Unified Pure Kotlin Android Views MainActivity:
 * - Auto-hiding left navigation sidebar (translationX animation on D-pad Left / Menu)
 * - Direct `Select Source` popup from the Home provider header
 * - Home, Search, Favorites, Downloads, Settings panels + Live TV launcher
 * - Full cleanup in onDestroy() (cancels updater, downloads, proxy, addon web server)
 */
class MainActivity : AppCompatActivity() {

    private enum class Tab { HOME, SEARCH, FAVORITES, DOWNLOADS, SETTINGS }

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: MovieBoxApp
    private lateinit var playerBridge: PlayerBridge
    private lateinit var downloadManager: DownloadManager
    private lateinit var updateManager: UpdateManager
    private lateinit var backupManager: BackupManager
    private lateinit var homeRowAdapter: HomeRowAdapter
    private lateinit var searchAdapter: PosterAdapter
    private lateinit var favoritesAdapter: PosterAdapter

    private var addonWebServer: AddonWebServer? = null
    private var currentTab = Tab.HOME
    private var sidebarVisible = false
    private var homeJob: Job? = null
    private var searchJob: Job? = null
    private var selectedSearchProviderId: String? = null

    private val themeListener: (ThemeSpec) -> Unit = { spec ->
        runOnUiThread { applyTheme(spec) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = MovieBoxApp.instance
        playerBridge = PlayerBridge(this, app.settings, app.database, lifecycleScope) { loadHome() }
        downloadManager = DownloadManager(this, app.settings, lifecycleScope)
        updateManager = UpdateManager(this, app.settings.prefs, lifecycleScope)
        backupManager = BackupManager(app.database, app.settings) { hasStoragePermission() }

        AppTheme.addListener(themeListener)
        setupNavigation()
        setupHome()
        setupSearch()
        setupFavorites()
        setupDownloads()
        applyTheme(AppTheme.current)

        switchTab(Tab.HOME)
        updateManager.checkForUpdates(manual = false)
    }

    private fun hasStoragePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    private fun applyTheme(spec: ThemeSpec) {
        ThemeViews.applyToActivity(this, spec, binding.rootContainer)
        binding.leftSidebar.setBackgroundColor(spec.rail)
        binding.topBar.setBackgroundColor(spec.mantle)
        binding.tvStatusBanner.setTextColor(spec.textDim)
        binding.btnMenuToggle.background = ThemeViews.focusablePillBackground(this, false, spec)
        binding.btnMenuToggle.setTextColor(spec.text)
        binding.btnSourceSelector.background = ThemeViews.focusablePillBackground(this, true, spec)
        binding.btnSourceSelector.setTextColor(spec.text)
        binding.etSearchQuery.background = ThemeViews.roundedDrawable(this, spec.panel, spec.border, 1, 8)
        binding.etSearchQuery.setTextColor(spec.text)
        binding.btnSearchGo.background = ThemeViews.focusablePillBackground(this, true, spec)
        binding.btnSearchGo.setTextColor(spec.text)
        binding.btnDownloadStorage.background = ThemeViews.focusablePillBackground(this, false, spec)
        binding.btnDownloadCancel.background = ThemeViews.focusablePillBackground(this, false, spec)

        val navButtons = listOf(
            binding.navHome to Tab.HOME,
            binding.navSearch to Tab.SEARCH,
            binding.navFavorites to Tab.FAVORITES,
            binding.navDownloads to Tab.DOWNLOADS,
            binding.navSettings to Tab.SETTINGS
        )
        for ((view, tab) in navButtons) {
            val selected = tab == currentTab
            view.background = ThemeViews.focusablePillBackground(this, selected, spec)
            view.setTextColor(if (selected) spec.accent else spec.text)
        }
        binding.navLivetv.background = ThemeViews.focusablePillBackground(this, false, spec)
        binding.navLivetv.setTextColor(spec.text)

        if (currentTab == Tab.SETTINGS) rebuildSettingsPanel()
    }

    private fun setupNavigation() {
        binding.btnMenuToggle.setOnClickListener { toggleSidebar(!sidebarVisible) }
        binding.btnSourceSelector.setOnClickListener { showSourceSelectorPopup() }

        binding.navHome.setOnClickListener { toggleSidebar(false); switchTab(Tab.HOME) }
        binding.navLivetv.setOnClickListener {
            toggleSidebar(false)
            startActivity(Intent(this, LiveTvActivity::class.java))
        }
        binding.navSearch.setOnClickListener { toggleSidebar(false); switchTab(Tab.SEARCH) }
        binding.navFavorites.setOnClickListener { toggleSidebar(false); switchTab(Tab.FAVORITES) }
        binding.navDownloads.setOnClickListener { toggleSidebar(false); switchTab(Tab.DOWNLOADS) }
        binding.navSettings.setOnClickListener { toggleSidebar(false); switchTab(Tab.SETTINGS) }
    }

    private fun toggleSidebar(show: Boolean) {
        sidebarVisible = show
        val targetX = if (show) 0f else -ThemeViews.dp(this, 220).toFloat()
        binding.leftSidebar.animate().translationX(targetX).setDuration(150L).start()
        if (show) {
            binding.navHome.post { binding.navHome.requestFocus() }
        } else {
            binding.rvHomeRows.post { binding.rvHomeRows.requestFocus() }
        }
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
        binding.rvHomeRows.visibility = if (tab == Tab.HOME) View.VISIBLE else View.GONE
        binding.panelSearch.visibility = if (tab == Tab.SEARCH) View.VISIBLE else View.GONE
        binding.rvFavorites.visibility = if (tab == Tab.FAVORITES) View.VISIBLE else View.GONE
        binding.panelDownloads.visibility = if (tab == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        binding.panelSettings.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.GONE
        applyTheme(AppTheme.current)

        when (tab) {
            Tab.HOME -> loadHome()
            Tab.SEARCH -> binding.etSearchQuery.requestFocus()
            Tab.FAVORITES -> loadFavorites()
            Tab.DOWNLOADS -> refreshCompletedDownloads()
            Tab.SETTINGS -> rebuildSettingsPanel()
        }
    }

    private fun setupHome() {
        homeRowAdapter = HomeRowAdapter(
            onCardClick = { card -> openCard(card) },
            onCardLongClick = { card -> openHoldMenu(card) }
        )
        binding.rvHomeRows.layoutManager = LinearLayoutManager(this)
        (binding.rvHomeRows.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.rvHomeRows.adapter = homeRowAdapter
        updateSourceLabel()
    }

    private fun updateSourceLabel() {
        val active = app.providers.getById(app.settings.activeProvider)
        binding.btnSourceSelector.text = "${active.displayName} ▾"
    }

    private fun showSourceSelectorPopup() {
        val enabled = app.providers.enabled(app.settings.enabledProviders)
        val labels = enabled.map { it.displayName }.toTypedArray()
        ThemeViews.showStyledDialog(
            this,
            AlertDialog.Builder(this)
                .setTitle("Select Source")
                .setItems(labels) { _, idx ->
                    app.settings.activeProvider = enabled[idx].id
                    updateSourceLabel()
                    if (currentTab != Tab.HOME) switchTab(Tab.HOME) else loadHome()
                }
        )
    }

    private fun loadHome() {
        homeJob?.cancel()
        binding.mainLoading.visibility = View.VISIBLE
        val provider = app.providers.getById(app.settings.activeProvider)
        binding.tvStatusBanner.text = "Loading ${provider.displayName}..."

        homeJob = lifecycleScope.launch {
            val rows = mutableListOf<HomeRow>()

            // 1. Continue Watching & Watch History
            if (app.settings.showWatchHistoryOnHome) {
                val cw = withContext(Dispatchers.IO) { app.database.watchHistoryDao().getContinueWatching(20) }
                if (cw.isNotEmpty()) {
                    rows.add(
                        HomeRow(
                            "continue_watching",
                            "Continue Watching",
                            cw.map {
                                MediaCard(
                                    provider = it.provider, subjectId = it.subjectId, title = it.title,
                                    mediaType = if (it.isSeries) MediaType.SERIES else MediaType.MOVIE,
                                    year = it.year, posterUrl = it.coverUrl,
                                    progressSecs = it.progressSecs, durationSecs = it.durationSecs,
                                    season = it.season, episode = it.episode
                                )
                            }
                        )
                    )
                }
                val hist = withContext(Dispatchers.IO) { app.database.watchHistoryDao().getRecent(20) }
                if (hist.isNotEmpty()) {
                    rows.add(
                        HomeRow(
                            "watch_history",
                            "Watch History",
                            hist.map {
                                MediaCard(
                                    provider = it.provider, subjectId = it.subjectId, title = it.title,
                                    mediaType = if (it.isSeries) MediaType.SERIES else MediaType.MOVIE,
                                    year = it.year, posterUrl = it.coverUrl,
                                    progressSecs = it.progressSecs, durationSecs = it.durationSecs,
                                    season = it.season, episode = it.episode
                                )
                            }
                        )
                    )
                }
            }

            // 2. Favorites + Live TV in Home Favorites (1.75:1 cards)
            if (app.settings.showFavoritesOnHome) {
                val favs = withContext(Dispatchers.IO) { app.database.favoriteDao().getAll() }
                if (favs.isNotEmpty()) {
                    rows.add(
                        HomeRow(
                            "home_favorites",
                            "Favorites",
                            favs.map {
                                MediaCard(
                                    provider = it.provider, subjectId = it.subjectId, title = it.title,
                                    mediaType = if (it.isSeries) MediaType.SERIES else MediaType.MOVIE,
                                    year = it.year, posterUrl = it.coverUrl
                                )
                            }
                        )
                    )
                }
                if (app.settings.showLiveTvInHomeFavorites) {
                    val tvFavs = withContext(Dispatchers.IO) { app.liveTvRepository.getFavorites() }
                    if (tvFavs.isNotEmpty()) {
                        rows.add(
                            HomeRow(
                                id = "home_livetv_favorites",
                                title = "Live TV Favorites",
                                items = tvFavs.map {
                                    MediaCard(
                                        provider = "livetv",
                                        subjectId = it.id,
                                        title = it.name,
                                        posterUrl = it.logoUrl,
                                        badge = it.qualityTag() ?: it.category,
                                        isLiveTvCard = true,
                                        liveTvChannelId = it.id
                                    )
                                },
                                isWideCard = true
                            )
                        )
                    }
                }
            }

            // Show local rows immediately while fetching network catalog
            homeRowAdapter.submitList(rows.toList())

            val remoteRows = withContext(Dispatchers.IO) {
                runCatching { provider.getHomeRows() }.getOrDefault(emptyList())
            }
            rows.addAll(remoteRows)
            homeRowAdapter.submitList(rows.toList())
            binding.mainLoading.visibility = View.GONE
            binding.tvStatusBanner.text = if (remoteRows.isEmpty()) {
                "${provider.displayName} (no items)"
            } else {
                "${provider.displayName} • ${remoteRows.sumOf { it.items.size }} titles"
            }
        }
    }

    private fun setupSearch() {
        searchAdapter = PosterAdapter(
            onClick = { openCard(it) },
            onLongClick = { openHoldMenu(it) }
        )
        binding.rvSearchResults.layoutManager = GridLayoutManager(this, 6)
        (binding.rvSearchResults.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.rvSearchResults.adapter = searchAdapter

        binding.btnSearchGo.setOnClickListener { runSearch() }
        binding.etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch()
                true
            } else false
        }
    }

    private fun runSearch() {
        val q = binding.etSearchQuery.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) return
        searchJob?.cancel()
        binding.mainLoading.visibility = View.VISIBLE
        binding.tvStatusBanner.text = "Searching \"$q\"..."

        searchJob = lifecycleScope.launch {
            val providers = if (selectedSearchProviderId != null) {
                listOf(app.providers.getById(selectedSearchProviderId))
            } else {
                app.providers.enabled(app.settings.enabledProviders).take(4)
            }
            val combined = mutableListOf<MediaCard>()
            withContext(Dispatchers.IO) {
                for (p in providers) {
                    val res = runCatching { p.search(q) }.getOrDefault(emptyList())
                    combined.addAll(res)
                }
            }
            searchAdapter.submitList(combined.distinctBy { it.stableKey })
            binding.mainLoading.visibility = View.GONE
            binding.tvStatusBanner.text = "Found ${combined.size} results for \"$q\""
        }
    }

    private fun setupFavorites() {
        favoritesAdapter = PosterAdapter(
            onClick = { openCard(it) },
            onLongClick = { openHoldMenu(it) }
        )
        binding.rvFavorites.layoutManager = GridLayoutManager(this, 6)
        binding.rvFavorites.adapter = favoritesAdapter
    }

    private fun loadFavorites() {
        lifecycleScope.launch {
            val favs = withContext(Dispatchers.IO) { app.database.favoriteDao().getAll() }
            favoritesAdapter.submitList(
                favs.map {
                    MediaCard(
                        provider = it.provider, subjectId = it.subjectId, title = it.title,
                        mediaType = if (it.isSeries) MediaType.SERIES else MediaType.MOVIE,
                        year = it.year, posterUrl = it.coverUrl
                    )
                }
            )
        }
    }

    private fun setupDownloads() {
        binding.btnDownloadCancel.setOnClickListener { downloadManager.cancel() }
        binding.btnDownloadStorage.setOnClickListener { showStoragePicker() }
        lifecycleScope.launch {
            downloadManager.state.collect { st ->
                binding.tvDownloadActive.text = if (st.active) {
                    "${st.title} — ${st.status} (${st.progressPercent}%)"
                } else {
                    st.status
                }
                binding.pbDownload.visibility = if (st.active) View.VISIBLE else View.GONE
                binding.pbDownload.progress = st.progressPercent
                binding.btnDownloadCancel.visibility = if (st.active) View.VISIBLE else View.GONE
                if (!st.active) refreshCompletedDownloads()
            }
        }
    }

    private fun refreshCompletedDownloads() {
        val files = downloadManager.listCompletedFiles()
        binding.tvDownloadsList.text = if (files.isEmpty()) {
            "Storage: ${downloadManager.activeDownloadDir().absolutePath}\n\nNo completed downloads yet."
        } else {
            buildString {
                append("Storage: ${downloadManager.activeDownloadDir().absolutePath}\n\n")
                for (f in files) {
                    append("• ${f.name} (${Formatter.formatShortFileSize(this@MainActivity, f.length())})\n")
                }
            }
        }
    }

    private fun showStoragePicker() {
        val destinations = downloadManager.discoverWritableDestinations()
        val labels = destinations.map { "${it.label}\n${it.path}" }.toTypedArray()
        ThemeViews.showStyledDialog(
            this,
            AlertDialog.Builder(this)
                .setTitle("Download Storage Location")
                .setItems(labels) { _, idx ->
                    app.settings.downloadDirPath = destinations[idx].path
                    Toast.makeText(this, "Download folder updated", Toast.LENGTH_SHORT).show()
                    refreshCompletedDownloads()
                }
        )
    }

    private fun openCard(card: MediaCard) {
        if (card.isLiveTvCard) {
            lifecycleScope.launch {
                val ch = app.liveTvRepository.getFavorites().firstOrNull { it.id == card.liveTvChannelId }
                if (ch != null) launchLiveTvChannel(ch)
            }
            return
        }
        val intent = Intent(this, DetailsActivity::class.java).apply {
            putExtra(DetailsActivity.EXTRA_PROVIDER, card.provider)
            putExtra(DetailsActivity.EXTRA_SUBJECT_ID, card.subjectId)
            putExtra(DetailsActivity.EXTRA_TITLE, card.title)
            putExtra(DetailsActivity.EXTRA_POSTER, card.posterUrl)
            putExtra(DetailsActivity.EXTRA_MEDIA_TYPE, if (card.isSeries) "series" else "movie")
        }
        startActivity(intent)
    }

    private fun launchLiveTvChannel(ch: LiveTvChannel) {
        val hObj = JSONObject()
        for ((k, v) in ch.headers) hObj.put(k, v)
        startActivity(
            Intent(this, Media3PlayerActivity::class.java).apply {
                putExtra(Media3PlayerActivity.EXTRA_URL, ch.streamUrl)
                putExtra(Media3PlayerActivity.EXTRA_TITLE, ch.name)
                putExtra(Media3PlayerActivity.EXTRA_HEADERS_JSON, hObj.toString())
                putExtra(Media3PlayerActivity.EXTRA_DRM_KEY_ID, ch.drmKeyId)
                putExtra(Media3PlayerActivity.EXTRA_DRM_KEY, ch.drmKey)
                putExtra(Media3PlayerActivity.EXTRA_IS_LIVE, true)
            }
        )
    }

    private fun openHoldMenu(card: MediaCard) {
        lifecycleScope.launch {
            val isFav = withContext(Dispatchers.IO) {
                if (card.isLiveTvCard) app.database.liveTvFavoriteDao().isFavorite(card.liveTvChannelId)
                else app.database.favoriteDao().isFavorite(card.provider, card.subjectId)
            }
            HoldMenuDialog.show(
                activity = this@MainActivity,
                card = card,
                isFavorite = isFav,
                activePlayerLabel = playerBridge.activePlayerLabel(),
                onToggleFavorite = {
                    lifecycleScope.launch(Dispatchers.IO) {
                        if (card.isLiveTvCard) {
                            app.database.liveTvFavoriteDao().delete(card.liveTvChannelId)
                        } else if (isFav) {
                            app.database.favoriteDao().delete(card.provider, card.subjectId)
                        } else {
                            app.database.favoriteDao().upsert(
                                FavoriteEntity(
                                    provider = card.provider, subjectId = card.subjectId,
                                    title = card.title, year = card.year,
                                    isSeries = card.isSeries, coverUrl = card.posterUrl
                                )
                            )
                        }
                        withContext(Dispatchers.Main) { loadHome() }
                    }
                },
                onRemoveFromHistory = {
                    lifecycleScope.launch(Dispatchers.IO) {
                        app.database.watchHistoryDao().delete(card.provider, card.subjectId)
                        withContext(Dispatchers.Main) { loadHome() }
                    }
                },
                onChoosePlayer = { playerBridge.showDefaultPlayerDialog() },
                onDownload = { openCard(card) },
                onCheckUpdates = { updateManager.checkForUpdates(manual = true) }
            )
        }
    }

    private fun rebuildSettingsPanel() {
        val spec = AppTheme.current
        val container = binding.settingsContainer
        container.removeAllViews()

        fun addSection(title: String) {
            container.addView(
                TextView(this).apply {
                    text = title
                    setTextColor(spec.accent)
                    textSize = 15f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(0, ThemeViews.dp(this@MainActivity, 14), 0, ThemeViews.dp(this@MainActivity, 6))
                }
            )
        }

        fun addRow(label: String, value: String, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = "$label   —   $value"
                setTextColor(spec.text)
                textSize = 14f
                isFocusable = true
                isClickable = true
                background = ThemeViews.focusableCardBackground(this@MainActivity, spec, radiusDp = 8)
                val h = ThemeViews.dp(this@MainActivity, 14)
                val v = ThemeViews.dp(this@MainActivity, 12)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = ThemeViews.dp(this@MainActivity, 6) }
                setOnClickListener { onClick() }
            }
            container.addView(tv)
        }

        addSection("Appearance")
        addRow("Theme (12 Flat Zero-Blur Themes)", app.settings.themeName) { showThemePicker() }
        addRow("Show Watch History on Home", if (app.settings.showWatchHistoryOnHome) "ON" else "OFF") {
            app.settings.showWatchHistoryOnHome = !app.settings.showWatchHistoryOnHome
            rebuildSettingsPanel()
        }
        addRow("Show Favorites on Home", if (app.settings.showFavoritesOnHome) "ON" else "OFF") {
            app.settings.showFavoritesOnHome = !app.settings.showFavoritesOnHome
            rebuildSettingsPanel()
        }
        addRow("Show Live TV in Home Favorites", if (app.settings.showLiveTvInHomeFavorites) "ON" else "OFF") {
            app.settings.showLiveTvInHomeFavorites = !app.settings.showLiveTvInHomeFavorites
            rebuildSettingsPanel()
        }

        addSection("Providers & Addons")
        addRow("Active Source", app.providers.getById(app.settings.activeProvider).displayName) {
            showSourceSelectorPopup()
        }
        addRow("Installed Addons", "${app.settings.getAddons().count { it.enabled }} enabled") {
            showAddonsManager()
        }
        addRow("Add Addon from Phone Browser (Port 8765)", "Start Web Server") {
            showPhoneAddonServerDialog()
        }

        addSection("Playback & Storage")
        addRow("Video Player", playerBridge.activePlayerLabel()) {
            playerBridge.showDefaultPlayerDialog { rebuildSettingsPanel() }
        }
        addRow("Download Folder (Internal / USB)", downloadManager.activeDownloadDir().absolutePath) {
            showStoragePicker()
        }

        addSection("Network")
        addRow("DNS-over-HTTPS (DoH)", if (app.settings.dohEnabled) "Enabled (Cloudflare/Google)" else "Off (System Private DNS / VPN)") {
            app.settings.dohEnabled = !app.settings.dohEnabled
            rebuildSettingsPanel()
        }

        addSection("Backup & Updates")
        addRow("Backup to Documents/MovieBox-backup", "Export JSON") {
            lifecycleScope.launch {
                val res = backupManager.backupNow()
                Toast.makeText(
                    this@MainActivity,
                    res.fold({ "Backed up to ${it.name}" }, { "Backup failed: ${it.message}" }),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        addRow("Restore from Documents/MovieBox-backup", "Import JSON") {
            lifecycleScope.launch {
                val res = backupManager.restoreNow()
                Toast.makeText(
                    this@MainActivity,
                    res.fold({ "Restored $it backup files" }, { "Restore failed: ${it.message}" }),
                    Toast.LENGTH_LONG
                ).show()
                AppTheme.select(app.settings.themeName)
            }
        }
        addRow("Check for Updates", "v${BuildConfig.VERSION_NAME} (#${BuildConfig.RELEASE_RUN_NUMBER})") {
            updateManager.checkForUpdates(manual = true)
        }
        addRow("View Diagnostics Logs", "moviebox.log") {
            ThemeViews.showStyledDialog(
                this,
                AlertDialog.Builder(this)
                    .setTitle("Diagnostics Logs")
                    .setMessage(AppLogger.readRecentLines(80))
                    .setPositiveButton("Close", null)
            )
        }
    }

    private fun showThemePicker() {
        val labels = APP_THEMES.map { "${it.id}  —  ${it.subtitle}" }.toTypedArray()
        ThemeViews.showStyledDialog(
            this,
            AlertDialog.Builder(this)
                .setTitle("Select Theme")
                .setItems(labels) { _, idx ->
                    val chosen = APP_THEMES[idx].id
                    app.settings.themeName = chosen
                    AppTheme.select(chosen)
                }
        )
    }

    private fun showAddonsManager() {
        val addons = app.settings.getAddons()
        val labels = addons.map { "${if (it.enabled) "✓" else "✗"} ${it.name.ifBlank { it.url }}" }.toTypedArray()
        ThemeViews.showStyledDialog(
            this,
            AlertDialog.Builder(this)
                .setTitle("Stremio / Nuvio Addons (Click to Toggle)")
                .setItems(labels) { _, idx ->
                    val item = addons[idx]
                    app.settings.toggleAddon(item.url, !item.enabled)
                    rebuildSettingsPanel()
                }
                .setNegativeButton("Close", null)
        )
    }

    private fun showPhoneAddonServerDialog() {
        addonWebServer?.stop()
        val server = AddonWebServer { url ->
            app.settings.addAddon(url)
            Toast.makeText(this, "Addon installed: $url", Toast.LENGTH_LONG).show()
            rebuildSettingsPanel()
        }
        val address = server.start()
        addonWebServer = server
        if (address == null) {
            Toast.makeText(this, "Could not start local web server", Toast.LENGTH_SHORT).show()
            return
        }
        ThemeViews.showStyledDialog(
            this,
            AlertDialog.Builder(this)
                .setTitle("Phone Addon Setup")
                .setMessage("Open this address in your phone browser on the same Wi-Fi:\n\n$address\n\nPaste any Stremio / AIOStreams manifest URL to install it directly on your TV.")
                .setPositiveButton("Stop Server") { _, _ ->
                    addonWebServer?.stop()
                    addonWebServer = null
                }
                .setOnCancelListener {
                    addonWebServer?.stop()
                    addonWebServer = null
                }
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    toggleSidebar(!sidebarVisible)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (sidebarVisible) {
                        toggleSidebar(false)
                        return true
                    }
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (sidebarVisible) {
                        toggleSidebar(false)
                        return true
                    }
                    if (currentTab != Tab.HOME) {
                        switchTab(Tab.HOME)
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        playerBridge.onActivityResult(requestCode, data)
    }

    override fun onResume() {
        super.onResume()
        updateManager.onResume()
        playerBridge.onActivityResumed()
    }

    override fun onDestroy() {
        AppTheme.removeListener(themeListener)
        homeJob?.cancel()
        searchJob?.cancel()
        updateManager.cancel()
        downloadManager.cancel()
        playerBridge.shutdown()
        addonWebServer?.stop()
        addonWebServer = null
        super.onDestroy()
    }
}
