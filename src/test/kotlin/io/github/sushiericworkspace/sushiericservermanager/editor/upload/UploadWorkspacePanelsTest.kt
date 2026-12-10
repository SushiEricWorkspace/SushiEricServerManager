package io.github.sushiericworkspace.sushiericservermanager.editor.upload

import io.github.sushiericworkspace.sushiericdatamodel.data.core.ManagedData
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.mutable.MutableItemBaseData
import io.github.sushiericworkspace.sushiericdatamodel.data.shop.model.mutable.MutableShopProductData
import io.github.sushiericworkspace.sushiericservermanager.app.*
import io.github.sushiericworkspace.sushiericservermanager.app.workspace.*
import io.github.sushiericworkspace.sushiericservermanager.config.WorkspaceFeature
import io.github.sushiericworkspace.sushiericservermanager.editor.controller.MainController
import io.github.sushiericworkspace.sushiericservermanager.editor.service.*
import io.github.sushiericworkspace.sushiericservermanager.editor.session.*
import io.github.sushiericworkspace.sushiericservermanager.editor.store.*
import io.github.sushiericworkspace.sushiericservermanager.editor.view.*
import io.github.sushiericworkspace.sushiericservermanager.update.ManagerCompatibility
import io.github.sushiericworkspace.sushiericservermanager.ui.shortcut.ShortcutManager
import javafx.animation.*
import javafx.application.Platform
import javafx.collections.FXCollections
import javafx.event.Event
import javafx.fxml.FXMLLoader
import javafx.scene.Scene
import javafx.scene.control.*
import javafx.scene.input.*
import javafx.scene.layout.VBox
import javafx.stage.Stage
import javafx.stage.Window
import javafx.util.Duration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.io.File
import java.util.concurrent.*
import kotlin.test.*

class UploadWorkspacePanelsTest {
    @TempDir lateinit var directory: File

    @Test fun `接続先の商品行に開くとID変更があり編集用一覧を必要としない`() = fixture { f ->
        fx {
            assertFalse(f.stage.scene.root.lookupAll(".titled-pane").filterIsInstance<TitledPane>()
                .single { it.text == "別の宛先へコピー（送信予約）" }.isExpanded)
            val server = tree(f, false)
            val row = nodes(server.root).single { it.value.key.category == "items" && it.value.key.id == "one" && !it.value.directory }
            server.scrollTo(server.getRow(row)); f.stage.scene.root.applyCss(); f.stage.scene.root.layout()
            val cell = server.lookupAll(".tree-cell").filterIsInstance<TreeCell<*>>().single { it.treeItem === row }
            val menu = assertNotNull(cell.contextMenu)
            assertEquals(listOf("開く", "IDを変更"), menu.items.map { it.text })
            menu.items.first().fire()
        }
        await { fx { f.hasView() && !f.view.sourceSwitchBusy && f.view.inputFocused() != null && f.view.field.text == "server" } }
        fx { assertEquals("server", f.view.field.text); assertFalse(f.main.sidebarContainer.isVisible) }
        fx {
            f.renameTo = "renamed"
            val row = tree(f, false).lookupAll(".tree-cell").filterIsInstance<TreeCell<*>>()
                .single { (it.item as? UploadWorkspacePanels.Entry)?.key?.let { key -> key.category == "items" && key.id == "one" } == true }
            row.contextMenu.items.last().fire()
        }
        await { fx { "renamed" in f.view.openDocumentIds(f.service.documentSource, "items") } }
        fx { assertFalse(f.main.sidebarContainer.isVisible) }
        assertIs<StoreResult.Success<MutableItemBaseData>>(f.remote.files.load(f.service.items.descriptor, "one"))
        assertIs<StoreResult.Failure>(f.remote.files.load(f.service.items.descriptor, "renamed"))
        assertEquals(0, f.remote.writes)
    }

    @Test fun `保存済みの作業コピーは変更マークが消えてもサーバー未反映と表示する`() = fixture { f ->
        open(f, f.service.documentSource, "one")
        fx { edit(f.view.field, "31") }
        val saved = CompletableFuture<EditorView.SaveOutcome>()
        fx { f.view.onSave("one") { saved.complete(it) } }
        assertEquals(EditorView.SaveOutcome.SAVED, saved.get(15, TimeUnit.SECONDS))
        fx {
            val labels = f.main.idTabContainer.lookupAll(".label").filterIsInstance<Label>().map { it.text }
            assertTrue(labels.any { it.contains("このPCに保存済み・サーバー未反映") }, labels.toString())
        }
        assertEquals(0, f.remote.writes)
        assertTrue(readPlan(f).groups.isEmpty())
    }

    @Test fun `商品価格31が保存済みで基準22に未反映と表示し商品行からID変更を保留する`() = fixture { f ->
        val item = assertIs<StoreResult.Success<MutableItemBaseData>>(f.remote.files.load(f.service.items.descriptor, "one")).value
        val product = MutableShopProductData("fixture.apple", item.internalId, 22L)
        assertIs<StoreResult.Success<*>>(f.remote.files.save(f.service.shops.descriptor, product.id, product))
        val opened = CompletableFuture<Boolean>()
        fx { EditorWindowManager.openDocument(f.service.shops.documentKey(product.id)) { opened.complete(it) } }
        assertTrue(opened.get(15, TimeUnit.SECONDS), fx { f.main.shortcutRoot.lookupAll(".label").filterIsInstance<Label>().map { it.text }.toString() })
        fx { edit(f.shop.field, "31") }
        val saved = CompletableFuture<EditorView.SaveOutcome>()
        fx { f.shop.onSave(product.id) { saved.complete(it) } }
        assertEquals(EditorView.SaveOutcome.SAVED, saved.get(15, TimeUnit.SECONDS))
        fx {
            val text = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
            assertTrue(text.contains("fixture.apple")); assertTrue(text.contains("このPCに保存済み・サーバー未反映"))
            assertTrue(text.contains("このPC保存値: 購入価格 31"), text)
            assertTrue(text.contains("反映基準: 購入価格 22"), text)
        }
        assertEquals(0, f.remote.writes); assertTrue(readPlan(f).groups.isEmpty())
        fx {
            val server = tree(f, false)
            nodes(server.root).single { it.value.key.category == "shops" && it.value.directory && it.value.key.id == "fixture" }.isExpanded = true
            val row = nodes(server.root).single { it.value.key.category == "shops" && !it.value.directory && it.value.key.id == product.id }
            server.scrollTo(server.getRow(row)); f.stage.scene.root.applyCss(); f.stage.scene.root.layout()
            val cell = server.lookupAll(".tree-cell").filterIsInstance<TreeCell<*>>().single { it.treeItem === row }
            f.renameTo = "pear"
            cell.contextMenu.items.last().fire()
        }
        await { fx { "fixture.pear" in f.shop.openDocumentIds(f.service.documentSource, "shops") } }
        assertEquals(0, f.remote.writes)
        assertIs<StoreResult.Failure>(f.remote.files.load(f.service.shops.descriptor, "fixture.pear"))
        assertTrue(readPlan(f).groups.isEmpty())
    }

    @Test fun `右ペインの常設ボタンから全取得すると案内が切り替わり画面内ボタンだけで保存と反映まで完了できる`() = fixture { f ->
        fx {
            val guide = assertNotNull(f.stage.scene.root.lookup("#upload-server-guide") as? Label)
            assertEquals("編集を始める前に『サーバーからすべて取得』で最新の商品一覧と反映基準を取得してください", guide.text)
            val syncButton = assertNotNull(f.stage.scene.root.lookup("#upload-sync-all-shops") as? Button)
            assertFalse(syncButton.isDisabled)
            syncButton.fire()
        }
        await {
            fx {
                (f.stage.scene.root.lookup("#upload-server-guide") as? Label)?.text == "開く・ID変更は商品行から"
            }
        }
        idle(f)
        val opened = CompletableFuture<Boolean>()
        fx { EditorWindowManager.openDocument(f.service.shops.documentKey("fixture.apple")) { opened.complete(it) } }
        assertTrue(opened.get(15, TimeUnit.SECONDS))
        fx {
            val syncBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-sync-all") as? Button)
            val saveBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-save") as? Button)
            val uploadBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-upload") as? Button)
            assertTrue(syncBtn.isVisible && saveBtn.isVisible && uploadBtn.isVisible)
            assertTrue(saveBtn.isDisabled)
            assertNotNull(installedTooltip(saveBtn.parent)?.text?.takeIf { it.isNotBlank() })
            edit(f.shop.field, "45")
            assertFalse(saveBtn.isDisabled)
            saveBtn.fire()
        }
        await {
            fx {
                val text = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
                !f.shop.sourceSwitchBusy && text.contains("このPCに保存済み・サーバー未反映") && text.contains("購入価格 45")
            }
        }
        assertEquals(0, f.remote.writes)
        open(f, f.service.documentSource, "one")
        fx {
            val saveBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-save") as? Button)
            val uploadBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-upload") as? Button)
            assertTrue(saveBtn.isVisible && uploadBtn.isVisible)
            edit(f.view.field, "updated-by-button")
            assertFalse(saveBtn.isDisabled)
            saveBtn.fire()
        }
        await {
            fx {
                val text = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
                !f.view.sourceSwitchBusy && text.contains("このPCに保存済み・サーバー未反映")
            }
        }
        assertEquals(0, f.remote.writes)
        fx {
            val uploadBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-upload") as? Button)
            assertFalse(uploadBtn.isDisabled)
            uploadBtn.fire()
        }
        await { f.remote.writes == 1 }; idle(f)
        await { fx { !f.view.sourceSwitchBusy } }
        fx {
            assertTrue((f.main.idTabContainer.lookup("#editor-document-status") as Label).text.contains("｜反映済み"))
        }
        assertEquals("updated-by-button", assertIs<StoreResult.Success<MutableItemBaseData>>(f.remote.files.load(f.service.items.descriptor, "one")).value.display.displayName)
    }

    @Test fun `画面内主操作ボタンはメニュー項目と同じ活性凍結条件に従い独立データでは接続先ボタンを隠す`() = fixture { f ->
        open(f, EditorDocumentSource.Local, "one")
        fx {
            val syncBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-sync-all") as? Button)
            val saveBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-save") as? Button)
            val uploadBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-upload") as? Button)
            assertFalse(syncBtn.isVisible); assertFalse(syncBtn.isManaged)
            assertFalse(syncBtn.parent.isVisible); assertFalse(syncBtn.parent.isManaged)
            assertFalse(uploadBtn.isVisible); assertFalse(uploadBtn.isManaged)
            assertFalse(uploadBtn.parent.isVisible); assertFalse(uploadBtn.parent.isManaged)
            assertTrue(saveBtn.isVisible); assertTrue(saveBtn.isManaged)
        }
        open(f, f.service.documentSource, "one")
        val key = f.service.items.documentKey("one")
        val saveItemField = EditorView::class.java.getDeclaredField("saveMenuItem").apply { isAccessible = true }
        val uploadItemField = EditorView::class.java.getDeclaredField("savedUploadMenuItem").apply { isAccessible = true }
        val syncAllItemField = EditorView::class.java.getDeclaredField("syncAllMenuItem").apply { isAccessible = true }
        fx {
            edit(f.view.field, "changed")
            val syncBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-sync-all") as? Button)
            val saveBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-save") as? Button)
            val uploadBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-upload") as? Button)
            val saveItem = assertNotNull(saveItemField.get(f.view) as? MenuItem)
            val uploadItem = assertNotNull(uploadItemField.get(f.view) as? MenuItem)
            val syncAllItem = assertNotNull(syncAllItemField.get(f.view) as? MenuItem)

            fun assertMatchesMenu() {
                assertEquals(saveItem.isDisable, saveBtn.isDisable)
                assertEquals(uploadItem.isDisable, uploadBtn.isDisable)
                assertEquals(syncAllItem.isDisable, syncBtn.isDisable)
            }

            assertTrue(syncBtn.isVisible && uploadBtn.isVisible)
            assertFalse(saveBtn.isDisable); assertFalse(uploadBtn.isDisable); assertFalse(syncBtn.isDisable)
            assertMatchesMenu()

            f.service.uploadingDocuments.add(key)
            try {
                assertTrue(saveBtn.isDisable); assertTrue(uploadBtn.isDisable); assertTrue(syncBtn.isDisable)
                assertNotNull(installedTooltip(saveBtn.parent)?.text); assertNotNull(installedTooltip(uploadBtn.parent)?.text); assertNotNull(installedTooltip(syncBtn.parent)?.text)
                assertMatchesMenu()
            } finally { f.service.uploadingDocuments.remove(key) }

            assertFalse(saveBtn.isDisable); assertFalse(uploadBtn.isDisable); assertFalse(syncBtn.isDisable)
            assertMatchesMenu()

            f.service.unresolvedUploadDocuments.add(key)
            try {
                assertTrue(saveBtn.isDisable); assertTrue(uploadBtn.isDisable); assertTrue(syncBtn.isDisable)
                assertNotNull(installedTooltip(saveBtn.parent)?.text); assertNotNull(installedTooltip(uploadBtn.parent)?.text); assertNotNull(installedTooltip(syncBtn.parent)?.text)
                assertMatchesMenu()
            } finally { f.service.unresolvedUploadDocuments.remove(key) }

            assertFalse(saveBtn.isDisable); assertFalse(uploadBtn.isDisable); assertFalse(syncBtn.isDisable)
            assertMatchesMenu()
        }
    }

    @Test fun `shops以外のカテゴリではdirectoryManifests未取得でも通常案内を表示しオフラインモードでは接続先ボタンを隠す`() = fixture { f ->
        open(f, f.service.documentSource, "one")
        fx {
            val status = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
            assertFalse(status.contains("反映基準が未取得"), "itemsで反映基準未取得と誤表示しない: $status")
            assertFalse(status.contains("商品一覧"), "itemsで商品一覧と誤表示しない: $status")
            assertTrue(status.contains("サーバーから取得"), "反映済みの通常案内を表示する: $status")
        }
        val offlineService = f.service.localService
        val offlineStage = fx {
            val loader = FXMLLoader(javaClass.getResource(AppScreen.BASE.fxml!!))
            val root = loader.load<javafx.scene.Parent>()
            val main = loader.getController<MainController>()
            val s = Stage().apply { scene = Scene(root, 1000.0, 700.0); show() }
            val editor = View(main, offlineService)
            editor.setupActions(main.actionButtonContainer)
            editor.start()
            Triple(s, main, editor)
        }
        try {
            await { fx { !offlineStage.second.loadingRunning } }
            fx {
                val syncBtn = assertNotNull(offlineStage.second.actionButtonContainer.lookup("#editor-action-sync-all") as? Button)
                val saveBtn = assertNotNull(offlineStage.second.actionButtonContainer.lookup("#editor-action-save") as? Button)
                val uploadBtn = assertNotNull(offlineStage.second.actionButtonContainer.lookup("#editor-action-upload") as? Button)
                assertFalse(syncBtn.parent.isVisible); assertFalse(syncBtn.parent.isManaged)
                assertFalse(uploadBtn.parent.isVisible); assertFalse(uploadBtn.parent.isManaged)
                assertTrue(saveBtn.parent.isVisible); assertTrue(saveBtn.parent.isManaged)
                assertTrue(saveBtn.isDisabled)
                assertNotNull(installedTooltip(saveBtn.parent)?.text?.takeIf { it.isNotBlank() })
            }
        } finally {
            val closed = CompletableFuture<Boolean>()
            fx { offlineStage.third.onClose { closed.complete(it) } }
            assertTrue(closed.get(15, TimeUnit.SECONDS))
            fx { offlineStage.first.close() }
        }
    }

    @Test fun `保留中の構造操作とupdateUploadState経由のUNKNOWN遷移で画面内ボタンと右ペインボタンが無効化されラッパーにツールチップが付く`() = fixture { f ->
        val opened = CompletableFuture<Boolean>()
        fx { EditorWindowManager.openDocument(f.service.shops.documentKey("fixture.apple")) { opened.complete(it) } }
        assertTrue(opened.get(15, TimeUnit.SECONDS))
        fx {
            val server = tree(f, false)
            nodes(server.root).single { it.value.key.category == "shops" && it.value.directory && it.value.key.id == "fixture" }.isExpanded = true
            val row = nodes(server.root).single { it.value.key.category == "shops" && !it.value.directory && it.value.key.id == "fixture.apple" }
            server.scrollTo(server.getRow(row)); f.stage.scene.root.applyCss(); f.stage.scene.root.layout()
            val cell = server.lookupAll(".tree-cell").filterIsInstance<TreeCell<*>>().single { it.treeItem === row }
            f.renameTo = "orange"
            cell.contextMenu.items.last().fire()
        }
        await { fx { "fixture.orange" in f.shop.openDocumentIds(f.service.documentSource, "shops") } }
        val syncAllItemField = EditorView::class.java.getDeclaredField("syncAllMenuItem").apply { isAccessible = true }
        fx {
            val syncBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-sync-all") as? Button)
            val rightSyncBtn = assertNotNull(f.stage.scene.root.lookup("#upload-sync-all-shops") as? Button)
            val syncAllItem = assertNotNull(syncAllItemField.get(f.shop) as? MenuItem)
            assertTrue(syncBtn.isDisable, "保留構造操作ありでは上部全取得ボタンを無効化する")
            assertEquals(syncAllItem.isDisable, syncBtn.isDisable)
            assertTrue(rightSyncBtn.isDisable, "保留構造操作ありでは右ペイン全取得ボタンも無効化する")
            assertNotNull(installedTooltip(syncBtn.parent)?.text?.takeIf { it.isNotBlank() })
            assertNotNull(installedTooltip(rightSyncBtn.parent)?.text?.takeIf { it.isNotBlank() })
        }
        val key = f.service.shops.documentKey("fixture.orange")
        val targetSource = f.service.documentSource as EditorDocumentSource.Server
        fun operation(state: SavedUploadState) = SavedUploadOperation(
            id = "op-375",
            target = targetSource,
            inputs = listOf(SavedUploadDocument(key, 1L, null, false, emptyMap())),
            targetRevisions = listOf(SavedUploadTargetVersion(key, 1L)),
            steps = listOf(SavedUploadStep(key, null, null, state = state))
        )
        fx {
            val saveBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-save") as? Button)
            val uploadBtn = assertNotNull(f.main.actionButtonContainer.lookup("#editor-action-upload") as? Button)
            val rightSyncBtn = assertNotNull(f.stage.scene.root.lookup("#upload-sync-all-shops") as? Button)

            f.service.updateUploadState(LocalDocumentSnapshot(f.service.documentSource, uploads = listOf(operation(SavedUploadState.WRITING))))
            assertTrue(saveBtn.isDisable && uploadBtn.isDisable && rightSyncBtn.isDisable)
            assertNotNull(installedTooltip(saveBtn.parent)?.text?.takeIf { it.isNotBlank() })
            assertNotNull(installedTooltip(uploadBtn.parent)?.text?.takeIf { it.isNotBlank() })

            f.service.updateUploadState(LocalDocumentSnapshot(f.service.documentSource, uploads = listOf(operation(SavedUploadState.UNKNOWN))))
            assertTrue(saveBtn.isDisable && uploadBtn.isDisable && rightSyncBtn.isDisable)
            assertNotNull(installedTooltip(saveBtn.parent)?.text?.takeIf { it.isNotBlank() })
            assertNotNull(installedTooltip(uploadBtn.parent)?.text?.takeIf { it.isNotBlank() })

            f.service.updateUploadState(LocalDocumentSnapshot(f.service.documentSource, uploads = listOf(operation(SavedUploadState.CONFIRMED))))
            assertFalse(uploadBtn.isDisable)
        }
    }

    @Test fun `独立データ表示中からの右ペイン全取得は接続先へ切り替えて実行し文書オープン競合時は割り込まない`() = fixture { f ->
        val localProduct = MutableShopProductData("fixture.localonly", assertIs<StoreResult.Success<MutableItemBaseData>>(
            f.remote.files.load(f.service.items.descriptor, "one")).value.internalId, 10L)
        assertIs<StoreResult.Success<*>>(f.service.localService.shops.saveLocalDocument(localProduct.id, localProduct, emptyMap()))
        val openedLocal = CompletableFuture<Boolean>()
        fx { EditorWindowManager.openDocument(f.service.localService.shops.documentKey(localProduct.id)) { openedLocal.complete(it) } }
        assertTrue(openedLocal.get(15, TimeUnit.SECONDS))
        fx {
            val syncButton = assertNotNull(f.stage.scene.root.lookup("#upload-sync-all-shops") as? Button)
            syncButton.fire()
        }
        await {
            fx {
                (f.stage.scene.root.lookup("#upload-server-guide") as? Label)?.text == "開く・ID変更は商品行から"
            }
        }
        idle(f)
        val pendingField = EditorView::class.java.getDeclaredField("pendingRemoteSyncAll").apply { isAccessible = true }
        val openLocalAgain = CompletableFuture<Boolean>()
        fx {
            pendingField.setBoolean(f.shop, true)
            EditorWindowManager.openDocument(f.service.localService.shops.documentKey(localProduct.id)) { openLocalAgain.complete(it) }
        }
        assertTrue(openLocalAgain.get(15, TimeUnit.SECONDS))
        fx {
            assertFalse(pendingField.getBoolean(f.shop), "openDocument実行後は保留中の全取得が解除される")
            val dataServiceField = EditorView::class.java.getDeclaredField("dataService").apply { isAccessible = true }
            assertSame(f.service.localService, dataServiceField.get(f.shop))
        }
    }

    private fun installedTooltip(node: javafx.scene.Node?): Tooltip? =
        node?.properties?.get("javafx.scene.control.Tooltip") as? Tooltip

    @Test fun `空や破損した商品YAMLでもrefreshDocumentStatusが例外を出さず凍結設定まで完了する`() = fixture { f ->
        val key = f.service.shops.documentKey("fixture.apple")
        val opened = CompletableFuture<Boolean>()
        fx { EditorWindowManager.openDocument(key) { opened.complete(it) } }
        assertTrue(opened.get(15, TimeUnit.SECONDS))
        val statesField = EditorView::class.java.getDeclaredField("localDocumentStates").apply { isAccessible = true }
        val refreshUploadUi = EditorView::class.java.getDeclaredMethod("refreshUploadUi").apply { isAccessible = true }
        for (broken in listOf("", "# comment only", "- list\n- item", "purchase-price: [broken")) {
            fx {
                @Suppress("UNCHECKED_CAST")
                val states = statesField.get(f.shop) as MutableMap<EditorDocumentKey, LocalDocumentRecord>
                val current = assertNotNull(states[key])
                states[key] = current.copy(saved = broken, baseline = broken, baselineKnown = true)
                f.service.uploadingDocuments.add(key)
                try {
                    refreshUploadUi.invoke(f.shop)
                    val text = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
                    assertTrue(text.contains("価格を読めません"), "broken=$broken text=$text")
                    assertTrue(f.main.documentFrozen, "documentFrozenが設定されること: broken=$broken")
                } finally {
                    f.service.uploadingDocuments.remove(key)
                }
            }
        }
    }

    @Test fun `読込中や読込失敗およびrecord不在では保存済み未反映と未保存の矛盾表示を出さない`() = fixture { f ->
        open(f, f.service.documentSource, "one")
        val key = f.service.items.documentKey("one")
        val statesField = EditorView::class.java.getDeclaredField("localDocumentStates").apply { isAccessible = true }
        val validationField = EditorView::class.java.getDeclaredField("sidebarValidation").apply { isAccessible = true }
        val refreshStatus = EditorView::class.java.getDeclaredMethod("refreshDocumentStatus").apply { isAccessible = true }
        fx {
            @Suppress("UNCHECKED_CAST")
            val states = statesField.get(f.view) as MutableMap<EditorDocumentKey, LocalDocumentRecord>
            @Suppress("UNCHECKED_CAST")
            val validation = validationField.get(f.view) as MutableMap<String, SidebarValidationStatus>
            states.remove(key)

            validation["one"] = SidebarValidationStatus.CHECKING
            f.main.showLoading("読込テスト")
            refreshStatus.invoke(f.view)
            val loadingText = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
            assertTrue(loadingText.contains("読込中"), loadingText)
            assertFalse(loadingText.contains("このPCに保存済み・サーバー未反映"), loadingText)

            f.main.finishLoading()
            validation["one"] = SidebarValidationStatus.FAILED
            refreshStatus.invoke(f.view)
            val failedText = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
            assertTrue(failedText.contains("読込失敗"), failedText)
            assertFalse(failedText.contains("このPCに保存済み・サーバー未反映"), failedText)

            validation.remove("one")
            refreshStatus.invoke(f.view)
            val emptyText = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
            assertFalse(emptyText.contains("このPCに保存済み・サーバー未反映"), emptyText)
        }
    }

    @Test fun `反映中と結果不明の文書ではツリー行のIDを変更が無効になる`() = fixture { f ->
        val key = f.service.items.documentKey("one")
        fx {
            val server = tree(f, false)
            val row = nodes(server.root).single { it.value.key == key && !it.value.directory }
            server.scrollTo(server.getRow(row)); f.stage.scene.root.applyCss(); f.stage.scene.root.layout()
            val cell = server.lookupAll(".tree-cell").filterIsInstance<TreeCell<*>>().single { it.treeItem === row }
            val menu = assertNotNull(cell.contextMenu)
            val renameItem = menu.items.single { it.text == "IDを変更" }

            fun triggerShowing() { menu.onShowing.handle(javafx.stage.WindowEvent(f.stage, javafx.stage.WindowEvent.WINDOW_SHOWING)) }

            triggerShowing()
            assertFalse(renameItem.isDisable)

            f.service.uploadingDocuments.add(key)
            try {
                triggerShowing()
                assertTrue(renameItem.isDisable)
            } finally { f.service.uploadingDocuments.remove(key) }

            triggerShowing()
            assertFalse(renameItem.isDisable)

            f.service.unresolvedUploadDocuments.add(key)
            try {
                triggerShowing()
                assertTrue(renameItem.isDisable)
            } finally { f.service.unresolvedUploadDocuments.remove(key) }

            triggerShowing()
            assertFalse(renameItem.isDisable)
        }
    }

    @Test fun `予約承認時に折りたたまれたplanPaneが展開される`() = fixture { f ->
        fx {
            val planPane = f.stage.scene.root.lookupAll(".titled-pane").filterIsInstance<TitledPane>()
                .single { it.text == "別の宛先へコピー（送信予約）" }
            assertFalse(planPane.isExpanded)
            val local = tree(f, true)
            val server = tree(f, false)
            local.selectionModel.clearSelection()
            local.selectionModel.select(nodes(local.root).first { it.value.key.category == "items" && it.value.key.id == "one" })
            server.selectionModel.select(nodes(server.root).first { it.value.key.category == "items" && it.value.directory && it.value.key.id == "event" })
            (f.stage.scene.root.lookup("#upload-reserve-selection") as Button).fire()
        }
        await { readPlan(f).groups.size == 1 }; idle(f)
        fx {
            val planPane = f.stage.scene.root.lookupAll(".titled-pane").filterIsInstance<TitledPane>()
                .single { it.text == "別の宛先へコピー（送信予約）" }
            assertTrue(planPane.isExpanded)
        }
    }

    @Test fun `予約なしの単件反映が完了してから反映済みを表示する`() = fixture { f ->
        open(f, f.service.documentSource, "one")
        fx { edit(f.view.field, "31") }
        val saved = CompletableFuture<EditorView.SaveOutcome>()
        fx { f.view.onSave("one") { saved.complete(it) } }
        assertEquals(EditorView.SaveOutcome.SAVED, saved.get(15, TimeUnit.SECONDS))
        assertEquals(0, f.remote.writes)
        fx { f.view.onUploadSaved() }
        await { f.remote.writes == 1 }; idle(f)
        await { fx { !f.view.sourceSwitchBusy } }
        fx { assertTrue((f.main.idTabContainer.lookup("#editor-document-status") as Label).text.contains("｜反映済み")) }
        assertEquals("31", assertIs<StoreResult.Success<MutableItemBaseData>>(f.remote.files.load(f.service.items.descriptor, "one")).value.display.displayName)
        val savedAgain = CompletableFuture<EditorView.SaveOutcome>()
        fx { edit(f.view.field, "42"); f.view.onSave("one") { savedAgain.complete(it) } }
        assertEquals(EditorView.SaveOutcome.SAVED, savedAgain.get(15, TimeUnit.SECONDS))
        fx { assertTrue((f.main.idTabContainer.lookup("#editor-document-status") as Label).text.contains("このPCに保存済み・サーバー未反映")) }
        assertEquals(1, f.remote.writes)
        assertTrue(readPlan(f).groups.isEmpty())
    }

    @Test fun `左右同IDの文書を既存Viewで切り替えて入力とUndoを保存元別に保持する`() = fixture { f ->
        open(f, EditorDocumentSource.Local, "one")
        fx { assertEquals("local", f.view.field.text); edit(f.view.field, "local dirty") }
        open(f, f.service.documentSource, "one")
        fx { assertEquals("server", f.view.field.text); edit(f.view.field, "server dirty") }
        open(f, EditorDocumentSource.Local, "one")
        fx {
            assertEquals("local dirty", f.view.field.text)
            assertTrue(f.view.onUndo()); assertEquals("local", f.view.field.text)
            assertTrue(f.main.idTabContainer.lookupAll(".label").filterIsInstance<Label>().any { it.text.contains("独立データ / one") })
        }
        open(f, f.service.documentSource, "one")
        fx { assertEquals("server dirty", f.view.field.text); assertTrue(f.view.onUndo()); assertEquals("server", f.view.field.text) }
        assertEquals(0, f.remote.writes)
        assertEquals(1, f.created)
    }

    @Test fun `複数選択の正規保存と予約取消および複数宛先の復元は作用0`() = fixture { f ->
        f.diagnostic = true
        open(f, EditorDocumentSource.Local, "one")
        fx { edit(f.view.field, "saved by reservation") }
        val before = readPlan(f)
        f.cancel = true
        reserveSelection(f, listOf("one", "folder"), "event")
        idle(f)
        assertEquals(before, readPlan(f)); assertEquals(0, f.remote.writes)
        f.cancel = false
        reserveSelection(f, listOf("one", "folder"), "event")
        await { readPlan(f).groups.size == 1 }; idle(f)
        reserveSelection(f, listOf("one", "folder"), "other")
        await { readPlan(f).groups.size == 2 }; idle(f)
        val plan = readPlan(f)
        assertEquals(setOf("event.one", "event.two"), plan.groups.first().documents.map { it.targetId }.toSet())
        fx {
            assertEquals(listOf(ButtonBar.ButtonData.CANCEL_CLOSE, ButtonBar.ButtonData.OK_DONE,
                ButtonBar.ButtonData.OK_DONE, ButtonBar.ButtonData.OK_DONE), f.responses.map { it.second })
            assertEquals(f.responses.size, f.responses.map { it.first }.distinct().size)
        }
        assertNotEquals(plan.groups[0].itemIds, plan.groups[1].itemIds)
        assertEquals("saved by reservation", f.service.localService.items.decodeDocument("one",
            assertIs<StoreResult.Success<List<LocalDocumentRecord>>>(f.service.localService.items.localDocuments()).value.first { it.key.id == "one" }.saved!!).display.displayName)
        val restored = assertIs<StoreResult.Success<UploadPlan>>(UploadPlanService(f.service).read()).value
        assertEquals(plan, restored); assertTrue(restored.groups.all { it.operationId == null })
        assertEquals(0, f.remote.writes)
    }

    @Test fun `一括確認後だけ固定要求へ結合し待機中も非対象文書を編集保存できる`() = fixture { f ->
        reserveSelection(f, listOf("one"), "event")
        await { readPlan(f).groups.size == 1 }; idle(f)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        f.remote.beforeWrite = { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        try {
            if (!entered.await(15, TimeUnit.SECONDS)) fail("write未到達: " + readPlan(f).groups.map { it.operationId })
            fx {
                val keys = f.service.uploadingDocuments.toSet()
                assertEquals(setOf(f.service.localService.items.documentKey("one"), f.service.items.documentKey("event.one")), keys)
                assertTrue((f.main.idTabContainer.lookup("#editor-document-status") as Label).text.contains("反映確認中"))
                assertTrue((f.main.idTabContainer.lookup("#editor-document-status") as Label).text.contains("再反映は停止中"))
            }
            open(f, EditorDocumentSource.Local, "other")
            fx { assertFalse(f.main.mainContentContainer.isDisabled); edit(f.view.field, "other dirty"); assertTrue(f.view.onUndo()) }
            val saved = CompletableFuture<EditorView.SaveOutcome>()
            fx { edit(f.view.field, "other saved"); f.view.onSave("other") { saved.complete(it) } }
            assertEquals(EditorView.SaveOutcome.SAVED, saved.get(10, TimeUnit.SECONDS))
        } finally { release.countDown(); f.remote.beforeWrite = null }
        idle(f)
        await { assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads.any { it.complete } }
        assertEquals(1, f.remote.writes)
        assertNotNull(readPlan(f).groups.single().operationId)
    }

    @Test fun `編集用一覧を再表示でき未保存IDはLocalだけへ合成し送信扱いにしない`() = fixture { f ->
        open(f, EditorDocumentSource.Local, "one")
        fx {
            assertFalse(f.main.sidebarContainer.isVisible)
            val toggle = f.main.actionButtonContainer.children.filterIsInstance<MenuButton>().last().items.filterIsInstance<CheckMenuItem>().single()
            toggle.isSelected = true; toggle.fire()
            assertTrue(f.main.sidebarContainer.isVisible); assertTrue(f.main.sidebarContainer.isManaged)
            toggle.isSelected = false; toggle.fire()
            assertFalse(f.main.sidebarContainer.isManaged)
            f.view.createDraft("new.unsaved")
        }
        await { fx { nodes(tree(f, true).root).any { it.value.key.id == "new.unsaved" && !it.value.directory } } }
        fx { assertTrue(nodes(tree(f, false).root).none { it.value.key.id == "new.unsaved" }) }
        val record = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.localService.documents.read()).value.documents.firstOrNull { it.key.id == "new.unsaved" }
        assertNull(record?.saved)
        assertTrue(readPlan(f).groups.isEmpty()); assertEquals(0, f.remote.writes)
        open(f, f.service.documentSource, "one")
        fx { assertTrue(nodes(tree(f, true).root).any { it.value.key.id == "new.unsaved" && !it.value.directory }) }
    }

    @Test fun `予約再割当削除と並替および横scrollは書込と順序を混同しない`() = fixture { f ->
        for (index in 0 until 15) {
            val id = "longpath.document" + index
            val item = f.service.localService.items.createDefault(id)
            assertIs<StoreResult.Success<*>>(f.service.localService.items.saveLocalDocument(id, item, emptyMap()))
        }
        fx { f.stage.scene.root.lookupAll(".button").filterIsInstance<Button>().single { it.text == "一覧を更新" }.fire() }
        await { fx { nodes(tree(f, true).root).any { it.value.key.id == "longpath" } } }
        reserveSelection(f, listOf("longpath"), "event")
        await { readPlan(f).groups.size == 1 }; idle(f)
        reserveSelection(f, listOf("one"), "other")
        await { readPlan(f).groups.size == 2 }; idle(f)
        val first = readPlan(f).groups.first()
        fx {
            f.stage.width = 700.0; f.stage.scene.root.applyCss(); f.stage.scene.root.layout()
            val view = groupList(f)
            val bar = view.lookupAll(".scroll-bar").filterIsInstance<ScrollBar>().first { it.orientation == javafx.geometry.Orientation.HORIZONTAL }
            assertTrue(bar.max > bar.min)
            val offset = bar.value
            view.lookup(".virtual-flow").fireEvent(ScrollEvent(ScrollEvent.SCROLL, 20.0, 10.0, 20.0, 10.0, false, false, false, false, false, false,
                -120.0, 0.0, -120.0, 0.0, ScrollEvent.HorizontalTextScrollUnits.NONE, 0.0, ScrollEvent.VerticalTextScrollUnits.NONE, 0.0, 0, null))
            assertTrue(bar.value > offset)
            assertEquals(first.id, view.items.first().id)
            view.selectionModel.select(0)
            tree(f, false).selectionModel.select(nodes(tree(f, false).root).first { it.value.directory && it.value.key.category == "items" && it.value.key.id == "other" })
            button(f, "宛先へ再割当て").fire()
        }
        await { readPlan(f).groups.first().targetDirectory == "other" }; idle(f)
        assertEquals(15, readPlan(f).groups.first().documents.size)
        assertNotEquals(first.itemIds, readPlan(f).groups.first().itemIds)
        fx { groupList(f).selectionModel.select(0); button(f, "↓").fire() }
        await { readPlan(f).groups.last().id == first.id }; idle(f)
        fx { groupList(f).selectionModel.select(1); button(f, "予約を削除").fire() }
        await { readPlan(f).groups.size == 1 }; idle(f)
        assertEquals("other.one", readPlan(f).groups.single().documents.single().targetId)
        assertEquals(0, f.remote.writes)
    }

    @Test fun `UNKNOWNを予約から同要求だけ読戻し再送せず保全凍結を解除する`() = fixture { f ->
        reserveSelection(f, listOf("one"), "event")
        await { readPlan(f).groups.size == 1 }; idle(f)
        f.remote.unknown = true
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        idle(f)
        val request = readPlan(f).groups.single().operationId
        assertNotNull(request)
        val before = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads.single()
        assertTrue(before.needsReadback); assertEquals(1, f.remote.writes)
        fx {
            assertTrue(f.main.mainContentContainer.isDisabled); assertTrue(f.service.unresolvedUploadDocuments.isNotEmpty())
            val status = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
            assertTrue(status.contains("結果不明")); assertTrue(status.contains("同じ要求")); assertTrue(status.contains("再送はしません"))
        }
        f.remote.readFailed = false; f.remote.unknown = false; f.requestToSelect = request
        fx { groupList(f).selectionModel.select(0); button(f, "同じ要求を読戻し").fire() }
        idle(f)
        await { assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads.single().complete }
        val after = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads.single()
        assertEquals(request, after.id); assertEquals(1, f.remote.writes)
        fx { assertTrue(f.service.unresolvedUploadDocuments.isEmpty()); assertFalse(f.main.mainContentContainer.isDisabled) }
    }

    @Test fun `IME中の反対保存元要求は拒否を返し次の文書要求を妨げない`() = fixture { f ->
        open(f, f.service.documentSource, "one")
        val rejected = CompletableFuture<Boolean>()
        fx {
            f.view.field.requestFocus()
            Event.fireEvent(f.view.field, InputMethodEvent(InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
                FXCollections.observableArrayList(InputMethodTextRun("未確定", InputMethodHighlight.UNSELECTED_RAW)), "", 0))
            val composedText = f.view.field.text
            assertTrue(ShortcutManager.isComposing(f.stage.scene))
            EditorWindowManager.openDocument(f.service.localService.items.documentKey("other"), true) { rejected.complete(it) }
            assertSame(f.view.field, f.stage.scene.focusOwner)
            assertEquals(composedText, f.view.field.text)
            assertTrue(ShortcutManager.isComposing(f.stage.scene))
        }
        assertFalse(rejected.get(5, TimeUnit.SECONDS))
        fx { Event.fireEvent(f.view.field, InputMethodEvent(InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
            FXCollections.observableArrayList<InputMethodTextRun>(), "", 0)) }
        open(f, EditorDocumentSource.Local, "other")
        fx { assertEquals("local", f.view.field.text); edit(f.view.field, "after rejection"); assertTrue(f.view.onUndo()) }
        assertEquals(0, f.remote.writes)
    }

    @Test fun `予約の同じ行へのdropは順序とrevisionを変えず左右dropだけ移動する`() = fixture { f ->
        assertIs<StoreResult.Success<*>>(f.remote.files.createDirectory(f.service.items.descriptor, "third"))
        val seeded = f.service.submitIo {
            val plans = UploadPlanService(f.service)
            var plan = assertIs<StoreResult.Success<UploadPlan>>(plans.read()).value
            for (destination in listOf("event", "other", "third")) {
                val group = assertIs<StoreResult.Success<UploadPlanGroup>>(plans.createGroup(
                    listOf(UploadPlanRoot(f.service.localService.items.documentKey("one"))), destination)).value
                plan = assertIs<StoreResult.Success<UploadPlan>>(plans.save(plan.add(group))).value
            }
            plan
        }.get(10, TimeUnit.SECONDS)
        fx { button(f, "一覧を更新").fire() }; idle(f)
        await { fx { groupList(f).items.size == 3 } }
        val ids = seeded.groups.map { it.id }
        fun drop(source: String, target: String) = fx {
            (f.stage.scene.root.lookupAll(".titled-pane").filterIsInstance<TitledPane>()
                .single { it.text == "別の宛先へコピー（送信予約）" }).isExpanded = true
            val list = groupList(f)
            f.stage.scene.root.applyCss(); f.stage.scene.root.layout()
            val cell = list.lookupAll(".list-cell").filterIsInstance<ListCell<*>>().single { (it.item as? UploadPlanGroup)?.id == target }
            val board = mock(Dragboard::class.java)
            `when`(board.getContent(any(DataFormat::class.java))).thenReturn(source)
            val event = DragEvent(DragEvent.DRAG_DROPPED, board, 0.0, 0.0, 0.0, 0.0, TransferMode.MOVE, list, cell, null)
            cell.onDragDropped.handle(event)
            event.isDropCompleted
        }
        assertFalse(drop(ids[1], ids[1])); idle(f)
        assertEquals(seeded, readPlan(f))
        assertTrue(drop(ids[0], ids[2]))
        await { readPlan(f).groups.map { it.id } == listOf(ids[1], ids[0], ids[2]) }; idle(f)
        assertTrue(drop(ids[2], ids[1]))
        await { readPlan(f).groups.map { it.id } == listOf(ids[2], ids[1], ids[0]) }; idle(f)
        assertEquals(0, f.remote.writes)
    }

    @Test fun `upload中の非対象保存元切替は既存queueの正規退避後に完了する`() = fixture { f ->
        reserveSelection(f, listOf("one"), "event")
        await { readPlan(f).groups.size == 1 }; idle(f)
        open(f, f.service.documentSource, "other")
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        f.remote.beforeWrite = { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
        val opened = CompletableFuture<Boolean>()
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        try {
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            fx {
                EditorWindowManager.openDocument(f.service.localService.items.documentKey("other")) { opened.complete(it) }
                assertFalse(opened.isDone)
                assertEquals(setOf(f.service.localService.items.documentKey("one"), f.service.items.documentKey("event.one")),
                    f.service.uploadingDocuments.toSet())
            }
        } finally { release.countDown(); f.remote.beforeWrite = null }
        assertTrue(opened.get(15, TimeUnit.SECONDS)); idle(f)
        fx { assertEquals("local", f.view.field.text); edit(f.view.field, "local after queued switch"); assertTrue(f.view.onUndo()) }
        val saved = CompletableFuture<EditorView.SaveOutcome>()
        fx { edit(f.view.field, "local saved"); f.view.onSave("other") { saved.complete(it) } }
        assertEquals(EditorView.SaveOutcome.SAVED, saved.get(10, TimeUnit.SECONDS))
        assertEquals(1, f.remote.writes)
    }

    @Test fun `同じ保存元の別画面保存中の要求は拒否を返し保存完了後に再選択できる`() = fixture { f ->
        open(f, EditorDocumentSource.Local, "one")
        val opened = CompletableFuture<Boolean>()
        fx {
            f.service.localService.beginSave()
            try { EditorWindowManager.openDocument(f.service.localService.items.documentKey("other"), true) { opened.complete(it) } }
            finally { f.service.localService.endSave() }
        }
        assertFalse(opened.get(5, TimeUnit.SECONDS))
        open(f, EditorDocumentSource.Local, "other")
        fx { assertEquals("local", f.view.field.text); edit(f.view.field, "after peer save"); assertTrue(f.view.onUndo()) }
        assertEquals(0, f.remote.writes)
    }

    @Test fun `宛先TreeCellへの同tokenだけが複数fileとfolderを相対予約して書込0`() = fixture { f ->
        val workspace = fx { WorkspaceManager.requireWorkspace() }
        val panels = workspace.javaClass.getDeclaredField("uploadPanels").apply { isAccessible = true }.get(workspace)!!
        val token = panels.javaClass.getDeclaredField("token").apply { isAccessible = true }.get(panels) as String
        panels.javaClass.getDeclaredField("dragged").apply { isAccessible = true }.set(panels, listOf(
            UploadPlanRoot(f.service.localService.items.documentKey("one")),
            UploadPlanRoot(f.service.localService.items.documentKey("folder"), true),
            UploadPlanRoot(f.service.localService.items.documentKey("folder.two"))))
        fun drop(value: String) = fx {
            val server = tree(f, false)
            val destination = nodes(server.root).first { it.value.key.category == "items" && it.value.directory && it.value.key.id == "event" }
            server.scrollTo(server.getRow(destination)); f.stage.scene.root.applyCss(); f.stage.scene.root.layout()
            val cell = server.lookupAll(".tree-cell").filterIsInstance<TreeCell<*>>().single { it.treeItem === destination }
            val board = mock(Dragboard::class.java)
            `when`(board.getContent(any(DataFormat::class.java))).thenReturn(value)
            val event = DragEvent(DragEvent.DRAG_DROPPED, board, 0.0, 0.0, 0.0, 0.0, TransferMode.COPY, tree(f, true), cell, null)
            cell.onDragDropped.handle(event)
            event.isDropCompleted
        }
        assertFalse(drop("foreign token")); idle(f)
        assertTrue(readPlan(f).groups.isEmpty()); assertEquals(0, f.remote.writes)
        assertTrue(drop(token))
        await { readPlan(f).groups.size == 1 }; idle(f)
        assertEquals(setOf("event.one", "event.two"), readPlan(f).groups.single().documents.map { it.targetId }.toSet())
        assertEquals(0, f.remote.writes)
    }

    @Test fun `cleanupのidle失敗でも一次例外と編集退避を保ち所有資源を解放する`() {
        startFx()
        val primary = IllegalStateException("本体の一次失敗")
        val idleFailure = IllegalStateException("強制したcleanup idle失敗")
        lateinit var owned: Fixture
        val unrelated = fx { Stage().apply { scene = Scene(VBox(Label("fixture外のStage"))); show() } }
        try {
            val actual = assertFailsWith<IllegalStateException> {
                fixture(cleanupIdle = { throw idleFailure }) { f ->
                    owned = f
                    open(f, EditorDocumentSource.Local, "one")
                    fx { edit(f.view.field, "cleanup draft") }
                    throw primary
                }
            }
            assertSame(primary, actual)
            assertEquals(listOf(idleFailure), actual.suppressed.toList())
            assertReleased(owned)
            val snapshot = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(owned.service.localService.documents.read()).value
            val record = snapshot.documents.single { it.key.id == "one" && it.key.category == "items" }
            assertEquals("cleanup draft", owned.service.localService.items.decodeDocument("one", record.editing!!).display.displayName)
            fx { assertTrue(unrelated.isShowing) }
        } finally { fx { unrelated.close() } }
    }

    @Test fun `本体成功後のcleanup idle失敗も隠さず所有資源を解放する`() {
        startFx()
        val idleFailure = IllegalStateException("強制したcleanup idle失敗")
        lateinit var owned: Fixture
        val actual = assertFailsWith<IllegalStateException> {
            fixture(cleanupIdle = { throw idleFailure }) { owned = it }
        }
        assertSame(idleFailure, actual)
        assertTrue(actual.suppressed.isEmpty())
        assertReleased(owned)
    }

    @Test fun `cleanupは別fixtureのSessionをclearしない`() {
        startFx()
        val replacement = EditorDataService(Remote(LocalEditorDataStore(directory.resolve("replacement-remote"))),
            directory.resolve("replacement-app"))
        var replacementClosed = false
        val connection = object : EditorConnection {
            override val contextName = "replacement in-process fixture"
            override val compatibility = ManagerCompatibility.Compatible("0.0.0")
            override fun open() = replacement
            override fun close() { replacementClosed = true }
            override fun abort() = Unit
        }
        lateinit var owned: Fixture
        try {
            assertFailsWith<IllegalStateException> {
                fixture(cleanupIdle = {
                    EditorSession.resetMode()
                    EditorSession.startConnection(connection)
                }) { owned = it }
            }
            assertSame(replacement, EditorSession.dataService)
            assertFalse(replacementClosed)
            fx {
                assertEquals(Animation.Status.STOPPED, owned.timer.status)
                assertFalse(owned.stage.isShowing)
            }
        } finally {
            if (EditorSession.dataService === replacement) EditorSession.resetMode()
        }
        assertTrue(replacementClosed)
    }

    private fun assertReleased(f: Fixture) {
        fx {
            assertEquals(Animation.Status.STOPPED, f.timer.status)
            assertFalse(f.stage.isShowing)
            assertTrue(f.queuedResponses.isEmpty())
        }
        assertNull(EditorSession.dataService)
        assertNull(EditorSession.mode)
    }

    private class Remote(val files: LocalEditorDataStore) : EditorDataStore by files {
        override val kind = EditorDataStoreKind.REMOTE
        override val documentSource = EditorDocumentSource.Server("ui-plan", "declared/root")
        var writes = 0
        var unknown = false
        var readFailed = false
        var beforeWrite: (() -> Unit)? = null
        override fun <T : ManagedData<T, *>> save(descriptor: EditorDataDescriptor<T>, id: String, data: T): StoreResult<Unit> {
            writes++; beforeWrite?.invoke(); val result = files.save(descriptor, id, data)
            if (unknown) { readFailed = true; return StoreResult.Failure(StoreError(StoreErrorCode.IO_ERROR)) }
            return result
        }
        override fun <T : ManagedData<T, *>> load(descriptor: EditorDataDescriptor<T>, id: String): StoreResult<T> =
            if (readFailed) StoreResult.Failure(StoreError(StoreErrorCode.IO_ERROR)) else files.load(descriptor, id)
    }
    private class View(main: MainController, service: EditorDataService) : EditorView<MutableItemBaseData>(main, service, service.items) {
        lateinit var field: TextField
        fun inputFocused(): Boolean? = if (::field.isInitialized) field.isFocused else null
        fun createDraft(id: String) {
            val data = dataAccess.createDefault(id)
            editingDataMap[id] = data; originalDataMap[id] = data.deepCopy()
            stageDataCreation(id); refreshLocalSidebar(id)
        }
        override fun setupSidebar(container: VBox, selectId: String?) {
            loadSidebar({}, { ids, _ ->
                registeredSidebarIds.clear(); registeredSidebarIds.addAll(ids)
                restoreDocumentTabs(ids, selectId)?.let(::selectTab)
            })
        }
        override fun setupMainContent(selectData: MutableItemBaseData) {
            field = TextField(selectData.display.displayName).apply {
                id = "plan-editor-name"
                textProperty().addListener { _, _, value ->
                    selectData.display.displayName = value
                    refreshSidebarState(selectData.id)
                }
            }
            main.mainContentContainer.children.setAll(field)
        }
        override fun resolveSaveConflict(dataId: String, originalData: MutableItemBaseData, currentData: MutableItemBaseData,
            serverData: MutableItemBaseData) = currentData
    }
    private class Fixture(val service: EditorDataService, val remote: Remote) {
        lateinit var stage: Stage
        lateinit var main: MainController
        lateinit var view: View
        lateinit var shop: ShopView
        lateinit var timer: Timeline
        fun hasView(): Boolean = ::view.isInitialized
        val responses = mutableListOf<Pair<DialogPane, ButtonBar.ButtonData>>()
        val queuedResponses = mutableSetOf<DialogPane>()
        var diagnostic = false
        var lastState: String? = null
        var created = 0
        var cancel = false
        var requestToSelect: String? = null
        var renameTo: String? = null
    }
    private class ShopView(main: MainController, service: EditorDataService) :
        EditorView<MutableShopProductData>(main, service, service.shops) {
        lateinit var field: TextField
        override fun setupSidebar(container: VBox, selectId: String?) {
            loadSidebar({}, { ids, _ ->
                registeredSidebarIds.clear(); registeredSidebarIds.addAll(ids)
                restoreDocumentTabs(ids, selectId)?.let(::selectTab)
            })
        }
        override fun setupMainContent(selectData: MutableShopProductData) {
            field = TextField(selectData.purchasePrice.toString()).apply {
                textProperty().addListener { _, _, value ->
                    selectData.purchasePrice = value.toLongOrNull()
                    refreshSidebarState(selectData.id)
                }
            }
            main.mainContentContainer.children.setAll(field)
        }
        override fun resolveSaveConflict(dataId: String, originalData: MutableShopProductData,
            currentData: MutableShopProductData, serverData: MutableShopProductData) = currentData
    }
    private fun fixture(cleanupIdle: (Fixture) -> Unit = ::idle, action: (Fixture) -> Unit) {
        startFx()
        val remote = Remote(LocalEditorDataStore(directory.resolve("remote")))
        val service = EditorDataService(remote, directory.resolve("app")); val f = Fixture(service, remote)
        listOf("one", "other", "folder.two").forEach { id ->
            val local = service.localService.items.createDefault(id).apply { display.displayName = "local" }
            assertIs<StoreResult.Success<*>>(service.localService.items.saveLocalDocument(id, local, emptyMap()))
            assertIs<StoreResult.Success<*>>(remote.files.save(service.items.descriptor, id,
                service.items.createDefault(id).apply { display.displayName = "server" }))
        }
        val referencedItem = assertIs<StoreResult.Success<MutableItemBaseData>>(remote.files.load(service.items.descriptor, "one")).value
        assertIs<StoreResult.Success<*>>(remote.files.save(service.shops.descriptor, "fixture.apple",
            MutableShopProductData("fixture.apple", referencedItem.internalId, 22L)))
        for (path in listOf("event", "other")) assertIs<StoreResult.Success<*>>(remote.files.createDirectory(service.items.descriptor, path))
        val connection = object : EditorConnection {
            override val contextName = "in-process plan fixture"
            override val compatibility = ManagerCompatibility.Compatible("0.0.0")
            override fun open() = service
            override fun close() = Unit
            override fun abort() = Unit
        }
        fx {
            EditorSession.startConnection(connection)
            val home = VBox(Label("home")); val frame = AppFrame(AppScreen.HOME, home)
            val workspace = WorkspaceView(frame, home, null, { feature ->
                if (feature == WorkspaceFeature.ITEM_EDITOR) EditorWindowManager.openEditor(feature, "Item",
                    FXMLLoader(javaClass.getResource(AppScreen.BASE.fxml!!))) { main ->
                    f.created++; f.main = main; View(main, service).also { f.view = it }
                }
                if (feature == WorkspaceFeature.SHOP_EDITOR) EditorWindowManager.openEditor(feature, "Shop",
                    FXMLLoader(javaClass.getResource(AppScreen.BASE.fxml!!))) { main ->
                    f.main = main; ShopView(main, service).also { f.shop = it }
                }
            }, { true }, {})
            frame.center = workspace
            f.stage = Stage().apply { scene = Scene(frame, 1400.0, 900.0); show() }
            f.timer = Timeline(KeyFrame(Duration.millis(20.0), {
                if (f.diagnostic) observe(f, "pulse")
                f.renameTo?.let { name ->
                    Window.getWindows().filterIsInstance<Stage>().firstOrNull { it.owner === f.stage && it.title == "IDを変更" }?.let { input ->
                        (input.scene.root.lookup(".text-field") as TextField).text = name
                        input.scene.root.lookupAll(".button").filterIsInstance<Button>().single { it.text == "決定" }.fire()
                        f.renameTo = null
                    }
                }
                Window.getWindows().toList().filter { (it as? Stage)?.owner === f.stage }
                    .mapNotNull { it.scene?.root as? DialogPane }.forEach { pane ->
                    if (f.responses.none { it.first === pane } && f.queuedResponses.add(pane)) Platform.runLater {
                        try {
                            val window = pane.scene?.window as? Stage
                            if (window?.isShowing != true || window.owner !== f.stage) return@runLater
                            if (!f.cancel) {
                                if (pane.buttonTypes.any { it.text == "この要求を確認" }) {
                                    val request = f.requestToSelect
                                    if (request != null) pane.lookupAll(".combo-box").filterIsInstance<ComboBox<*>>().forEach { box ->
                                        val index = box.items.indexOfFirst { it.toString().startsWith(request + " /") }
                                        if (index >= 0) box.selectionModel.select(index)
                                    }
                                }
                                pane.lookupAll(".radio-button").filterIsInstance<RadioButton>().filter { it.userData == true }.forEach { it.isSelected = true }
                                pane.lookupAll(".check-box").filterIsInstance<CheckBox>().forEach { it.isSelected = true }
                            }
                            val affirmative = pane.buttonTypes.firstOrNull { it.buttonData == ButtonBar.ButtonData.OK_DONE }
                            val button = if (f.cancel && affirmative != null)
                                pane.buttonTypes.firstOrNull { it.buttonData == ButtonBar.ButtonData.CANCEL_CLOSE }
                            else affirmative
                            if (f.diagnostic) println("RESERVATION_DIALOG title=" + (pane.scene?.window as? Stage)?.title +
                                " buttons=" + pane.buttonTypes.map { it.buttonData } + " response=" + button?.buttonData + " cancel=" + f.cancel)
                            button?.let {
                                val control = pane.lookupButton(it) as Button
                                if (!control.isDisabled) {
                                    check(pane.scene.window.isShowing)
                                    f.responses.add(pane to it.buttonData)
                                    control.fire()
                                }
                            }
                        } finally { f.queuedResponses.remove(pane) }
                    }
                }
            })).apply { cycleCount = Timeline.INDEFINITE; play() }
        }
        var primary: Throwable? = null
        try {
            await { fx { tree(f, true).root != null && tree(f, false).root != null } }
            action(f)
        } catch (failure: Throwable) {
            primary = failure
            if (f.diagnostic) try { fx { observe(f, "failure") } }
            catch (observation: Throwable) { failure.addSuppressed(observation) }
            throw failure
        }
        finally {
            var cleanupFailure: Throwable? = null
            fun keep(failure: Throwable) {
                val previous = cleanupFailure
                if (previous == null) cleanupFailure = failure else previous.addSuppressed(failure)
            }
            f.remote.beforeWrite = null
            try { cleanupIdle(f) } catch (failure: Throwable) { keep(failure) }
            try {
                check(EditorSession.dataService === f.service)
                val done = CompletableFuture<Boolean>(); fx { EditorWindowManager.closeAll { done.complete(it) } }
                assertTrue(done.get(15, TimeUnit.SECONDS))
                check(EditorSession.dataService === f.service)
                EditorSession.resetMode()
            } catch (failure: Throwable) { keep(failure) }
            finally {
                try { fx { f.timer.stop(); f.stage.hide() } } catch (failure: Throwable) { keep(failure) }
            }
            cleanupFailure?.let { failure -> if (primary == null) throw failure else primary.addSuppressed(failure) }
        }
    }
    private fun open(f: Fixture, source: EditorDocumentSource, id: String) {
        val done = CompletableFuture<Boolean>()
        fx { EditorWindowManager.openDocument(EditorDocumentKey(source, f.service.items.dataType.categoryDirName, id)) { done.complete(it) } }
        assertTrue(done.get(15, TimeUnit.SECONDS))
    }
    private fun edit(field: TextField, text: String) {
        field.requestFocus(); field.text = text
        Event.fireEvent(field, KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false))
    }
    @Suppress("UNCHECKED_CAST")
    private fun tree(f: Fixture, local: Boolean) = f.stage.scene.root.lookup(if (local) "#upload-local-tree" else "#upload-server-tree") as TreeView<UploadWorkspacePanels.Entry>
    private fun nodes(root: TreeItem<UploadWorkspacePanels.Entry>): List<TreeItem<UploadWorkspacePanels.Entry>> = root.children.flatMap { listOf(it) + nodes(it) }
    private fun reserveSelection(f: Fixture, ids: List<String>, destination: String) {
        await { fx {
            if (WorkspaceManager.requireWorkspace().uploadRunning || f.queuedResponses.isNotEmpty() ||
                Window.getWindows().any { it.scene?.root is DialogPane }) return@fx false
            val local = tree(f, true); val server = tree(f, false)
            (f.stage.scene.root.lookupAll(".titled-pane").filterIsInstance<TitledPane>()
                .single { it.text == "別の宛先へコピー（送信予約）" }).isExpanded = true
            local.selectionModel.clearSelection()
            ids.forEach { id -> local.selectionModel.select(nodes(local.root).first { it.value.key.category == "items" && it.value.key.id == id }) }
            server.selectionModel.select(nodes(server.root).first { it.value.key.category == "items" && it.value.directory && it.value.key.id == destination })
            if (f.diagnostic) observe(f, "reserve-before")
            (f.stage.scene.root.lookup("#upload-reserve-selection") as Button).fire()
            if (f.diagnostic) observe(f, "reserve-after")
            true
        } }
    }
    private fun observe(f: Fixture, phase: String) {
        if (!f.hasView()) return
        val workspace = WorkspaceManager.requireWorkspace()
        val pending = EditorView::class.java.getDeclaredField("externalDocument").apply { isAccessible = true }.get(f.view) != null
        val state = "busy=" + workspace.uploadRunning + " saves=" + f.service.localService.activeSaves +
            " loading=" + f.main.loadingRunning + " operation=" + f.main.operationRunning + " pending=" + pending +
            " stageFocused=" + f.stage.isFocused + " fieldFocused=" + f.view.inputFocused() +
            " local=" + tree(f, true).selectionModel.selectedItems.map { it.value.key.id } +
            " destination=" + tree(f, false).selectionModel.selectedItem?.value?.key?.id +
            " reserveDisabled=" + (f.stage.scene.root.lookup("#upload-reserve-selection") as Button).isDisabled +
            " dialogs=" + Window.getWindows().filter { it.scene?.root is DialogPane }.map { (it as? Stage)?.title }
        if (phase != "pulse" || state != f.lastState) println("RESERVATION_STATE " + phase + " " + state)
        f.lastState = state
    }
    @Suppress("UNCHECKED_CAST")
    private fun groupList(f: Fixture) = f.stage.scene.root.lookup("#upload-plan-groups") as ListView<UploadPlanGroup>
    private fun button(f: Fixture, text: String) = f.stage.scene.root.lookupAll(".button").filterIsInstance<Button>().single { it.text == text }
    private fun readPlan(f: Fixture) = assertIs<StoreResult.Success<UploadPlan>>(f.service.submitIo { UploadPlanService(f.service).read() }.get(5, TimeUnit.SECONDS)).value
    private fun idle(f: Fixture) = await { fx { !WorkspaceManager.requireWorkspace().uploadRunning &&
        f.queuedResponses.isEmpty() && Window.getWindows().none { it.scene?.root is DialogPane } } }
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) { check(System.nanoTime() < deadline) { "fixture待機が期限を超えました" }; Thread.sleep(20) }
    }
    companion object {
        private fun startFx() {
            val ready = CountDownLatch(1)
            try { Platform.startup { Platform.setImplicitExit(false); ready.countDown() } }
            catch (_: IllegalStateException) { Platform.runLater { Platform.setImplicitExit(false); ready.countDown() } }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
        }
        private fun <T> fx(action: () -> T): T {
            val task = FutureTask(action); Platform.runLater(task); return task.get(15, TimeUnit.SECONDS)
        }
    }
}
