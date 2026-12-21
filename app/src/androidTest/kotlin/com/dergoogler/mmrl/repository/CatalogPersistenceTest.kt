package com.dergoogler.mmrl.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dergoogler.mmrl.database.AppDatabase
import com.dergoogler.mmrl.database.entity.Repo
import com.dergoogler.mmrl.model.online.ModulesJson
import com.dergoogler.mmrl.model.online.ModulesJsonMetadata
import com.dergoogler.mmrl.model.online.OnlineModule
import com.dergoogler.mmrl.model.online.TrackJson
import com.dergoogler.mmrl.model.online.VersionItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CatalogPersistenceTest {
    private lateinit var db: AppDatabase
    private lateinit var repository: LocalRepository

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java,
        ).build()
        repository = LocalRepository(
            db, db.repoDao(), db.onlineDao(), db.versionDao(),
            db.localDao(), db.joinDao(), db.blacklistDao(),
        )
    }

    @After
    fun close() = db.close()

    private fun catalog(code: Int, host: String) = ModulesJson(
        name = host,
        metadata = ModulesJsonMetadata(ModulesJson.CURRENT_VERSION, code.toFloat()),
        modules = listOf(
            OnlineModule(
                id = "test.module", name = "Test", version = "$code",
                versionCode = code, author = "test", track = TrackJson("ONLINE_JSON"),
                versions = listOf(
                    VersionItem(timestamp = 1f, version = "$code", versionCode = code, zipUrl = "https://$host/module.zip"),
                ),
            ),
        ),
    )

    @Test
    fun partialRefreshRetainsUnobservedRowsAndProvenance() = runBlocking {
        val repo = Repo("https://a.example")
        val first = catalog(1, "a.example")
        val previous = first.modules.single()
        val other = previous.copy(id = "other.module")
        repository.replaceCatalog(repo, first.copy(modules = listOf(previous, other)), allowCreate = true)
        val next = catalog(2, "a.example")
        val observed = next.modules.single().let { it.copy(versions = it.versions.map { v ->
            v.copy(size = 123, sourceProvenance = "commit=exact")
        }) }
        repository.replaceCatalog(repo, next.copy(modules = listOf(observed)), complete = false)
        assertEquals(2, repository.getOnlineAllByUrl(repo.url).size)
        val refreshed = repository.getOnlineByIdAndUrl(observed.id, repo.url).versions.single()
        assertEquals(123, refreshed.size)
        assertEquals("commit=exact", refreshed.sourceProvenance)
        val conflicting = observed.copy(track = TrackJson("GIT", source = "https://github.com/other/repo"))
        repository.replaceCatalog(repo, next.copy(modules = listOf(conflicting)), complete = false)
        assertEquals("", repository.getOnlineByIdAndUrl(observed.id, repo.url).track.source)
        repository.replaceCatalog(repo, next.copy(modules = listOf(observed)), complete = true)
        assertEquals(listOf(observed.id), repository.getOnlineAllByUrl(repo.url).map { it.id })
    }

    @Test
    fun sourceOwnershipAndRollback() = runBlocking {
        val a = Repo("https://a.example")
        val b = Repo("https://b.example")
        repository.replaceCatalog(a, catalog(1, "a.example"), allowCreate = true)
        repository.replaceCatalog(b, catalog(2, "b.example"), allowCreate = true)

        val distinct = repository.getOnlineAllAsFlow(duplicates = true).first().associateBy { it.repoUrl }
        assertEquals(2, distinct.size)
        assertEquals(a.url, distinct.getValue(a.url).versions.single().repoUrl)
        assertEquals(1, distinct.getValue(a.url).versions.single().versionCode)
        assertEquals(b.url, distinct.getValue(b.url).versions.single().repoUrl)
        assertEquals(b.url, repository.getOnlineAllAsFlow().first().single().repoUrl)

        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_catalog BEFORE INSERT ON onlineModules " +
                "WHEN NEW.versionCode = 3 BEGIN SELECT RAISE(ABORT, 'test rollback'); END",
        )
        val failed = runCatching { repository.replaceCatalog(a, catalog(3, "a.example")) }
        assertTrue(failed.isFailure)
        assertEquals(1, repository.getOnlineByIdAndUrl("test.module", a.url).versions.single().versionCode)
        assertEquals(1f, repository.getRepoByUrl(a.url).metadata.timestamp, 0f)

        repository.removeCatalog(a)
        assertTrue(runCatching { repository.replaceCatalog(a, catalog(4, "a.example")) }.isFailure)
        assertEquals(listOf(b.url), repository.getRepoAll().map { it.url })
    }

    @Test
    fun browserObservesDisabledCatalogAndExactVersionEvidence() = runBlocking {
        val a = Repo("https://a.example")
        val b = Repo("https://b.example")
        repository.replaceCatalog(a, catalog(2, "a.example"), allowCreate = true)
        repository.replaceCatalog(b, catalog(3, "b.example"), allowCreate = true)
        repository.insertRepo(repository.getRepoByUrl(b.url).copy(enable = false))
        val evidence = repository.browserCatalogAsFlow().first()
        assertEquals(2, evidence.size)
        assertTrue(evidence.single { it.repo.url == a.url }.enabled)
        val disabled = evidence.single { it.repo.url == b.url }
        assertTrue(!disabled.enabled)
        assertEquals(b.url, disabled.modules.single().versions.single().repoUrl)
        assertEquals(3, disabled.modules.single().versions.single().versionCode)
        assertEquals(1, repository.getOnlineAllAsFlow(duplicates = true).first().size)
    }
}
