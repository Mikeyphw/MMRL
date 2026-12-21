package com.dergoogler.mmrl.model.state

import com.dergoogler.mmrl.model.local.LocalModule
import com.dergoogler.mmrl.model.online.OnlineModule

data class OnlineState(
    val installed: Boolean,
    val updatable: Boolean,
    val hasLicense: Boolean,
    val lastUpdated: Float,
) {
    @Suppress("FloatingPointLiteralPrecision")
    companion object {
        fun OnlineModule.createState(
            local: LocalModule?,
            hasUpdatableTag: Boolean,
            policy: com.dergoogler.mmrl.model.local.ModuleVersionPolicy? = null,
        ): OnlineState {
            val installed =
                local != null &&
                    com.dergoogler.mmrl.model.ModuleIdentity.matches(local.id.id, id)

            val updatable =
                local !== null &&
                    if (installed && hasUpdatableTag) {
                        versions.any { it.versionCode > local.versionCode && policy?.permits(it.versionCode) != false }
                    } else {
                        false
                    }

            return OnlineState(
                installed = installed,
                updatable = updatable,
                hasLicense = license.orEmpty().isNotBlank(),
                lastUpdated = versions.firstOrNull()?.timestamp ?: 0f,
            )
        }

        fun example() =
            OnlineState(
                installed = true,
                updatable = false,
                hasLicense = true,
                lastUpdated = 1660640580.0f,
            )
    }
}
