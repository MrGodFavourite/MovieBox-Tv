package com.moviebox.tv.providers

import com.moviebox.tv.core.model.ProviderKind

/**
 * Single source of truth for registered VOD providers.
 * Guarantees each ProviderKind is registered at most once (fixes legacy duplicate Addons bug).
 */
class ProviderRegistry(providers: List<MediaProvider>) {
    private val byKind: LinkedHashMap<ProviderKind, MediaProvider> = LinkedHashMap()

    init {
        for (p in providers) {
            if (!byKind.containsKey(p.kind)) {
                byKind[p.kind] = p
            }
        }
    }

    fun all(): List<MediaProvider> = byKind.values.toList()

    fun enabled(enabledIds: Set<String>): List<MediaProvider> =
        byKind.values.filter { it.id in enabledIds }.ifEmpty { byKind.values.toList() }

    fun get(kind: ProviderKind): MediaProvider? = byKind[kind]

    fun getById(id: String?): MediaProvider =
        byKind[ProviderKind.fromId(id)] ?: byKind.values.first()
}
