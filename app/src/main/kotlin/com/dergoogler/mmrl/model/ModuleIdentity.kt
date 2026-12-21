package com.dergoogler.mmrl.model

import java.util.Locale

/** Stable module identity helpers for ordinary module-manager matching. */
object ModuleIdentity {
    fun normalize(id: String): String = id.trim().lowercase(Locale.ROOT)

    fun canonical(id: String): String = normalize(id)

    fun matches(left: String, right: String): Boolean = canonical(left).isNotEmpty() && canonical(left) == canonical(right)

    /** Physical module directory identifiers must never be interpreted as paths. */
    fun isSafeId(id: String): Boolean =
        id.isNotEmpty() && id != "." && id != ".." && id.matches(Regex("[A-Za-z0-9._-]+"))

    fun aliasesFor(id: String): Set<String> = setOf(normalize(id))
}
