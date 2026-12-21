package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.database.entity.online.OnlineModuleEntity

/** A representative retains the chosen source and never inherits another source's versions. */
internal fun selectCatalogRepresentatives(rows: List<OnlineModuleEntity>): List<OnlineModuleEntity> =
    rows.sortedWith(compareByDescending<OnlineModuleEntity> { it.versionCode }.thenBy { it.repoUrl })
        .distinctBy { it.id }
