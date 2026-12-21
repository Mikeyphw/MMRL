package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.database.entity.online.OnlineModuleEntity

/** A representative retains the chosen source and never inherits another source's versions. */
internal fun selectCatalogRepresentatives(rows: List<OnlineModuleEntity>): List<OnlineModuleEntity> =
    rows.sortedWith(compareByDescending<OnlineModuleEntity> { it.versionCode }.thenBy { it.repoUrl })
        .distinctBy { it.id }

/** Only a complete authoritative generation may remove unobserved modules. */
internal fun mergePartialCatalog(
    previous: List<com.dergoogler.mmrl.model.online.OnlineModule>,
    observed: List<com.dergoogler.mmrl.model.online.OnlineModule>,
    complete: Boolean,
): List<com.dergoogler.mmrl.model.online.OnlineModule> {
    if (complete) return observed
    // A newly observed alias cannot evict another source whose lookup failed.
    val previousById = previous.associateBy { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) }
    val accepted = observed.filter { row ->
        val prior = previousById[com.dergoogler.mmrl.model.ModuleIdentity.canonical(row.id)]
        prior == null || prior.track.source == row.track.source
    }
    val ids = accepted.map { com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) }.toSet()
    val sources = accepted.map { it.track.source }.filter { it.isNotBlank() }.toSet()
    return accepted + previous.filter {
        com.dergoogler.mmrl.model.ModuleIdentity.canonical(it.id) !in ids &&
            (it.track.source.isBlank() || it.track.source !in sources)
    }
}
