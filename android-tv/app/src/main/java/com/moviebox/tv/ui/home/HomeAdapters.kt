package com.moviebox.tv.ui.home

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import coil.load
import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.theme.AppTheme
import com.moviebox.tv.core.theme.ThemeViews
import com.moviebox.tv.databinding.ItemHomeRowBinding
import com.moviebox.tv.databinding.ItemPosterCardBinding

class PosterAdapter(
    private val isWideCard: Boolean = false,
    private val onClick: (MediaCard) -> Unit,
    private val onLongClick: (MediaCard) -> Unit
) : ListAdapter<MediaCard, PosterAdapter.VH>(DIFF) {

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).stableKey.hashCode().toLong()

    class VH(val binding: ItemPosterCardBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemPosterCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        if (isWideCard) {
            // 1.75:1 landscape card for Live TV in Home Favorites
            val ctx = parent.context
            binding.cardRoot.layoutParams = ViewGroup.MarginLayoutParams(
                ThemeViews.dp(ctx, 210),
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                val m = ThemeViews.dp(ctx, 5)
                setMargins(m, m, m, m)
            }
            binding.ivPoster.parent?.let { container ->
                (container as View).layoutParams.height = ThemeViews.dp(ctx, 120)
            }
        }
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val b = holder.binding
        val spec = AppTheme.current

        b.cardRoot.background = ThemeViews.focusableCardBackground(b.root.context, spec, radiusDp = 10)
        b.tvTitle.setTextColor(spec.text)
        b.tvSubtitle.setTextColor(spec.textDim)
        b.tvTitle.text = item.title

        val sub = buildString {
            if (item.isLiveTvCard) {
                append(item.badge.ifBlank { "Live TV" })
            } else {
                if (item.year.isNotBlank()) append(item.year)
                if (item.season > 0 && item.episode > 0) {
                    if (isNotEmpty()) append(" • ")
                    append("S${item.season}E${item.episode}")
                } else if (item.rating.isNotBlank()) {
                    if (isNotEmpty()) append(" • ")
                    append("★ ${item.rating}")
                }
            }
        }
        b.tvSubtitle.text = sub

        if (item.badge.isNotBlank() && !item.isLiveTvCard) {
            b.tvBadge.visibility = View.VISIBLE
            b.tvBadge.text = item.badge
        } else {
            b.tvBadge.visibility = View.GONE
        }

        if (item.durationSecs > 0 && item.progressSecs > 0) {
            b.pbProgress.visibility = View.VISIBLE
            b.pbProgress.progress = ((item.progressSecs * 100L) / item.durationSecs).toInt().coerceIn(1, 100)
        } else {
            b.pbProgress.visibility = View.GONE
        }

        if (item.posterUrl.isNotBlank()) {
            b.ivPoster.load(item.posterUrl)
        } else {
            b.ivPoster.setImageDrawable(null)
            b.ivPoster.setBackgroundColor(spec.panel)
        }

        b.cardRoot.setOnClickListener { onClick(item) }
        b.cardRoot.setOnLongClickListener {
            onLongClick(item)
            true
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<MediaCard>() {
            override fun areItemsTheSame(a: MediaCard, b: MediaCard) = a.stableKey == b.stableKey
            override fun areContentsTheSame(a: MediaCard, b: MediaCard) = a == b
        }
    }
}

class HomeRowAdapter(
    private val onCardClick: (MediaCard) -> Unit,
    private val onCardLongClick: (MediaCard) -> Unit
) : ListAdapter<HomeRow, HomeRowAdapter.RowVH>(ROW_DIFF) {

    private val sharedPool = RecyclerView.RecycledViewPool()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).id.hashCode().toLong()

    class RowVH(val binding: ItemHomeRowBinding) : RecyclerView.ViewHolder(binding.root) {
        var posterAdapter: PosterAdapter? = null
        var boundWide: Boolean = false
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
        val binding = ItemHomeRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        binding.rvRowItems.layoutManager =
            LinearLayoutManager(parent.context, LinearLayoutManager.HORIZONTAL, false)
        binding.rvRowItems.setRecycledViewPool(sharedPool)
        (binding.rvRowItems.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        return RowVH(binding)
    }

    override fun onBindViewHolder(holder: RowVH, position: Int) {
        val row = getItem(position)
        val spec = AppTheme.current
        holder.binding.tvRowTitle.setTextColor(spec.text)
        holder.binding.tvRowTitle.text = row.title

        if (holder.posterAdapter == null || holder.boundWide != row.isWideCard) {
            holder.boundWide = row.isWideCard
            holder.posterAdapter = PosterAdapter(row.isWideCard, onCardClick, onCardLongClick)
            holder.binding.rvRowItems.adapter = holder.posterAdapter
        }
        holder.posterAdapter?.submitList(row.items)
    }

    companion object {
        private val ROW_DIFF = object : DiffUtil.ItemCallback<HomeRow>() {
            override fun areItemsTheSame(a: HomeRow, b: HomeRow) = a.id == b.id
            override fun areContentsTheSame(a: HomeRow, b: HomeRow) = a == b
        }
    }
}
