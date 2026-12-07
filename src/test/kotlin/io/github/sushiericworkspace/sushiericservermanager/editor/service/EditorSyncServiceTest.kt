package io.github.sushiericworkspace.sushiericservermanager.editor.service

import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.mutable.MutableItemBaseData
import io.github.sushiericworkspace.sushiericdatamodel.data.shop.model.mutable.MutableShopProductData
import io.github.sushiericworkspace.sushiericdatamodel.database.host.HostDirectoryScope
import io.github.sushiericworkspace.sushiericservermanager.communication.SshManager
import io.github.sushiericworkspace.sushiericservermanager.communication.management.ServerManagementClient
import io.github.sushiericworkspace.sushiericservermanager.config.DatabaseHistoryHost
import io.github.sushiericworkspace.sushiericservermanager.config.ServerProfile
import io.github.sushiericworkspace.sushiericservermanager.editor.shop.SelectedShopTransport
import io.github.sushiericworkspace.sushiericservermanager.editor.shop.ShopEditorStore
import io.github.sushiericworkspace.sushiericservermanager.editor.shop.ShopSaveSession
import io.github.sushiericworkspace.sushiericservermanager.editor.store.EditorDataDescriptor
import io.github.sushiericworkspace.sushiericservermanager.editor.store.EditorDataDescriptors
import io.github.sushiericworkspace.sushiericservermanager.editor.store.EditorDataStore
import io.github.sushiericworkspace.sushiericservermanager.editor.store.InMemoryEditorDataStore
import io.github.sushiericworkspace.sushiericservermanager.editor.store.LocalEditorDataStore
import io.github.sushiericworkspace.sushiericservermanager.editor.store.RemoteEditorDataStore
import io.github.sushiericworkspace.sushiericservermanager.editor.store.StoreErrorCode
import io.github.sushiericworkspace.sushiericservermanager.editor.store.StoreResult
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EditorSyncServiceTest {
    @Test
    fun `全同期用取得は対象カテゴリだけを読み込む`() {
        val store = InMemoryEditorDataStore()
        store.save(EditorDataDescriptors.item, "one", MutableItemBaseData(id = "one"))
        store.save(EditorDataDescriptors.item, "two", MutableItemBaseData(id = "two"))
        val service = EditorDataService(store)

        val result = EditorSyncService(service.items).fetchAll()

        assertEquals(
            setOf("one", "two"),
            assertIs<StoreResult.Success<EditorSyncSnapshot<MutableItemBaseData>>>(result).value.data.keys
        )
    }

    @Test
    fun `全同期用取得はディレクトリ付き完全IDを維持する`() {
        val store = InMemoryEditorDataStore()
        val id = "combat.sword.test_sword"
        store.save(EditorDataDescriptors.item, id, MutableItemBaseData(id = id))

        val result = EditorSyncService(EditorDataService(store).items).fetchAll()

        assertEquals(
            setOf(id),
            assertIs<StoreResult.Success<EditorSyncSnapshot<MutableItemBaseData>>>(result).value.data.keys
        )
    }

    @Test
    fun `全同期用取得は一覧確定時と各データ取得後に進捗を通知する`() {
        val store = InMemoryEditorDataStore()
        store.save(EditorDataDescriptors.item, "one", MutableItemBaseData(id = "one"))
        store.save(EditorDataDescriptors.item, "two", MutableItemBaseData(id = "two"))
        val progress = mutableListOf<Triple<Int, Int, String?>>()

        val result = EditorSyncService(EditorDataService(store).items).fetchAll { completed, total, id ->
            progress += Triple(completed, total, id)
        }

        assertIs<StoreResult.Success<EditorSyncSnapshot<MutableItemBaseData>>>(result)
        assertEquals(listOf(Triple(0, 2, null), Triple(1, 2, "one"), Triple(2, 2, "two")), progress)
    }

    @Test
    fun `通常ローカルストアの商品全取得は一覧とディレクトリを維持しmanifest空で完了する`(@TempDir tempDir: Path) {
        val store = LocalEditorDataStore(tempDir.toFile())
        assertIs<StoreResult.Success<Unit>>(store.ensureDirectories())
        val item = EditorDataDescriptors.item.createDefault("apple")
        assertIs<StoreResult.Success<Unit>>(store.save(EditorDataDescriptors.item, item.id, item))
        val product = EditorDataDescriptors.shop.createDefault("fixture.apple").apply {
            itemInternalId = item.internalId
            purchasePrice = 10
        }
        assertIs<StoreResult.Success<Unit>>(store.save(EditorDataDescriptors.shop, product.id, product))

        val service = EditorDataService(store, tempDir.resolve("autosave").toFile(),
            tempDir.resolve("documents").toFile(), tempDir.resolve("local").toFile())
        try {
            val snapshot = assertIs<StoreResult.Success<EditorSyncSnapshot<MutableShopProductData>>>(
                EditorSyncService(service.shops).fetchAll()).value
            assertEquals(listOf("fixture"), snapshot.directories)
            assertEquals(setOf("fixture.apple"), snapshot.data.keys)
            assertTrue(snapshot.directoryManifests.isEmpty())
        } finally { service.closeIo() }
    }

    @Test
    fun `通常SSHのdatabaseHistory未設定接続でもreadDirectoryManifestsは失敗しない`(@TempDir tempDir: Path) {
        val ssh = Mockito.mock(SshManager::class.java)
        val management = Mockito.mock(ServerManagementClient::class.java)
        Mockito.`when`(ssh.currentProfile).thenReturn(ServerProfile(name = "plain-ssh", host = "example.invalid",
            port = 22, user = "tester", path = "/srv/mc", key = "", databaseHistory = null))
        Mockito.`when`(ssh.isSftpActive).thenReturn(true)
        Mockito.`when`(management.isConnected).thenReturn(false)
        val store = RemoteEditorDataStore(ssh, ShopEditorStore(
            ShopSaveSession(SelectedShopTransport(ssh, management), tempDir.resolve("pending.json"))))

        val result = assertIs<StoreResult.Success<List<HostDirectoryScope>>>(
            store.readDirectoryManifests(EditorDataDescriptors.shop, listOf("fixture")))
        assertTrue(result.value.isEmpty())
    }

    @Test
    fun `通常SSHのSFTP非アクティブ時はreadDirectoryManifestsが未捕捉例外を出さずFailureを返す`() {
        val ssh = Mockito.mock(SshManager::class.java)
        Mockito.`when`(ssh.currentProfile).thenReturn(ServerProfile(name = "pg-ssh", host = "example.invalid",
            port = 22, user = "tester", path = "/srv/mc", key = "",
            databaseHistory = Mockito.mock(DatabaseHistoryHost::class.java)))
        Mockito.`when`(ssh.isSftpActive).thenReturn(false)
        Mockito.`when`(ssh.sshClient).thenReturn(null)
        val store = RemoteEditorDataStore(ssh)

        val failure = assertIs<StoreResult.Failure>(
            store.readDirectoryManifests(EditorDataDescriptors.shop, listOf("fixture")))
        assertEquals(StoreErrorCode.STORE_UNAVAILABLE, failure.error.code)
    }

    @Test
    fun `作業コピーのLocalWorkingDataStoreはreadDirectoryManifestsを接続元へ透過しない`(@TempDir tempDir: Path) {
        var sourceCalls = 0
        val delegate = InMemoryEditorDataStore()
        val source = object : EditorDataStore by delegate {
            override fun <T : io.github.sushiericworkspace.sushiericdatamodel.data.core.ManagedData<T, *>> readDirectoryManifests(
                descriptor: EditorDataDescriptor<T>,
                directories: List<String>
            ): StoreResult<List<HostDirectoryScope>> {
                sourceCalls++
                return StoreResult.Success(listOf(HostDirectoryScope("fixture", "a".repeat(64))))
            }
        }
        val service = EditorDataService(source, tempDir.resolve("autosave").toFile(),
            tempDir.resolve("documents").toFile(), tempDir.resolve("local").toFile())
        try {
            val result = assertIs<StoreResult.Success<List<HostDirectoryScope>>>(
                service.store.readDirectoryManifests(EditorDataDescriptors.shop, listOf("fixture")))
            assertTrue(result.value.isEmpty())
            assertEquals(0, sourceCalls)
        } finally { service.closeIo() }
    }
}
