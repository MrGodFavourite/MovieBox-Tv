package com.moviebox.tv.providers

import com.moviebox.tv.core.model.HomeRow
import com.moviebox.tv.core.model.MediaCard
import com.moviebox.tv.core.model.MediaDetails
import com.moviebox.tv.core.model.ProviderKind
import com.moviebox.tv.core.model.StreamSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Unified contract implemented by every VOD media provider in MovieBox TV.
 */
interface MediaProvider {
    val kind: ProviderKind
    val id: String get() = kind.id
    val displayName: String get() = kind.displayName

    suspend fun getHomeRows(): List<HomeRow>
    suspend fun search(query: String): List<MediaCard>
    suspend fun getDetails(subjectId: String, mediaTypeHint: String = ""): MediaDetails
    suspend fun getStreams(
        details: MediaDetails,
        season: Int = 0,
        episode: Int = 0
    ): List<StreamSource>

    /** Progressive stream emission (overridden by AddonsAggregator for incremental loading). */
    fun streamFlow(
        details: MediaDetails,
        season: Int = 0,
        episode: Int = 0
    ): Flow<List<StreamSource>> = flow {
        emit(getStreams(details, season, episode))
    }
}
