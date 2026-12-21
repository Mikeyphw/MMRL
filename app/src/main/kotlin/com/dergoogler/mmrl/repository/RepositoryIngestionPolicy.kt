package com.dergoogler.mmrl.repository

import com.dergoogler.mmrl.model.ModuleIdentity
import com.dergoogler.mmrl.model.online.ModulesJson
import com.dergoogler.mmrl.network.NetworkPolicy

internal object RepositoryIngestionPolicy {
    fun validateModulesJson(value: ModulesJson): ModulesJson {
        require(value.metadata.version == ModulesJson.CURRENT_VERSION) {
            "Unsupported repository format version: ${value.metadata.version}"
        }
        require(value.modules.size <= NetworkPolicy.MAX_REPOSITORY_MODULES) {
            "Repository contains ${value.modules.size} modules; maximum is ${NetworkPolicy.MAX_REPOSITORY_MODULES}"
        }
        require(value.modules.none { !ModuleIdentity.isSafeId(it.id) }) {
            "Repository contains a module with a blank or invalid id"
        }
        val duplicate =
            value.modules
                .groupBy { ModuleIdentity.canonical(it.id) }
                .entries
                .firstOrNull { it.value.size > 1 }
        require(duplicate == null) {
            "Repository contains duplicate module id aliases: ${duplicate?.key}"
        }
        for (module in value.modules) {
            require(module.versions.map { it.versionCode }.distinct().size == module.versions.size) {
                "Repository contains duplicate version codes for ${module.id}"
            }
            require(module.versions.all { NetworkPolicy.isHttpsUrl(it.zipUrl) }) {
                "Repository contains an invalid or insecure download URL for ${module.id}"
            }
        }
        return value
    }
}
