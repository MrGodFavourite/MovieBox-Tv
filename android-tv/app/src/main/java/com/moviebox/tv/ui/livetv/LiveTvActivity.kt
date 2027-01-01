package com.moviebox.tv.ui.livetv

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import coil.load
import com.moviebox.tv.MovieBoxApp
import com.moviebox.tv.core.theme.AppTheme
import com.moviebox.tv.core.theme.ThemeViews
import com.moviebox.tv.databinding.ActivityLivetvBinding
import com.moviebox.tv.databinding.ItemLivetvChannelBinding
import com.moviebox.tv.livetv.LiveTvChannel
import com.moviebox.tv.livetv.LiveTvRepository
import com.moviebox.tv.playback.Media3PlayerActivity
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Pure Android Views Live TV screen:
 * - Top search EditText
 * - Country switcher at bottom of left sidebar
 * - Right categories rail RecyclerView
 * - 4-column TV / 3-column phone RecyclerView grid using native FocusFinder (zero delay() hacks)
 */
class LiveTvActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLivetvBinding
    private lateinit var app: MovieBoxApp
    private lateinit var channelAdapter: ChannelAdapter

    private var allChannels: List<LiveTvChannel> = emptyList()
    private var activeCategory = "All"
    private var searchQuery = ""
    private var favoritesOnly = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLivetvBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = MovieBoxApp.instance
        applyTheme()

        val isWideScreen = resources.configuration.screenWidthDp >= 720
        binding.rvLivetvChannels.layoutManager = GridLayoutManager(this, if (isWideScreen) 4 else 3)
        (binding.rvLivetvChannels.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        channelAdapter = ChannelAdapter(
            onClick = { ch -> launchChannel(ch) },
            onLongClick = { ch -> toggleFavorite(ch) }
        )
        binding.rvLivetvChannels.adapter = channelAdapter
        binding.rvLivetvCategories.layoutManager = LinearLayoutManager(this)

        binding.btnLivetvBack.setOnClickListener { finish() }
        binding.btnLivetvRefresh.setOnClickListener { loadChannels(forceRefresh = true) }
        binding.btnLivetvFavoritesOnly.setOnClickListener {
            favoritesOnly = !favoritesOnly
            binding.btnLivetvFavoritesOnly.text = if (favoritesOnly) "★ Favorites (On)" else "★ Favorites"
            loadChannels(forceRefresh = false)
        }
        binding.btnLivetvCountry.setOnClickListener { showCountryPicker() }
        binding.etLivetvSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty().trim()
                applyFilters()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        updateCountryLabel()
        loadChannels(forceRefresh = false)
    }

    private fun applyTheme() {
        val spec = AppTheme.current
        ThemeViews.applyToActivity(this, spec, binding.livetvRoot)
        binding.livetvLeftRail.setBackgroundColor(spec.rail)
        binding.livetvRightRail.setBackgroundColor(spec.rail)
        binding.etLivetvSearch.background = ThemeViews.roundedDrawable(this, spec.panel, spec.border, 1, 8)
        binding.etLivetvSearch.setTextColor(spec.text)
        listOf(
            binding.btnLivetvBack, binding.btnLivetvFavoritesOnly,
            binding.btnLivetvRefresh, binding.btnLivetvCountry
        ).forEach {
            it.background = ThemeViews.focusablePillBackground(this, false, spec)
            it.setTextColor(spec.text)
        }
    }

    private fun updateCountryLabel() {
        binding.btnLivetvCountry.text = "Country: ${app.settings.liveTvCountry} ▾"
    }

    private fun showCountryPicker() {
        val countries = LiveTvRepository.COUNTRIES
        val labels = countries.map { "${it.name} (${it.code})" }.toTypedArray()
        ThemeViews.showStyledDialog(
            this,
            AlertDialog.Builder(this)
                .setTitle("Select Live TV Country")
                .setItems(labels) { _, idx ->
                    app.settings.liveTvCountry = countries[idx].code
                    favoritesOnly = false
                    updateCountryLabel()
                    loadChannels(forceRefresh = false)
                }
        )
    }

    private fun loadChannels(forceRefresh: Boolean) {
        binding.pbLivetv.visibility = View.VISIBLE
        lifecycleScope.launch {
            allChannels = if (favoritesOnly) {
                app.liveTvRepository.getFavorites()
            } else {
                app.liveTvRepository.loadChannels(app.settings.liveTvCountry, forceRefresh)
            }
            binding.pbLivetv.visibility = View.GONE
            activeCategory = "All"
            val categories = listOf("All") + allChannels.map { it.category }.distinct().sorted()
            binding.rvLivetvCategories.adapter = CategoryAdapter(categories) { cat ->
                activeCategory = cat
                applyFilters()
            }
            applyFilters()
        }
    }

    private fun applyFilters() {
        val filtered = allChannels.filter { ch ->
            (activeCategory == "All" || ch.category.equals(activeCategory, true)) &&
                (searchQuery.isBlank() || ch.name.contains(searchQuery, true) || ch.category.contains(searchQuery, true))
        }
        channelAdapter.submitList(filtered)
    }

    private fun toggleFavorite(ch: LiveTvChannel) {
        lifecycleScope.launch {
            val added = app.liveTvRepository.toggleFavorite(ch)
            Toast.makeText(
                this@LiveTvActivity,
                if (added) "Added ${ch.name} to Live TV Favorites" else "Removed ${ch.name} from Favorites",
                Toast.LENGTH_SHORT
            ).show()
            if (favoritesOnly) loadChannels(false)
        }
    }

    private fun launchChannel(ch: LiveTvChannel) {
        val hObj = JSONObject()
        for ((k, v) in ch.headers) hObj.put(k, v)
        val intent = Intent(this, Media3PlayerActivity::class.java).apply {
            putExtra(Media3PlayerActivity.EXTRA_URL, ch.streamUrl)
            putExtra(Media3PlayerActivity.EXTRA_TITLE, ch.name)
            putExtra(Media3PlayerActivity.EXTRA_HEADERS_JSON, hObj.toString())
            putExtra(Media3PlayerActivity.EXTRA_DRM_KEY_ID, ch.drmKeyId)
            putExtra(Media3PlayerActivity.EXTRA_DRM_KEY, ch.drmKey)
            putExtra(Media3PlayerActivity.EXTRA_IS_LIVE, true)
        }
        startActivity(intent)
    }

    private class ChannelAdapter(
        private val onClick: (LiveTvChannel) -> Unit,
        private val onLongClick: (LiveTvChannel) -> Unit
    ) : ListAdapter<LiveTvChannel, ChannelAdapter.VH>(DIFF) {
        init { setHasStableIds(true) }
        override fun getItemId(position: Int) = getItem(position).id.hashCode().toLong()

        class VH(val binding: ItemLivetvChannelBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemLivetvChannelBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = getItem(position)
            val spec = AppTheme.current
            holder.binding.channelCardRoot.background =
                ThemeViews.focusableCardBackground(holder.binding.root.context, spec, radiusDp = 8)
            holder.binding.tvChannelName.setTextColor(spec.text)
            holder.binding.tvChannelName.text = ch.name

            val tag = ch.qualityTag()
            if (tag != null) {
                holder.binding.tvChannelQuality.visibility = View.VISIBLE
                holder.binding.tvChannelQuality.text = tag
                holder.binding.tvChannelQuality.setTextColor(spec.accent)
            } else {
                holder.binding.tvChannelQuality.visibility = View.GONE
            }

            if (ch.logoUrl.isNotBlank()) holder.binding.ivChannelLogo.load(ch.logoUrl)
            else holder.binding.ivChannelLogo.setImageDrawable(null)

            holder.binding.channelCardRoot.setOnClickListener { onClick(ch) }
            holder.binding.channelCardRoot.setOnLongClickListener { onLongClick(ch); true }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<LiveTvChannel>() {
                override fun areItemsTheSame(a: LiveTvChannel, b: LiveTvChannel) = a.id == b.id
                override fun areContentsTheSame(a: LiveTvChannel, b: LiveTvChannel) = a == b
            }
        }
    }

    private class CategoryAdapter(
        private val categories: List<String>,
        private val onSelect: (String) -> Unit
    ) : RecyclerView.Adapter<CategoryAdapter.VH>() {
        private var selectedIdx = 0
        class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val tv = TextView(ctx).apply {
                isFocusable = true
                isClickable = true
                textSize = 13f
                val h = ThemeViews.dp(ctx, 10)
                val v = ThemeViews.dp(ctx, 8)
                setPadding(h, v, h, v)
                layoutParams = ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = ThemeViews.dp(ctx, 4) }
            }
            return VH(tv)
        }

        override fun getItemCount() = categories.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val spec = AppTheme.current
            val selected = position == selectedIdx
            holder.tv.text = categories[position]
            holder.tv.setTextColor(if (selected) spec.accent else spec.text)
            holder.tv.background = ThemeViews.focusablePillBackground(holder.tv.context, selected, spec)
            holder.tv.setOnClickListener {
                val old = selectedIdx
                selectedIdx = position
                notifyItemChanged(old)
                notifyItemChanged(position)
                onSelect(categories[position])
            }
        }
    }
}
