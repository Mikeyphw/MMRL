package com.dergoogler.mmrl.model.online

import com.dergoogler.mmrl.datastore.model.Option
import com.dergoogler.mmrl.datastore.model.RepositoryMenu
import com.dergoogler.mmrl.datastore.model.RepositoryStatusFilter
import com.dergoogler.mmrl.model.state.OnlineState
import org.junit.Assert.*
import org.junit.Test

class RepositoryListingTest {
    private fun row(id: String, name: String, size: Int, installed: Boolean, update: Boolean, category: String) =
        OnlineState(installed, update, true, size.toFloat()) to OnlineModule(
            id = id, name = name, version = "1", versionCode = 1, author = "Author",
            description = "Description of $name", track = TrackJson("GIT"), versions = emptyList(),
            size = size, categories = listOf(category), license = "GPL-3.0",
        )

    private val a = row("a", "Zeta", 10, false, false, "System")
    private val b = row("b", "Alpha", 30, true, false, "Tools")
    private val c = row("c", "Beta", 20, true, true, "System")
    private val rows = listOf(a, b, c)
    private val menu = RepositoryMenu(pinInstalled = false, pinUpdatable = false)

    @Test fun everySortAndPinChangesActualRows() {
        assertEquals(listOf(b,c,a), RepositoryListing.select(rows, menu, ""))
        assertEquals(listOf(a,c,b), RepositoryListing.select(rows, menu.copy(descending = true), ""))
        assertEquals(listOf(b,c,a), RepositoryListing.select(rows, menu.copy(option = Option.UpdatedTime), ""))
        assertEquals(listOf(a,c,b), RepositoryListing.select(rows, menu.copy(option = Option.Size), ""))
        assertEquals(listOf(b,c,a), RepositoryListing.select(rows, menu.copy(option = Option.Size, descending = true), ""))
        assertEquals(listOf(c,b,a), RepositoryListing.select(rows, menu.copy(option = Option.Size, pinInstalled = true), ""))
        assertEquals(listOf(c,a,b), RepositoryListing.select(rows, menu.copy(option = Option.Size, pinUpdatable = true), ""))
    }

    @Test fun actualStatusAndFieldFiltersCombineWithoutDoubleFiltering() {
        assertEquals(listOf(b,c), RepositoryListing.select(rows, menu.copy(statusFilter = RepositoryStatusFilter.INSTALLED), ""))
        assertEquals(listOf(a), RepositoryListing.select(rows, menu.copy(statusFilter = RepositoryStatusFilter.NOT_INSTALLED), ""))
        assertEquals(listOf(c), RepositoryListing.select(rows, menu.copy(statusFilter = RepositoryStatusFilter.UPDATES), "CATEGORY:System"))
        assertTrue(RepositoryListing.select(rows, menu.copy(statusFilter = RepositoryStatusFilter.UPDATES), "category:Tools").isEmpty())
        assertEquals(listOf(c), RepositoryListing.select(rows, menu, "ID:C"))
        assertEquals(listOf(a), RepositoryListing.select(rows, menu, "desc:Zeta"))
        assertEquals(listOf(c,a), RepositoryListing.select(rows, menu, "System"))
        assertEquals(3, RepositoryListing.select(rows, menu.copy(statusFilter = RepositoryStatusFilter.UPDATES), "", applyStatusFilter = false).size)
    }

    @Test fun labelTogglesRecomputeWithoutRetainingOldLabels() {
        val (state,module) = c
        assertTrue(RepositoryLabel.CATEGORY in RepositoryListing.visibleLabels(module, state, menu))
        assertTrue(RepositoryLabel.LICENSE in RepositoryListing.visibleLabels(module, state, menu))
        val hidden = RepositoryListing.visibleLabels(module, state, menu.copy(showCategory = false, showLicense = false))
        assertEquals(listOf(RepositoryLabel.INSTALLED, RepositoryLabel.UPDATABLE), hidden)
        assertTrue(RepositoryLabel.CATEGORY in RepositoryListing.visibleLabels(module, state, menu.copy(showCategory = true)))
        assertFalse(RepositoryLabel.UPDATABLE in RepositoryListing.visibleLabels(module, state.copy(updatable = false), menu))
    }
}
