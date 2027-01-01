package com.moviebox.tv.ui.details

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import coil.load
import com.moviebox.tv.MovieBoxApp
import com.moviebox.tv.core.model.Episode
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.Season
import com.moviebox.tv.core.model.StreamSource
import com.moviebox.tv.core.storage.FavoriteEntity
import com.moviebox.tv.core.theme.AppTheme
import com.moviebox.tv.core.theme.ThemeViews
import com.moviebox.tv.databinding.ActivityDetailsBinding
import com.moviebox.tv.databinding.ItemStreamRowBinding
import com.moviebox.tv.playback.DownloadManager
import com.moviebox.tv.playback.PlayerBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure Android Views Details screen:
 * - Metadata header + Favorite toggle
 * - Horizontal Season & Episode pickers
 * - Stream Filter Bar (Quality, Codec, Format, Language)
 * - Progressive Flow stream RecyclerView (Line 1: Quality -> Codec -> Format -> Language, Line 2: wrapped filename)
 */
class DetailsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PROVIDER = "extra_provider"
        const val EXTRA_SUBJECT_ID = "extra_subject_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_POSTER = "extra_poster"
        const val EXTRA_MEDIA_TYPE = "extra_media_type"
    }

    private lateinit var binding: ActivityDetailsBinding
    private lateinit var app: MovieBoxApp
    private lateinit var playerBridge: PlayerBridge
    private lateinit var downloadManager: DownloadManager
    private lateinit var streamAdapter: StreamAdapter

    private var currentDetails: MediaDetails? = null
    private var selectedSeason = 1
    private var selectedEpisode = 1
    private var allStreams: List<StreamSource> = emptyList()
    private var streamJob: Job? = null

    private var filterQuality = "All"
    private var filterCodec = "All"
    private var filterFormat = "All"
    private var filterLanguage = "All"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDetailsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = MovieBoxApp.instance
        playerBridge = PlayerBridge(this, app.settings, app.database, lifecycleScope)
        downloadManager = DownloadManager(this, app.settings, lifecycleScope)
        applyTheme()

        val providerId = intent.getStringExtra(EXTRA_PROVIDER) ?: app.settings.activeProvider
        val subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID).orEmpty()
        val initialTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val initialPoster = intent.getStringExtra(EXTRA_POSTER).orEmpty()
        val mediaTypeHint = intent.getStringExtra(EXTRA_MEDIA_TYPE).orEmpty()

        binding.tvDetailsTitle.text = initialTitle.ifBlank { "Loading..." }
        if (initialPoster.isNotBlank()) binding.ivDetailsPoster.load(initialPoster)

        streamAdapter = StreamAdapter(
            onPlay = { stream ->
                val details = currentDetails ?: return@StreamAdapter
                lifecycleScope.launch {
                    val hist = withContext(Dispatchers.IO) {
                        app.database.watchHistoryDao().get(details.provider, details.subjectId)
                    }
                    val resume = if (hist != null && !hist.completed) hist.progressSecs else 0L
                    playerBridge.playStream(details, stream, selectedSeason, selectedEpisode, resume)
                }
            },
            onDownload = { stream ->
                val title = currentDetails?.title ?: initialTitle
                downloadManager.startDownload(title, stream.url, stream.headers)
                Toast.makeText(this, "Downloading: $title", Toast.LENGTH_SHORT).show()
            }
        )
        binding.rvStreams.layoutManager = LinearLayoutManager(this)
        (binding.rvStreams.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.rvStreams.adapter = streamAdapter

        binding.rvSeasons.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvEpisodes.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)

        setupFilterButtons()
        binding.btnDetailsRefresh.setOnClickListener { loadStreams() }
        binding.btnDetailsFavorite.setOnClickListener { toggleFavorite() }

        loadDetails(providerId, subjectId, mediaTypeHint)
    }

    private fun applyTheme() {
        val spec = AppTheme.current
        ThemeViews.applyToActivity(this, spec, binding.detailsRoot)
        binding.tvDetailsTitle.setTextColor(spec.text)
        binding.tvDetailsMeta.setTextColor(spec.textDim)
        binding.tvDetailsOverview.setTextColor(spec.textDim)
        listOf(
            binding.btnDetailsFavorite, binding.btnDetailsRefresh,
            binding.btnFilterQuality, binding.btnFilterCodec,
            binding.btnFilterFormat, binding.btnFilterLanguage
        ).forEach { btn ->
            btn.background = ThemeViews.focusablePillBackground(this, false, spec)
            btn.setTextColor(spec.text)
        }
    }

    private fun loadDetails(providerId: String, subjectId: String, mediaTypeHint: String) {
        lifecycleScope.launch {
            val provider = app.providers.getById(providerId)
            val details = withContext(Dispatchers.IO) {
                runCatching { provider.getDetails(subjectId, mediaTypeHint) }
                    .getOrElse { MediaDetails(providerId, subjectId, intent.getStringExtra(EXTRA_TITLE).orEmpty()) }
            }
            currentDetails = details
            binding.tvDetailsTitle.text = details.title
            binding.tvDetailsOverview.text = details.overview
            binding.tvDetailsMeta.text = listOfNotNull(
                details.year.takeIf { it.isNotBlank() },
                details.rating.takeIf { it.isNotBlank() }?.let { "★ $it" },
                details.genres.take(3).joinToString(", ").takeIf { it.isNotBlank() },
                provider.displayName
            ).joinToString("  •  ")
            if (details.posterUrl.isNotBlank()) binding.ivDetailsPoster.load(details.posterUrl)

            updateFavoriteButton(details)
            bindSeasons(details.seasons)
            loadStreams()
        }
    }

    private fun updateFavoriteButton(details: MediaDetails) {
        lifecycleScope.launch {
            val isFav = withContext(Dispatchers.IO) {
                app.database.favoriteDao().isFavorite(details.provider, details.subjectId)
            }
            binding.btnDetailsFavorite.text = if (isFav) "★ Favorited" else "☆ Favorite"
        }
    }

    private fun toggleFavorite() {
        val details = currentDetails ?: return
        lifecycleScope.launch {
            val nowFav = withContext(Dispatchers.IO) {
                val dao = app.database.favoriteDao()
                if (dao.isFavorite(details.provider, details.subjectId)) {
                    dao.delete(details.provider, details.subjectId)
                    false
                } else {
                    dao.upsert(
                        FavoriteEntity(
                            provider = details.provider,
                            subjectId = details.subjectId,
                            title = details.title,
                            year = details.year,
                            isSeries = details.isSeries,
                            coverUrl = details.posterUrl
                        )
                    )
                    true
                }
            }
            binding.btnDetailsFavorite.text = if (nowFav) "★ Favorited" else "☆ Favorite"
        }
    }

    private fun bindSeasons(seasons: List<Season>) {
        if (seasons.isEmpty()) {
            binding.rvSeasons.visibility = View.GONE
            binding.rvEpisodes.visibility = View.GONE
            return
        }
        binding.rvSeasons.visibility = View.VISIBLE
        binding.rvEpisodes.visibility = View.VISIBLE
        selectedSeason = seasons.first().number
        selectedEpisode = seasons.first().episodes.firstOrNull()?.episode ?: 1

        binding.rvSeasons.adapter = PillAdapter(seasons.map { it.title }, 0) { idx ->
            val s = seasons[idx]
            selectedSeason = s.number
            selectedEpisode = s.episodes.firstOrNull()?.episode ?: 1
            bindEpisodes(s.episodes)
            loadStreams()
        }
        bindEpisodes(seasons.first().episodes)
    }

    private fun bindEpisodes(episodes: List<Episode>) {
        binding.rvEpisodes.adapter = PillAdapter(episodes.map { "E${it.episode}" }, 0) { idx ->
            selectedEpisode = episodes[idx].episode
            loadStreams()
        }
    }

    private fun loadStreams() {
        val details = currentDetails ?: return
        streamJob?.cancel()
        allStreams = emptyList()
        streamAdapter.submitList(emptyList())
        binding.pbStreams.visibility = View.VISIBLE

        val provider = app.providers.getById(details.provider)
        streamJob = lifecycleScope.launch {
            provider.streamFlow(details, selectedSeason, selectedEpisode)
                .catch {
                    binding.pbStreams.visibility = View.GONE
                    Toast.makeText(this@DetailsActivity, "Stream lookup failed", Toast.LENGTH_SHORT).show()
                }
                .collect { streams ->
                    allStreams = streams
                    applyStreamFilters()
                }
            binding.pbStreams.visibility = View.GONE
        }
    }

    private fun setupFilterButtons() {
        binding.btnFilterQuality.setOnClickListener {
            val opts = (listOf("All") + allStreams.mapNotNull { it.quality.takeIf(String::isNotBlank) }.distinct())
            pickFilter("Quality", opts) { filterQuality = it; binding.btnFilterQuality.text = "Quality: $it"; applyStreamFilters() }
        }
        binding.btnFilterCodec.setOnClickListener {
            val opts = (listOf("All") + allStreams.mapNotNull { it.codec.takeIf(String::isNotBlank) }.distinct())
            pickFilter("Codec", opts) { filterCodec = it; binding.btnFilterCodec.text = "Codec: $it"; applyStreamFilters() }
        }
        binding.btnFilterFormat.setOnClickListener {
            val opts = (listOf("All") + allStreams.mapNotNull { it.format.takeIf(String::isNotBlank) }.distinct())
            pickFilter("Format", opts) { filterFormat = it; binding.btnFilterFormat.text = "Format: $it"; applyStreamFilters() }
        }
        binding.btnFilterLanguage.setOnClickListener {
            val opts = (listOf("All") + allStreams.mapNotNull { it.language.takeIf(String::isNotBlank) }.distinct())
            pickFilter("Language", opts) { filterLanguage = it; binding.btnFilterLanguage.text = "Language: $it"; applyStreamFilters() }
        }
    }

    private fun pickFilter(title: String, options: List<String>, onPick: (String) -> Unit) {
        ThemeViews.showStyledDialog(
            this,
            AlertDialog.Builder(this)
                .setTitle("Filter $title")
                .setItems(options.toTypedArray()) { _, idx -> onPick(options[idx]) }
        )
    }

    private fun applyStreamFilters() {
        val filtered = allStreams.filter { s ->
            (filterQuality == "All" || s.quality.equals(filterQuality, true)) &&
                (filterCodec == "All" || s.codec.equals(filterCodec, true)) &&
                (filterFormat == "All" || s.format.contains(filterFormat, true)) &&
                (filterLanguage == "All" || s.language.contains(filterLanguage, true))
        }
        streamAdapter.submitList(filtered)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        playerBridge.onActivityResult(requestCode, data)
    }

    override fun onResume() {
        super.onResume()
        playerBridge.onActivityResumed()
    }

    override fun onDestroy() {
        streamJob?.cancel()
        downloadManager.cancel()
        playerBridge.shutdown()
        super.onDestroy()
    }

    private class PillAdapter(
        private val labels: List<String>,
        private var selectedIdx: Int,
        private val onSelect: (Int) -> Unit
    ) : RecyclerView.Adapter<PillAdapter.VH>() {
        class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val tv = TextView(ctx).apply {
                isFocusable = true
                isClickable = true
                textSize = 13f
                val h = ThemeViews.dp(ctx, 12)
                val v = ThemeViews.dp(ctx, 6)
                setPadding(h, v, h, v)
                layoutParams = ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = ThemeViews.dp(ctx, 8) }
            }
            return VH(tv)
        }

        override fun getItemCount() = labels.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val spec = AppTheme.current
            val selected = position == selectedIdx
            holder.tv.text = labels[position]
            holder.tv.setTextColor(if (selected) spec.accent else spec.text)
            holder.tv.background = ThemeViews.focusablePillBackground(holder.tv.context, selected, spec)
            holder.tv.setOnClickListener {
                val old = selectedIdx
                selectedIdx = position
                notifyItemChanged(old)
                notifyItemChanged(position)
                onSelect(position)
            }
        }
    }

    private class StreamAdapter(
        private val onPlay: (StreamSource) -> Unit,
        private val onDownload: (StreamSource) -> Unit
    ) : ListAdapter<StreamSource, StreamAdapter.VH>(DIFF) {
        init { setHasStableIds(true) }
        override fun getItemId(position: Int) = getItem(position).id.hashCode().toLong()

        class VH(val binding: ItemStreamRowBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemStreamRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            val spec = AppTheme.current
            holder.binding.streamRowRoot.background =
                ThemeViews.focusableCardBackground(holder.binding.root.context, spec, radiusDp = 8)
            holder.binding.tvStreamPrimary.setTextColor(spec.text)
            holder.binding.tvStreamFilename.setTextColor(spec.textDim)
            holder.binding.tvStreamPrimary.text = item.primaryMetadataLine()
            holder.binding.tvStreamFilename.text = item.secondaryFilenameLine()
            holder.binding.streamRowRoot.setOnClickListener { onPlay(item) }
            holder.binding.streamRowRoot.setOnLongClickListener { onDownload(item); true }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<StreamSource>() {
                override fun areItemsTheSame(a: StreamSource, b: StreamSource) = a.id == b.id
                override fun areContentsTheSame(a: StreamSource, b: StreamSource) = a == b
            }
        }
    }
}
