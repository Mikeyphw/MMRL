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
}
