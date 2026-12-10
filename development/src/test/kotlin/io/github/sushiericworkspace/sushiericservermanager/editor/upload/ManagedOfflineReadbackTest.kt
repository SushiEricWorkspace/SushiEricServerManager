package io.github.sushiericworkspace.sushiericservermanager.editor.upload

import io.github.sushiericworkspace.sushiericdatamodel.database.host.*
import io.github.sushiericworkspace.sushiericdatamodel.data.core.ManagedData
import io.github.sushiericworkspace.sushiericdatamodel.data.shop.model.mutable.MutableShopProductData
import io.github.sushiericworkspace.sushiericservermanager.app.AppFrame
import io.github.sushiericworkspace.sushiericservermanager.app.AppMode
import io.github.sushiericworkspace.sushiericservermanager.app.AppScreen
import io.github.sushiericworkspace.sushiericservermanager.editor.controller.MainController
import io.github.sushiericworkspace.sushiericservermanager.editor.main.shop.ShopEditorLogic
import io.github.sushiericworkspace.sushiericservermanager.editor.session.EditorSession
import io.github.sushiericworkspace.sushiericservermanager.editor.shop.ShopEditorStore
import io.github.sushiericworkspace.sushiericservermanager.editor.shop.ShopSavePlan
import io.github.sushiericworkspace.sushiericservermanager.editor.view.EditorView
import javafx.application.Platform
import javafx.fxml.FXMLLoader
import javafx.scene.Parent
import javafx.scene.Scene
import javafx.scene.control.Button
import javafx.scene.control.ButtonBar
import javafx.scene.control.DialogPane
import javafx.scene.control.Label
import javafx.scene.control.Tooltip
import javafx.scene.layout.VBox
import javafx.stage.Stage
import javafx.stage.Window
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import io.github.sushiericworkspace.sushiericdatamodel.database.run.*
import io.github.sushiericworkspace.sushiericservermanager.communication.managed.*
import io.github.sushiericworkspace.sushiericservermanager.editor.service.*
import io.github.sushiericworkspace.sushiericservermanager.editor.result.dataservice.RenameResult
import io.github.sushiericworkspace.sushiericservermanager.editor.store.*
import io.github.sushiericworkspace.sushiericservermanager.update.ManagerCompatibility
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** 保存台帳から正式codecを使うfake Pまで接続し、通知はheadlessのFXスレッドで検証します。 */
class ManagedOfflineReadbackTest {
    @Test fun `明示全取得は同一Hへ型付きDirectoryManifestsとProductsを送りscopeとhashを基準へ保持する`() = withFixture { f ->
        f.peer.calls.clear()
        val fetched = assertIs<StoreResult.Success<EditorSyncSnapshot<MutableShopProductData>>>(
            EditorSyncService(f.service.shops).fetchAll()).value
        val listPaths = f.peer.calls.filter {
            it.first == "writer-io" && it.second["request"]?.jsonObject?.get("action") == JsonPrimitive("list")
        }.map { it.second.getValue("request").jsonObject.getValue("path").jsonPrimitive.content }
        assertTrue(listPaths.all { it == "shop_data" || it.startsWith("shop_data/") }, "未承認rootへlistしない")
        val hostReads = f.peer.calls.filter {
            it.first == "writer-io" && it.second["request"]?.jsonObject?.get("action") == JsonPrimitive("host") &&
                it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("read")
        }
        val manifestCalls = hostReads.filter { call ->
            HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action is HostAdapterAction.DirectoryManifests
        }
        assertEquals(1, manifestCalls.size, "明示全取得はDirectoryManifestsを1件送信する")
        val manifestCall = manifestCalls.single()
        assertEquals(f.peer.session, manifestCall.second["sessionId"]?.jsonPrimitive?.content)
        val manifestRequest = HostAdapterCodec.decodeRequest(manifestCall.second.getValue("request").jsonObject
            .getValue("requestJson").jsonPrimitive.content.encodeToByteArray())
        assertEquals(HostAdapterAction.DirectoryManifests(listOf("fixture", "fixture.nested")), manifestRequest.action)
        val encoded = Json.parseToJsonElement(HostAdapterCodec.encodeRequest(manifestRequest).decodeToString()).jsonObject
        assertEquals(Json.parseToJsonElement("""{
            "type":"io.github.sushiericworkspace.sushiericdatamodel.database.host.HostAdapterAction.DirectoryManifests",
            "ids":["fixture","fixture.nested"]
        }"""), encoded.getValue("action"))
        val expectedScopes = listOf(
            HostDirectoryScope("fixture", sha256("manifest:fixture".encodeToByteArray())),
            HostDirectoryScope("fixture.nested", sha256("manifest:fixture.nested".encodeToByteArray()))
        )
        assertEquals(expectedScopes, fetched.directoryManifests)
        val productCalls = hostReads.filter { call ->
            HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action is HostAdapterAction.Products
        }
        assertEquals(listOf(listOf("fixture.apple"), listOf("fixture.nested.pear")), productCalls.map { call ->
            (HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action as HostAdapterAction.Products).ids
        })
        assertEquals(listOf("fixture", "fixture.nested"), fetched.directories)
        assertEquals(setOf("fixture.apple", "fixture.nested.pear"), fetched.data.keys)
        val before = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
        assertIs<StoreResult.Success<*>>(f.service.shops.acceptFetched(before, fetched.data, fetched.data,
            fetched.data.keys, fetched.directories, fetched.directoryManifests))
        val stored = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
        assertEquals(expectedScopes, stored.directoryManifests[EditorDataDescriptors.shop.dataType.categoryDirName])
        assertEquals(setOf("fixture", "fixture.nested"), stored.directoryBaselines[EditorDataDescriptors.shop.dataType.categoryDirName])
    }

    @Test fun `一覧取得後のDirectoryManifests失敗や拒否とUNKNOWNでは既存取得基準を上書きしない`() {
        for (mode in listOf("denied", "rejected", "oversize")) withFixture { f ->
            val initial = assertIs<StoreResult.Success<EditorSyncSnapshot<MutableShopProductData>>>(
                EditorSyncService(f.service.shops).fetchAll()).value
            val before = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
            assertIs<StoreResult.Success<*>>(f.service.shops.acceptFetched(before, initial.data, initial.data,
                initial.data.keys, initial.directories, initial.directoryManifests))
            val baseline = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
            f.peer.calls.clear()
            when (mode) {
                "denied" -> f.peer.manifestFailure = SupervisorFailure("PATH_DENIED", rejectedBeforeEffect = true)
                "rejected" -> f.peer.manifestBad = "host-rejected"
                "oversize" -> f.peer.oversizeRead = true
            }
            assertIs<StoreResult.Failure>(EditorSyncService(f.service.shops).fetchAll())
            assertTrue(f.peer.calls.any {
                it.first == "writer-io" && it.second["request"]?.jsonObject?.get("action") == JsonPrimitive("list")
            })
            assertEquals(baseline, assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value)
        }
    }

    @Test fun `DirectoryManifestsの不正相関は拒否し既存取得基準を進めない`() {
        for (mode in listOf("requestId", "session", "revision", "run", "resultType", "missingScope", "extraScope", "badHash"))
            withFixture { f ->
                val initial = assertIs<StoreResult.Success<EditorSyncSnapshot<MutableShopProductData>>>(
                    EditorSyncService(f.service.shops).fetchAll()).value
                val before = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
                assertIs<StoreResult.Success<*>>(f.service.shops.acceptFetched(before, initial.data, initial.data,
                    initial.data.keys, initial.directories, initial.directoryManifests))
                val baseline = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
                f.peer.manifestBad = mode
                assertIs<StoreResult.Failure>(EditorSyncService(f.service.shops).fetchAll())
                assertEquals(baseline, assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value)
                assertEquals("UNKNOWN", requireNotNull(f.session.offline).resourceState, "$mode 違反後はH sessionをUNKNOWNへ隔離する")
                assertFalse(f.store.isAvailable)
                f.peer.calls.clear()
                assertIs<StoreResult.Failure>(f.shop.load("fixture.apple"))
                assertTrue(f.peer.calls.isEmpty(), "$mode 違反後は同一Hへ新規送信しない")
            }
    }

    @Test fun `lookup専用とUNKNOWN状態では全取得とDirectoryManifestsから新規送信しない`() {
        for (state in listOf("lookup", "unknown")) withFixture { f ->
            f.pending(state)
            f.peer.calls.clear()
            assertIs<StoreResult.Failure>(EditorSyncService(f.service.shops).fetchAll())
            assertIs<StoreResult.Failure>(f.store.readDirectoryManifests(EditorDataDescriptors.shop, listOf("fixture")))
            assertIs<StoreResult.Failure>(f.shop.directoryManifests(listOf("fixture")))
            assertTrue(f.peer.calls.isEmpty(), "$state では新規list/manifest送信は0件")
        }
    }

    @Test fun `通常一覧表示のlistとlistDirectoriesはDirectoryManifestsを送らない`() = withFixture { f ->
        f.peer.calls.clear()
        assertIs<StoreResult.Success<*>>(f.service.store.list(EditorDataDescriptors.shop))
        assertIs<StoreResult.Success<*>>(f.service.store.listDirectories(EditorDataDescriptors.shop))
        assertIs<StoreResult.Success<*>>(f.service.shops.listSourceResources())
        assertIs<StoreResult.Success<*>>(f.service.shops.listSourceDirectories())
        assertTrue(f.peer.calls.none { call ->
            call.first == "writer-io" && call.second["request"]?.jsonObject?.get("action") == JsonPrimitive("host") &&
                HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                    .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action is HostAdapterAction.DirectoryManifests
        })
    }

    private fun withShopEditor(f: Fixture, action: (Stage, MainController, ShopEditorLogic) -> Unit) {
        startFx()
        var stage: Stage? = null
        var logic: ShopEditorLogic? = null
        try {
            val loaded = onFx {
                val loader = FXMLLoader(javaClass.getResource(AppScreen.BASE.fxml!!))
                val root = loader.load<Parent>()
                val main = loader.getController<MainController>()
                val s = Stage().apply { scene = Scene(root, 1000.0, 750.0); show() }
                val editor = ShopEditorLogic(main, f.service)
                stage = s
                logic = editor
                editor.setupActions(main.actionButtonContainer)
                editor.start()
                Triple(s, main, editor)
            }
            val (s, main, editor) = loaded
            awaitCondition { onFx { !main.loadingRunning } }
            onFx {
                EditorView::class.java.getDeclaredMethod("switchSource", EditorDataService::class.java)
                    .apply { isAccessible = true }.invoke(editor, f.service)
            }
            val dataServiceField = EditorView::class.java.getDeclaredField("dataService").apply { isAccessible = true }
            awaitCondition {
                onFx { !main.loadingRunning && !main.operationRunning && dataServiceField.get(editor) === f.service }
            }
            f.service.submitIo {}.get(10, TimeUnit.SECONDS)
            action(s, main, editor)
        } finally {
            logic?.let { editor ->
                val closed = CompletableFuture<Boolean>()
                onFx {
                    Window.getWindows().toList().filterIsInstance<Stage>().filter { it.owner === stage }.forEach(Stage::close)
                    editor.onClose { closed.complete(it) }
                }
                closed.get(15, TimeUnit.SECONDS)
            }
            stage?.let { s -> onFx { s.close() } }
        }
    }

    @Test fun `EditorViewの全取得は同一HへDirectoryManifestsを送り確認後に基準へ保存する`() = withFixture { f ->
        withShopEditor(f) { _, _, editor ->
            assertTrue(f.peer.calls.none { call ->
                call.first == "writer-io" && call.second["request"]?.jsonObject?.get("action") == JsonPrimitive("host") &&
                    HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                        .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action is HostAdapterAction.DirectoryManifests
            }, "初期表示ではDirectoryManifestsを送らない")

            f.service.submitIo {}.get(10, TimeUnit.SECONDS)
            f.peer.calls.clear()
            onFx {
                EditorView::class.java.getDeclaredMethod("synchronizeAll").apply { isAccessible = true }.invoke(editor)
            }
            val syncBusyField = EditorView::class.java.getDeclaredField("syncBusy").apply { isAccessible = true }
            awaitCondition {
                onFx {
                    val pane = Window.getWindows().toList().mapNotNull { it.scene?.root as? DialogPane }.firstOrNull()
                    if (pane != null) {
                        val type = pane.buttonTypes.firstOrNull { it.buttonData == ButtonBar.ButtonData.OK_DONE }
                            ?: pane.buttonTypes.firstOrNull()
                        type?.let { (pane.lookupButton(it) as? Button)?.fire() }
                        true
                    } else false
                }
            }
            awaitCondition { onFx { !(syncBusyField.get(editor) as Boolean) } }

            val hostReads = f.peer.calls.filter {
                it.first == "writer-io" && it.second["request"]?.jsonObject?.get("action") == JsonPrimitive("host") &&
                    it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("read")
            }
            val manifestCalls = hostReads.filter { call ->
                HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                    .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action is HostAdapterAction.DirectoryManifests
            }
            assertEquals(1, manifestCalls.size)
            assertEquals(f.peer.session, manifestCalls.single().second["sessionId"]?.jsonPrimitive?.content)
            val expectedScopes = listOf(
                HostDirectoryScope("fixture", sha256("manifest:fixture".encodeToByteArray())),
                HostDirectoryScope("fixture.nested", sha256("manifest:fixture.nested".encodeToByteArray()))
            )
            val stored = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
            assertEquals(expectedScopes, stored.directoryManifests[EditorDataDescriptors.shop.dataType.categoryDirName])
        }
    }

    @Test fun `基準未取得の接続先作業コピーで画面内の全取得ボタン押下によりDirectoryManifestsとProductsが送られ案内が更新される`() = withFixture { f ->
        withShopEditor(f) { _, main, editor ->
            assertTrue(f.peer.calls.none { call ->
                call.first == "writer-io" && call.second["request"]?.jsonObject?.get("action") == JsonPrimitive("host") &&
                    HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                        .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action is HostAdapterAction.DirectoryManifests
            }, "初期表示ではDirectoryManifestsを送らない")

            val beforeStatus = onFx { (main.idTabContainer.lookup("#editor-document-status") as Label).text }
            assertTrue(beforeStatus.contains("サーバーからすべて取得"), "基準未取得時は全取得案内を表示する: $beforeStatus")

            f.peer.calls.clear()
            onFx {
                val syncBtn = assertNotNull(main.actionButtonContainer.lookup("#editor-action-sync-all") as? Button)
                assertFalse(syncBtn.isDisabled)
                syncBtn.fire()
            }
            val syncBusyField = EditorView::class.java.getDeclaredField("syncBusy").apply { isAccessible = true }
            awaitCondition {
                onFx {
                    val pane = Window.getWindows().toList().mapNotNull { it.scene?.root as? DialogPane }.firstOrNull()
                    if (pane != null) {
                        val type = pane.buttonTypes.firstOrNull { it.buttonData == ButtonBar.ButtonData.OK_DONE }
                            ?: pane.buttonTypes.firstOrNull()
                        type?.let { (pane.lookupButton(it) as? Button)?.fire() }
                        true
                    } else false
                }
            }
            awaitCondition { onFx { !(syncBusyField.get(editor) as Boolean) } }

            val hostReads = f.peer.calls.filter {
                it.first == "writer-io" && it.second["request"]?.jsonObject?.get("action") == JsonPrimitive("host") &&
                    it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("read")
            }
            assertEquals(1, hostReads.count { call ->
                HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                    .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action is HostAdapterAction.DirectoryManifests
            })
            assertTrue(hostReads.any { call ->
                HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                    .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action is HostAdapterAction.Products
            })
            val afterStatus = onFx { (main.idTabContainer.lookup("#editor-document-status") as Label).text }
            assertFalse(afterStatus.contains("反映基準が未取得"), "全取得後は未取得案内が解消される: $afterStatus")
        }
    }

    @Test fun `lookup専用接続とUNKNOWN保全状態では画面内の全取得ボタンが無効化され新規送信が0件`() {
        for (state in listOf("lookup", "unknown")) withFixture { f ->
            assertIs<StoreResult.Success<*>>(f.service.shops.listStoreResources())
            f.pending(state)
            f.peer.calls.clear()
            withShopEditor(f) { stage, main, editor ->
                val panels = onFx { UploadWorkspacePanels(f.service) { stage } }
                try {
                    awaitCondition { onFx { !panels.operationRunning } }
                    onFx {
                        val syncBtn = assertNotNull(main.actionButtonContainer.lookup("#editor-action-sync-all") as? Button)
                        val uploadBtn = assertNotNull(main.actionButtonContainer.lookup("#editor-action-upload") as? Button)
                        val rightSyncBtn = assertNotNull(panels.serverPane.lookup("#upload-sync-all-shops") as? Button)
                        val rightGuide = assertNotNull(panels.serverPane.lookup("#upload-server-guide") as? Label)
                        assertTrue(syncBtn.isDisabled, "$state では上部全取得ボタンが無効化される")
                        assertTrue(uploadBtn.isDisabled, "$state では上部反映ボタンが無効化される")
                        assertTrue(rightSyncBtn.isDisabled, "$state では右ペイン全取得ボタンが無効化される")
                        assertNotNull((syncBtn.parent.properties["javafx.scene.control.Tooltip"] as? Tooltip)?.text?.takeIf { it.isNotBlank() })
                        assertNotNull((uploadBtn.parent.properties["javafx.scene.control.Tooltip"] as? Tooltip)?.text?.takeIf { it.isNotBlank() })
                        assertNotNull((rightSyncBtn.parent.properties["javafx.scene.control.Tooltip"] as? Tooltip)?.text?.takeIf { it.isNotBlank() })
                        assertTrue(rightGuide.text.contains("新規の取得はできません"), "$state では右ペイン案内も保全状態を示す: ${rightGuide.text}")
                        editor.onSynchronizeAll()
                    }
                    f.service.submitIo {}.get(10, TimeUnit.SECONDS)
                    assertTrue(f.peer.calls.isEmpty(), "$state では新規送信が0件")
                } finally {
                    onFx { panels.dispose() }
                }
            }
        }
    }

    private fun startFx() {
        val latch = CountDownLatch(1)
        try { Platform.startup { Platform.setImplicitExit(false); latch.countDown() } }
        catch (_: IllegalStateException) { Platform.runLater { Platform.setImplicitExit(false); latch.countDown() } }
        check(latch.await(15, TimeUnit.SECONDS))
    }

    private fun awaitCondition(timeoutMillis: Long = 15_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(50)
        }
        fail("条件が期限内に成立しませんでした")
    }

    @Test fun `SAVED後に一覧からMove先だけが欠けても反映確認済みにせず改名pendingを保持する`() =
        missingMoveTarget(0)

    @Test fun `Move先のProducts取得後でも確定直前の一覧から欠けたら改名pendingを保持する`() =
        missingMoveTarget(1)

    private fun missingMoveTarget(readsBeforeMissing: Int) = withRename { f, service ->
        val operation = renamePlan(service)
        val before = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.documents.read()).value
        val pending = before.documents.single { it.key.id == "fixture.pear" }.savedPending
        assertEquals(PendingStoreOperationKind.RENAME, pending?.kind)
        f.peer.hideMovedTargetAfterReads = readsBeforeMissing
        f.peer.calls.clear()
        val completed = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service, service).execute(operation)).value
        assertFalse(completed.complete)
        assertTrue(completed.needsReadback)
        assertNotEquals(SavedUploadState.CONFIRMED, completed.steps.single().state)
        val after = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.documents.read()).value
        assertEquals(before.documents, after.documents)
        assertEquals(pending, after.documents.single { it.key.id == "fixture.pear" }.savedPending)
        assertNotNull(requireNotNull(f.peer.moveProducts)["fixture.pear"])
        assertEquals(1, f.peer.calls.count { it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("edit") })
        val editIndex = f.peer.calls.indexOfFirst { it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("edit") }
        val reads = f.peer.calls.drop(editIndex + 1).filter { it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("read") }
        assertEquals(readsBeforeMissing, reads.size)
        assertTrue(reads.all { call ->
            assertIs<HostAdapterAction.Products>(HostAdapterCodec.decodeRequest(call.second.getValue("request").jsonObject
                .getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).action).ids == listOf("fixture.pear")
        })
        assertIs<StoreResult.Failure>(SavedUploadExecutor(service, service).execute(completed))
        assertEquals(1, f.peer.calls.count { it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("edit") })
    }

    @Test fun `MoveのSAVED後宛先読戻し欠落でUNKNOWN後は別商品操作を送信0件で拒否し元要求から復旧する`() {
        for (viaRestore in listOf(false, true)) withRename { f, service ->
            val itemId = requireNotNull(f.peer.moveProducts).getValue("fixture.apple").definition.itemInternalId
            f.peer.moveProducts!!["fixture.banana"] = HostProductRead("fixture.banana",
                HostDefinition(itemId, purchasePrice = 15), "b".repeat(64), HostCurrentStock(4, 2))
            val operation = renamePlan(service)
            val originalRequest = requireNotNull(operation.steps.single().productRequest)
            f.peer.hideMovedTargetAfterReads = 0
            f.peer.calls.clear()
            val unknown = assertIs<StoreResult.Success<SavedUploadOperation>>(
                SavedUploadExecutor(service, service).execute(operation)).value
            assertFalse(unknown.complete)
            assertTrue(unknown.needsReadback)
            assertEquals(SavedUploadState.UNKNOWN, unknown.steps.single().state)
            val offline = requireNotNull(f.session.offline)
            assertFalse(offline.canExecuteNew(), "未確定後は新規操作受付を閉鎖する")
            assertTrue(offline.hasUnresolvedOriginal, "未確定後はhasUnresolvedOriginalがtrue")
            assertFalse(f.store.isAvailable)
            assertFalse(f.store.isWritable)
            assertTrue(f.store.isConnected, "接続生存表示は維持する")
            assertTrue(f.store.canReconcileProduct(originalRequest, f.peer.binding), "読戻し照合能力は維持する")
            val file = f.session.workspace.resolve("host-original.json")
            val raw = file.readBytes()

            val bananaData = service.shops.createDefault("fixture.banana").apply { purchasePrice = 40 }
            val bananaBody = service.shops.encodeDocument(bananaData)
            val bananaRecord = assertIs<StoreResult.Success<LocalDocumentRecord>>(
                service.shops.updateLocalDocument("fixture.banana") {
                    it.copy(editing = bananaBody, saved = bananaBody, original = bananaBody, baseline = bananaBody, baselineKnown = true)
                }).value
            val otherRequest = HostAdapterRequest(requestId = UUID.randomUUID().toString(),
                worldUuid = f.peer.binding.worldUuid, deadlineEpochMillis = 1,
                action = HostAdapterAction.Edit(listOf(HostProductChange.Save("fixture.banana", "b".repeat(64),
                    HostDefinition(itemId, purchasePrice = 40), HostStockEdit.Unchanged))))
            val otherOperation = SavedUploadOperation(UUID.randomUUID().toString(),
                service.documentSource as EditorDocumentSource.Server,
                listOf(SavedUploadDocument(bananaRecord.key, bananaRecord.revision, bananaBody, false, emptyMap())),
                listOf(SavedUploadTargetVersion(bananaRecord.key, bananaRecord.revision)),
                listOf(SavedUploadStep(bananaRecord.key, bananaBody, bananaBody,
                    productRequest = otherRequest, productBinding = f.peer.binding)))

            f.peer.calls.clear()
            assertIs<StoreResult.Failure>(SavedUploadPlanner(service, service).preview(
                listOf(SavedUploadSelection(bananaRecord.key))))
            assertIs<StoreResult.Failure>(SavedUploadExecutor(service, service).execute(otherOperation))
            assertIs<StoreResult.Failure>(f.store.save(EditorDataDescriptors.shop, "fixture.banana", bananaData))
            assertIs<StoreResult.Failure>(f.shop.upload(otherRequest, binding = f.peer.binding))
            assertFails { ManagedOfflineShopTransport(f.session).execute(otherRequest) }
            assertTrue(f.peer.calls.isEmpty(), "未確定状態での別商品操作は送信0件で拒否する")
            assertContentEquals(raw, file.readBytes(), "元のhost-original.jsonは上書きされない")

            if (viaRestore) {
                service.closeIo()
                f.service.closeIo()
                f.peer.calls.clear()
                val restored = restore(f.profile, file) { f.peer }
                val restoredStore = ManagedEditorDataStore(restored, ManagerCompatibility.Unchecked)
                val restoredService = EditorDataService(restoredStore,
                    f.session.workspace.resolve("move-autosave"),
                    f.session.workspace.resolve("move-documents"),
                    f.session.workspace.resolve("move-local"))
                try {
                    val completed = assertIs<StoreResult.Success<SavedUploadOperation>>(
                        SavedUploadExecutor(restoredService, restoredService).readback(unknown)).value
                    assertTrue(completed.complete)
                    assertEquals(SavedUploadState.CONFIRMED, completed.steps.single().state)
                    assertContentEquals(raw, file.readBytes())
                } finally {
                    restoredService.closeIo()
                    restored.close {}
                }
            } else {
                val completed = assertIs<StoreResult.Success<SavedUploadOperation>>(
                    SavedUploadExecutor(service, service).readback(unknown)).value
                assertTrue(completed.complete)
                assertEquals(SavedUploadState.CONFIRMED, completed.steps.single().state)
                assertContentEquals(raw, file.readBytes())
            }
        }
    }

    @Test fun `複数商品工程の1工程目と2工程目でUNKNOWNになった未確定工程の元要求を保全しreadbackで照合できる`() {
        for (failIndex in listOf(0, 1)) withRename { f, service ->
            val itemId = requireNotNull(f.peer.moveProducts).getValue("fixture.apple").definition.itemInternalId
            f.peer.moveProducts!!["fixture.banana"] = HostProductRead("fixture.banana",
                HostDefinition(itemId, purchasePrice = 15), "b".repeat(64), HostCurrentStock(4, 2))
            val targets = listOf("fixture.apple" to 25L, "fixture.banana" to 35L)
            val inputs = mutableListOf<SavedUploadDocument>()
            val versions = mutableListOf<SavedUploadTargetVersion>()
            val steps = mutableListOf<SavedUploadStep>()
            for ((id, newPrice) in targets) {
                val baseline = requireNotNull(f.peer.moveProducts).getValue(id)
                val beforeBody = service.shops.encodeDocument(ShopEditorStore.mutable(baseline))
                val updated = ShopEditorStore.mutable(baseline).apply { purchasePrice = newPrice }
                val afterBody = service.shops.encodeDocument(updated)
                val record = assertIs<StoreResult.Success<LocalDocumentRecord>>(
                    service.shops.updateLocalDocument(id) {
                        it.copy(editing = afterBody, saved = afterBody, original = afterBody,
                            baseline = beforeBody, baselineKnown = true)
                    }).value
                val request = HostAdapterRequest(requestId = UUID.randomUUID().toString(),
                    worldUuid = f.peer.binding.worldUuid, deadlineEpochMillis = 1,
                    action = HostAdapterAction.Edit(listOf(ShopSavePlan.save(baseline, updated))))
                inputs += SavedUploadDocument(record.key, record.revision, afterBody, false, emptyMap())
                versions += SavedUploadTargetVersion(record.key, record.revision)
                steps += SavedUploadStep(record.key, beforeBody, afterBody,
                    productRequest = request, productBinding = f.peer.binding)
            }
            val operation = SavedUploadOperation(UUID.randomUUID().toString(),
                service.documentSource as EditorDocumentSource.Server, inputs, versions, steps)
            f.peer.hiddenProductId = targets[failIndex].first
            f.peer.calls.clear()

            val result = assertIs<StoreResult.Success<SavedUploadOperation>>(
                SavedUploadExecutor(service, service).execute(operation)).value
            assertFalse(result.complete)
            assertTrue(result.needsReadback)
            val expectedStates = if (failIndex == 0) listOf(SavedUploadState.UNKNOWN, SavedUploadState.READY)
                else listOf(SavedUploadState.CONFIRMED, SavedUploadState.UNKNOWN)
            assertEquals(expectedStates, result.steps.map { it.state })
            assertEquals(failIndex + 1, f.peer.calls.count {
                it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("edit")
            })
            val offline = requireNotNull(f.session.offline)
            val unconfirmedRequest = requireNotNull(steps[failIndex].productRequest)
            assertFalse(offline.canExecuteNew())
            assertTrue(offline.hasUnresolvedOriginal)
            assertFalse(f.store.isAvailable)
            assertFalse(f.store.isWritable)
            assertTrue(offline.matches(unconfirmedRequest), "未確定工程の元要求がhost-original.jsonに保全されている")
            val raw = f.session.workspace.resolve("host-original.json").readBytes()

            val readback = assertIs<StoreResult.Success<SavedUploadOperation>>(
                SavedUploadExecutor(service, service).readback(result)).value
            val expectedAfterReadback = if (failIndex == 0) listOf(SavedUploadState.CONFIRMED, SavedUploadState.READY)
                else listOf(SavedUploadState.CONFIRMED, SavedUploadState.CONFIRMED)
            assertEquals(expectedAfterReadback, readback.steps.map { it.state })
            assertContentEquals(raw, f.session.workspace.resolve("host-original.json").readBytes())
        }
    }

    @Test fun `SAVED後読戻し未確定のまま接続を閉じてもManagedLeaseのcanReleaseはfalseを維持する`() = withFixture(sharedSsh = true) { f ->
        val memory = InMemoryEditorDataStore()
        val item = EditorDataDescriptors.item.createDefault("apple")
        assertIs<StoreResult.Success<Unit>>(memory.save(EditorDataDescriptors.item, item.id, item))
        f.peer.moveProducts = mutableMapOf("fixture.apple" to HostProductRead("fixture.apple",
            HostDefinition(item.internalId.value, purchasePrice = 10), "a".repeat(64), HostCurrentStock(7, 3)))
        f.peer.failEdit = false
        val store = object : EditorDataStore by f.store {
            override fun <T : ManagedData<T, *>> list(descriptor: EditorDataDescriptor<T>): StoreResult<List<StoreResource>> =
                if (descriptor == EditorDataDescriptors.shop) f.store.list(descriptor) else memory.list(descriptor)
            override fun <T : ManagedData<T, *>> load(descriptor: EditorDataDescriptor<T>, id: String): StoreResult<T> =
                if (descriptor == EditorDataDescriptors.shop) f.store.load(descriptor, id) else memory.load(descriptor, id)
        }
        val service = EditorDataService(store, f.session.workspace.resolve("lease-autosave"),
            f.session.workspace.resolve("lease-documents"), f.session.workspace.resolve("lease-local"))
        try {
            val operation = renamePlan(service)
            f.peer.hideMovedTargetAfterReads = 0
            val unknown = assertIs<StoreResult.Success<SavedUploadOperation>>(
                SavedUploadExecutor(service, service).execute(operation)).value
            assertEquals(SavedUploadState.UNKNOWN, unknown.steps.single().state)
            val offline = requireNotNull(f.session.offline)
            assertTrue(offline.hasUnresolvedOriginal)
            f.session.close {}
            val lease = requireNotNull(f.lease)
            lease.writerClosed(offline.hasUnresolvedOriginal)
            assertFalse(lease.canRelease)
        } finally { service.closeIo() }
    }

    @Test fun `SAVED後にconfirmの台帳公開が失敗するとWRITING残留のままセッションを閉鎖しreadbackで復旧する`() = withRename { f, service ->
        val operation = renamePlan(service)
        val originalRequest = requireNotNull(operation.steps.single().productRequest)
        val lockFile = f.session.workspace.resolve("move-documents").resolve(service.documentSource.directory)
            .resolve("publisher.lock").toPath()
        var holdChannel: FileChannel? = null
        var holdLock: FileLock? = null
        try {
            f.peer.onEdit = {
                holdChannel = FileChannel.open(lockFile, StandardOpenOption.WRITE)
                holdLock = holdChannel!!.lock()
            }
            val failed = assertIs<StoreResult.Failure>(SavedUploadExecutor(service, service).execute(operation))
            assertEquals(StoreErrorCode.IO_ERROR, failed.error.code)
        } finally {
            holdLock?.close()
            holdChannel?.close()
        }
        val stored = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.documents.read()).value.uploads.single()
        assertEquals(SavedUploadState.WRITING, stored.steps.single().state)
        val offline = requireNotNull(f.session.offline)
        assertFalse(offline.canExecuteNew())
        assertTrue(offline.hasUnresolvedOriginal)
        assertFalse(f.store.isAvailable)
        assertFalse(f.store.isWritable)
        assertTrue(f.store.isConnected)
        assertTrue(f.store.canReconcileProduct(originalRequest, f.peer.binding))
        val raw = f.session.workspace.resolve("host-original.json").readBytes()
        val recovered = assertIs<StoreResult.Success<SavedUploadOperation>>(
            SavedUploadExecutor(service, service).readback(stored)).value
        assertTrue(recovered.complete)
        assertEquals(SavedUploadState.CONFIRMED, recovered.steps.single().state)
        assertContentEquals(raw, f.session.workspace.resolve("host-original.json").readBytes())
    }

    @Test fun `作用前CONFLICT拒否の後は同一セッションで後続の商品保存を継続できる`() = withRename { f, service ->
        val itemId = requireNotNull(f.peer.moveProducts).getValue("fixture.apple").definition.itemInternalId
        f.peer.moveProducts!!["fixture.banana"] = HostProductRead("fixture.banana",
            HostDefinition(itemId, purchasePrice = 15), "b".repeat(64), HostCurrentStock(4, 2))
        val operation = renamePlan(service)
        val source = requireNotNull(f.peer.moveProducts).getValue("fixture.apple")
        f.peer.moveProducts!![source.id] = source.copy(stock = HostCurrentStock(6, 4))
        val failed = assertIs<StoreResult.Success<SavedUploadOperation>>(
            SavedUploadExecutor(service, service).execute(operation)).value
        assertEquals(SavedUploadState.FAILED, failed.steps.single().state)
        val offline = requireNotNull(f.session.offline)
        assertTrue(offline.canExecuteNew())
        assertFalse(offline.hasUnresolvedOriginal)
        assertTrue(f.store.isAvailable)
        assertTrue(f.store.isWritable)

        val bananaBaseline = assertIs<StoreResult.Success<HostProductRead>>(f.shop.load("fixture.banana")).value
        val updatedBanana = ShopEditorStore.mutable(bananaBaseline).apply { purchasePrice = 42 }
        assertIs<StoreResult.Success<Unit>>(f.shop.save(updatedBanana, bananaBaseline))
        assertEquals(42L, assertIs<StoreResult.Success<HostProductRead>>(f.shop.load("fixture.banana")).value.definition.purchasePrice)
    }

    @Test fun `EditorのID変更と保存から同じHへ基準revisionのMove一件だけを送り新IDで価格在庫を読む`() = withRename { f, service ->
        val operation = renamePlan(service)
        val request = requireNotNull(operation.steps.single().productRequest)
        assertEquals(HostProductChange.Move("fixture.apple", "fixture.pear", "a".repeat(64), 3, null),
            assertIs<HostAdapterAction.Edit>(request.action).products.single())
        assertEquals(request, HostAdapterCodec.decodeRequest(HostAdapterCodec.encodeRequest(request)))
        val encoded = Json.parseToJsonElement(HostAdapterCodec.encodeRequest(request).decodeToString()).jsonObject
        assertEquals(Json.parseToJsonElement("""{
            "type":"io.github.sushiericworkspace.sushiericdatamodel.database.host.HostProductChange.Move",
            "sourceId":"fixture.apple", "targetId":"fixture.pear",
            "sourceHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "sourceRevision":3, "targetRevision":null
        }"""), encoded.getValue("action").jsonObject.getValue("products").jsonArray.single())
        f.peer.calls.clear()
        assertTrue(assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service, service).execute(operation)).value.complete)
        val edits = f.peer.calls.filter { it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("edit") }
        assertEquals(1, edits.size)
        assertEquals(f.peer.session, edits.single().second["sessionId"]?.jsonPrimitive?.content)
        assertEquals(request, HostAdapterCodec.decodeRequest(edits.single().second.getValue("request").jsonObject.getValue("requestJson").jsonPrimitive.content.encodeToByteArray()))
        val read = assertIs<StoreResult.Success<HostProductRead>>(f.shop.load("fixture.pear")).value
        assertEquals(10L, read.definition.purchasePrice)
        assertEquals(HostCurrentStock(7, 1), read.stock)
        assertFalse(requireNotNull(f.peer.moveProducts).containsKey("fixture.apple"))
    }

    @Test fun `Moveの宛先衝突と確認後のstock revision競合で保存削除を送らない`() {
        withRename { f, service ->
            val operation = renamePlan(service)
            val source = requireNotNull(f.peer.moveProducts).getValue("fixture.apple")
            f.peer.moveProducts!!["fixture.pear"] = source.copy(id = "fixture.pear")
            val planner = SavedUploadPlanner(service, service)
            val collision = assertIs<StoreResult.Failure>(planner.preview(
                listOf(SavedUploadSelection(service.shops.documentKey("fixture.pear")))))
            assertEquals(StoreErrorCode.ALREADY_EXISTS, collision.error.code)
            f.peer.calls.clear()
            val failed = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service, service).execute(operation)).value
            assertEquals(SavedUploadState.FAILED, failed.steps.single().state)
            assertTrue(f.peer.calls.none { it.second["request"]?.jsonObject?.get("kind") == JsonPrimitive("edit") })
        }
        withRename { f, service ->
            val operation = renamePlan(service)
            val source = requireNotNull(f.peer.moveProducts).getValue("fixture.apple")
            f.peer.moveProducts!![source.id] = source.copy(stock = HostCurrentStock(6, 4))
            val failed = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service, service).execute(operation)).value
            assertEquals(SavedUploadState.FAILED, failed.steps.single().state)
            assertFalse(f.peer.moveProducts!!.containsKey("fixture.pear"))
            assertEquals(HostCurrentStock(6, 4), f.peer.moveProducts!![source.id]?.stock)
        }
    }

    @Test fun `MoveのUNKNOWNは元ID本文のlookupだけを送り新ID再送やFS改名をしない`() = withRename { f, service ->
        val operation = renamePlan(service)
        val original = requireNotNull(operation.steps.single().productRequest)
        f.peer.dropMoveResponse = true
        val unknown = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service, service).execute(operation)).value
        assertEquals(SavedUploadState.UNKNOWN, unknown.steps.single().state)
        f.peer.calls.clear()
        assertIs<StoreResult.Failure>(SavedUploadExecutor(service, service).execute(unknown))
        val readback = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service, service).readback(unknown)).value
        assertTrue(readback.complete)
        val io = f.peer.calls.filter { it.first == "writer-io" }
        assertEquals(listOf("host-lookup"), io.map { it.second.getValue("request").jsonObject.getValue("action").jsonPrimitive.content })
        assertEquals(original, HostAdapterCodec.decodeRequest(io.single().second.getValue("request").jsonObject.getValue("requestJson").jsonPrimitive.content.encodeToByteArray()))
    }

    private fun withRename(test: (Fixture, EditorDataService) -> Unit) = withFixture { f ->
        val memory = InMemoryEditorDataStore()
        val item = EditorDataDescriptors.item.createDefault("apple")
        assertIs<StoreResult.Success<Unit>>(memory.save(EditorDataDescriptors.item, item.id, item))
        f.peer.moveProducts = mutableMapOf("fixture.apple" to HostProductRead("fixture.apple",
            HostDefinition(item.internalId.value, purchasePrice = 10), "a".repeat(64), HostCurrentStock(7, 3)))
        f.peer.failEdit = false
        val store = object : EditorDataStore by f.store {
            override fun <T : ManagedData<T, *>> list(descriptor: EditorDataDescriptor<T>): StoreResult<List<StoreResource>> =
                if (descriptor == EditorDataDescriptors.shop) f.store.list(descriptor) else memory.list(descriptor)
            override fun <T : ManagedData<T, *>> load(descriptor: EditorDataDescriptor<T>, id: String): StoreResult<T> =
                if (descriptor == EditorDataDescriptors.shop) f.store.load(descriptor, id) else memory.load(descriptor, id)
        }
        val service = EditorDataService(store, f.session.workspace.resolve("move-autosave"),
            f.session.workspace.resolve("move-documents"), f.session.workspace.resolve("move-local"))
        try { test(f, service) } finally { service.closeIo() }
    }

    private fun renamePlan(service: EditorDataService): SavedUploadOperation {
        assertIs<StoreResult.Success<*>>(service.shops.observeStore("fixture.apple"))
        assertEquals(RenameResult.SUCCESS,
            service.shops.rename("fixture.apple", "pear"))
        val data = assertIs<StoreResult.Success<MutableShopProductData>>(
            service.store.load(EditorDataDescriptors.shop, "fixture.pear")).value
        assertIs<StoreResult.Success<Unit>>(service.store.save(EditorDataDescriptors.shop, "fixture.pear", data))
        val planner = SavedUploadPlanner(service, service)
        val preview = assertIs<StoreResult.Success<SavedUploadPreview>>(planner.preview(
            listOf(SavedUploadSelection(service.shops.documentKey("fixture.pear"))))).value
        return assertIs<StoreResult.Success<SavedUploadOperation>>(planner.build(preview, emptyMap(), true)).value
    }

    @Test fun `再生成sessionは保存元台帳と元本文からlookupだけを復元する`() = withFixture { f ->
        val operation = f.pending("closed")
        val file = f.session.workspace.resolve("host-original.json")
        val raw = file.readBytes()
        f.service.closeIo()
        f.peer.calls.clear()
        val restored = restore(f.profile, file) { f.peer }
        val store = ManagedEditorDataStore(restored, ManagerCompatibility.Unchecked)
        val root = f.session.workspace.parentFile.parentFile
        val service = EditorDataService(store, root.resolve("autosave"), root.resolve("documents"), root.resolve("local"))
        try {
            assertEquals(f.session.identity, restored.identity)
            assertEquals(f.service.documentSource, service.documentSource)
            assertEquals(listOf("writer-check", "writer-open"), f.peer.calls.map { it.first })
            assertEquals("lookup", requireNotNull(restored.offline).access)
            assertFalse(store.isWritable)
            assertFalse(store.isAvailable)
            assertTrue(store.canReconcileProduct(f.request, f.peer.binding))
            val completed = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service, service).readback(operation)).value
            assertTrue(completed.complete)
            assertEquals(operation.inputs, completed.inputs)
            assertEquals(f.request, completed.steps.single().productRequest)
            restored.close {}
            assertEquals(listOf("writer-check", "writer-open", "writer-io", "writer-close"), f.peer.calls.map { it.first })
            assertContentEquals(raw, file.readBytes())
            assertIs<StoreResult.Failure>(store.list(EditorDataDescriptors.shop))
            assertFails { ManagedOfflineShopTransport(restored).execute(f.request) }
        } finally { service.closeIo() }
    }

    @Test fun `復元lookupの拒否は元backupとmetadataを保持し編集へ戻さない`() {
        for (code in listOf("WRITER_PENDING", "OWNER_MISMATCH", "STALE_LEASE", "STALE_GENERATION", "STALE_WRITER", "OPERATION_CONFLICT", "LEASE_EXPIRED"))
            withFixture { f ->
                f.pending("closed")
                val file = f.session.workspace.resolve("host-original.json")
                val raw = file.readBytes()
                val pending = f.session.workspace.resolve("shop-pending.json").readBytes()
                f.peer.calls.clear()
                f.peer.failureAction = "writer-check"
                f.peer.failure = SupervisorFailure(code, rejectedBeforeEffect = true)
                assertEquals(code, assertFailsWith<SupervisorFailure> { restore(f.profile, file) { f.peer } }.code)
                assertContentEquals(raw, file.readBytes())
                assertContentEquals(pending, f.session.workspace.resolve("shop-pending.json").readBytes())
                assertTrue(f.peer.calls.none { it.first == "writer-io" || it.first == "recover" || it.first == "lease-check" })
            }
    }

    private fun restore(profile: ManagedProfile, file: java.io.File, connect: () -> SupervisorClient): ManagedSession {
        return ManagedSession.restoreLookup(profile, file, connect)
    }

    @Test fun `新Editor接続は元文書領域だけをlookup専用で開き別backupを拒否する`() = withFixture { f ->
        val pending = f.pending("closed")
        val source = f.service.localService
        val body = requireNotNull(pending.inputs.single().saved)
        val input = assertIs<StoreResult.Success<LocalDocumentRecord>>(source.shops.updateLocalDocument("fixture.apple") {
            it.copy(editing = body, saved = body, original = body)
        }).value
        val operation = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.publish(emptyMap(), emptyList(),
            upload = pending.copy(inputs = listOf(SavedUploadDocument(input.key, input.revision, input.saved, false, emptyMap()))),
            expectedUploadRevision = pending.revision)).value.uploads.single()
        val sourceBackup = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(source.documents.read()).value
        f.service.closeIo()
        f.active = false
        val root = f.session.workspace.parentFile.parentFile
        val local = root.resolve("local").apply { mkdirs() }
        val backup = ManagedLookupBackup(f.session.workspace.resolve("host-original.json"), root.resolve("documents"), local)
        val raw = backup.original.readBytes()
        val connection = ManagedEditorConnection(f.profile, lookupBackup = backup, lookupClient = { f.peer })
        f.peer.calls.clear()
        val service = connection.open()
        try {
            assertEquals(f.service.documentSource, service.documentSource)
            assertEquals(operation, assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.documents.read()).value.uploads.single())
            assertEquals(listOf("writer-check", "writer-open"), f.peer.calls.map { it.first })
            assertFalse(service.sourceStore.isWritable)
            val completed = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service.localService, service).readback(operation)).value
            assertTrue(completed.complete)
            assertEquals(operation.inputs, completed.inputs)
            assertEquals(f.request, completed.steps.single().productRequest)
            assertEquals(sourceBackup, assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.localService.documents.read()).value)
        } finally { service.closeIo(); connection.close() }
        val wrong = root.resolve("wrong-documents").apply { mkdirs() }
        assertFails { ManagedEditorConnection(f.profile, lookupBackup = backup.copy(documents = wrong), lookupClient = { f.peer }).open() }
        assertContentEquals(raw, backup.original.readBytes())
    }

    private fun snapshotDirectory(root: java.io.File): Map<String, ByteArray?> {
        val result = sortedMapOf<String, ByteArray?>()
        if (!root.exists()) return result
        root.walkTopDown().forEach { file ->
            val relative = root.toPath().relativize(file.toPath()).toString().replace('\\', '/')
            if (relative.isNotEmpty()) {
                result[relative] = if (file.isFile) file.readBytes() else null
            }
        }
        return result
    }

    private fun assertDirectoryUnchanged(expected: Map<String, ByteArray?>, root: java.io.File, label: String) {
        val actual = snapshotDirectory(root)
        assertEquals(expected.keys, actual.keys, "$label のファイル・ディレクトリ構成が変わりました")
        for ((path, bytes) in expected) {
            if (bytes == null) assertNull(actual[path], "$label/$path がディレクトリではなくなりました")
            else assertContentEquals(bytes, assertNotNull(actual[path], "$label/$path がファイルではなくなりました"), "$label/$path の内容が変わりました")
        }
    }

    @Test fun `offline領域がない環境でManagedLookupBackupのlocal省略から照合接続を開ける`() = withFixture { f ->
        f.pending("closed")
        f.service.closeIo()
        f.active = false
        val root = f.session.workspace.parentFile.parentFile
        val documentsDir = root.resolve("documents")
        val originalFile = f.session.workspace.resolve("host-original.json")
        assertFalse(root.resolve("offline").exists(), "offlineディレクトリは存在しない")
        assertFalse(f.session.workspace.resolve("offline").exists(), "workspace/offlineは存在しない")

        val connection = ManagedEditorConnection(f.profile,
            lookupBackup = ManagedLookupBackup(originalFile, documentsDir), lookupClient = { f.peer })
        val service = connection.open()
        try {
            assertTrue(service.isLookupOnly)
            assertTrue(service.localService.isLookupOnly)
            assertFalse(service.sourceStore.isWritable)
            assertFalse(f.session.workspace.resolve("offline").exists(), "照合接続を開いてもofflineを作成しない")
        } finally {
            service.closeIo()
            connection.close()
        }
    }

    @Test fun `lookup専用照合の読戻し前後でhost-originalとshop-pendingとdocuments配下が1バイトも変わらない`() {
        for (outcome in listOf(PostgresOfflineLookupOutcome.COMPLETE, PostgresOfflineLookupOutcome.NOT_FOUND)) withFixture { f ->
            val operation = f.pending("closed")
            f.service.closeIo()
            f.active = false
            val root = f.session.workspace.parentFile.parentFile
            val documentsDir = root.resolve("documents")
            val originalFile = f.session.workspace.resolve("host-original.json")
            val pendingFile = f.session.workspace.resolve("shop-pending.json")
            val lockFile = f.session.workspace.resolve("shop-pending.json.lock")
            val originalBefore = originalFile.readBytes()
            val pendingBefore = pendingFile.readBytes()
            val documentsBefore = snapshotDirectory(documentsDir)
            lockFile.delete()
            assertFalse(lockFile.exists(), "照合前に.lockは存在しない")

            f.peer.outcome = outcome
            val connection = ManagedEditorConnection(f.profile,
                lookupBackup = ManagedLookupBackup(originalFile, documentsDir), lookupClient = { f.peer })
            val service = connection.open()
            try {
                // 未初期化カテゴリーへのアクセスや退避要求でも documents/imports 等を作らないこと
                assertIs<StoreResult.Success<*>>(service.localService.items.listStoreResources())
                assertIs<StoreResult.Success<*>>(service.localService.shops.listStoreResources())
                val result = assertIs<StoreResult.Success<SavedUploadOperation>>(
                    SavedUploadExecutor(service, service).readback(operation)).value
                val expectedState = if (outcome == PostgresOfflineLookupOutcome.COMPLETE) SavedUploadState.CONFIRMED else SavedUploadState.UNKNOWN
                assertEquals(expectedState, result.steps.single().state, outcome.name)
            } finally {
                service.closeIo()
                connection.close()
            }
            assertContentEquals(originalBefore, originalFile.readBytes(), "${outcome.name}: host-original.json が変更された")
            assertTrue(pendingFile.isFile, "${outcome.name}: shop-pending.json が削除された")
            assertContentEquals(pendingBefore, pendingFile.readBytes(), "${outcome.name}: shop-pending.json が変更された")
            assertFalse(lockFile.exists(), "${outcome.name}: shop-pending.json.lock が作成された")
            assertDirectoryUnchanged(documentsBefore, documentsDir, "${outcome.name}: autosave/documents")
        }
    }

    @Test fun `同じ入力でlookup専用照合を2回続けて行い2回とも同じ未解決要求で反映確認済みになる`() = withFixture { f ->
        val operation = f.pending("closed")
        f.service.closeIo()
        f.active = false
        val root = f.session.workspace.parentFile.parentFile
        val documentsDir = root.resolve("documents")
        val originalFile = f.session.workspace.resolve("host-original.json")
        val pendingFile = f.session.workspace.resolve("shop-pending.json")
        val originalBefore = originalFile.readBytes()
        val pendingBefore = pendingFile.readBytes()
        val documentsBefore = snapshotDirectory(documentsDir)

        repeat(2) { attempt ->
            val connection = ManagedEditorConnection(f.profile,
                lookupBackup = ManagedLookupBackup(originalFile, documentsDir), lookupClient = { f.peer })
            val service = connection.open()
            try {
                val unresolved = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.documents.read()).value
                    .uploads.filter { !it.complete }
                assertEquals(1, unresolved.size, "${attempt + 1}回目に未解決要求が残っている")
                assertEquals(operation.id, unresolved.single().id)
                val result = assertIs<StoreResult.Success<SavedUploadOperation>>(
                    SavedUploadExecutor(service, service).readback(unresolved.single())).value
                assertTrue(result.complete, "${attempt + 1}回目が完了になる")
                assertEquals(SavedUploadState.CONFIRMED, result.steps.single().state)
                assertEquals("反映確認済み", result.steps.single().state.displayName)
            } finally {
                service.closeIo()
                connection.close()
            }
        }
        assertContentEquals(originalBefore, originalFile.readBytes())
        assertContentEquals(pendingBefore, pendingFile.readBytes())
        assertDirectoryUnchanged(documentsBefore, documentsDir, "2回照合後のautosave/documents")
    }

    @Test fun `保存元がローカルの文書0件状態からでもサーバー作業コピーの未解決要求を照合できる`() = withFixture { f ->
        val operation = f.pending("closed")
        f.service.closeIo()
        f.active = false
        val root = f.session.workspace.parentFile.parentFile
        val documentsDir = root.resolve("documents")
        val originalFile = f.session.workspace.resolve("host-original.json")
        val pendingFile = f.session.workspace.resolve("shop-pending.json")
        val originalBefore = originalFile.readBytes()
        val pendingBefore = pendingFile.readBytes()
        val documentsBefore = snapshotDirectory(documentsDir)

        val connection = ManagedEditorConnection(f.profile,
            lookupBackup = ManagedLookupBackup(originalFile, documentsDir), lookupClient = { f.peer })
        val service = connection.open()
        startFx()
        onFx { EditorSession.notifications.beginSession("test-lookup-complete") }
        var stage: Stage? = null
        var logic: ShopEditorLogic? = null
        try {
            val loaded = onFx {
                val loader = FXMLLoader(javaClass.getResource(AppScreen.BASE.fxml!!))
                val rootNode = loader.load<Parent>()
                val main = loader.getController<MainController>()
                val s = Stage().apply { scene = Scene(rootNode, 1000.0, 750.0); show() }
                val editor = ShopEditorLogic(main, service)
                stage = s
                logic = editor
                editor.setupActions(main.actionButtonContainer)
                editor.start()
                Triple(s, main, editor)
            }
            val (_, main, editor) = loaded
            awaitCondition { onFx { !main.loadingRunning } }
            val dataServiceField = EditorView::class.java.getDeclaredField("dataService").apply { isAccessible = true }
            assertSame(service, onFx { dataServiceField.get(editor) }, "lookup専用接続では初期保存元がサーバー作業コピーになる")
            // 保存元を明示的にローカル（文書0件）へ切り替えてから読戻しを起動する
            onFx {
                EditorView::class.java.getDeclaredMethod("switchSource", EditorDataService::class.java)
                    .apply { isAccessible = true }.invoke(editor, service.localService)
            }
            awaitCondition {
                onFx { !main.loadingRunning && !main.operationRunning && dataServiceField.get(editor) === service.localService }
            }
            service.awaitIo()
            assertTrue(assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.localService.documents.read()).value.documents.isEmpty())

            onFx { editor.onUploadSaved(all = true, readback = true) }

            // 1. 「アップロード要求の選択」ダイアログで対象要求を選び「この要求を確認」を押す
            awaitCondition {
                onFx {
                    val dialogStage = Window.getWindows().toList().filterIsInstance<Stage>()
                        .firstOrNull { it.title == "アップロード要求の選択" } ?: return@onFx false
                    val pane = dialogStage.scene?.root as? DialogPane ?: return@onFx false
                    val combo = pane.content.lookup(".combo-box") as? javafx.scene.control.ComboBox<*> ?: return@onFx false
                    if (combo.items.isEmpty()) return@onFx false
                    combo.selectionModel.selectFirst()
                    val ok = pane.buttonTypes.first { it.buttonData == ButtonBar.ButtonData.OK_DONE }
                    (pane.lookupButton(ok) as Button).fire()
                    true
                }
            }
            // 2. 「結果不明の読戻し」ダイアログで「読戻しで確認」を押す
            awaitCondition {
                onFx {
                    val dialogStage = Window.getWindows().toList().filterIsInstance<Stage>()
                        .firstOrNull { it.title == "結果不明の読戻し" } ?: return@onFx false
                    val pane = dialogStage.scene?.root as? DialogPane ?: return@onFx false
                    val ok = pane.buttonTypes.first { it.buttonData == ButtonBar.ButtonData.OK_DONE }
                    (pane.lookupButton(ok) as Button).fire()
                    true
                }
            }
            // 3. 「アップロード結果」ダイアログに「反映確認済み」が表示される
            var resultText = ""
            awaitCondition {
                onFx {
                    val dialogStage = Window.getWindows().toList().filterIsInstance<Stage>()
                        .firstOrNull { it.title == "アップロード結果" } ?: return@onFx false
                    val pane = dialogStage.scene?.root as? DialogPane ?: return@onFx false
                    resultText = (pane.content as? Label)?.text.orEmpty()
                    val ok = pane.buttonTypes.first()
                    (pane.lookupButton(ok) as Button).fire()
                    true
                }
            }
            assertTrue(resultText.contains("反映確認済み"), "結果ダイアログに反映確認済みが表示されない: $resultText")
            val notices = onFx { EditorSession.notifications.snapshot() }
            assertTrue(notices.any { it.scope.target == operation.id && it.text == "全件の反映を確認しました" },
                "照合COMPLETE時の完了通知がありません: $notices")
            assertTrue(notices.none { it.text.contains("結果不明") || it.text.contains("自動再送しません") },
                "照合COMPLETE時に矛盾する結果不明通知が記録されました: $notices")
            assertEquals(operation.id, assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.documents.read()).value
                .uploads.single { !it.complete }.id)
        } finally {
            logic?.let { editor ->
                val closed = CompletableFuture<Boolean>()
                onFx {
                    Window.getWindows().toList().filterIsInstance<Stage>().filter { it !== stage }.forEach(Stage::close)
                    editor.onClose { closed.complete(it) }
                }
                closed.get(15, TimeUnit.SECONDS)
            }
            stage?.let { s -> onFx { s.close() } }
            onFx { EditorSession.notifications.endSession() }
            service.closeIo()
            connection.close()
        }
        assertContentEquals(originalBefore, originalFile.readBytes())
        assertContentEquals(pendingBefore, pendingFile.readBytes())
        assertDirectoryUnchanged(documentsBefore, documentsDir, "ローカル保存元から照合後のautosave/documents")
    }

    @Test fun `照合中にMod設定を開いた状態でprepareCloseが成功しバックアップへ書き込まない`() = withFixture { f ->
        f.pending("closed")
        f.service.closeIo()
        f.active = false
        val root = f.session.workspace.parentFile.parentFile
        val documentsDir = root.resolve("documents")
        val originalFile = f.session.workspace.resolve("host-original.json")
        val pendingFile = f.session.workspace.resolve("shop-pending.json")
        val originalBefore = originalFile.readBytes()
        val pendingBefore = pendingFile.readBytes()
        val documentsBefore = snapshotDirectory(documentsDir)

        val connection = ManagedEditorConnection(f.profile,
            lookupBackup = ManagedLookupBackup(originalFile, documentsDir), lookupClient = { f.peer })
        val service = connection.open()
        startFx()
        var stage: Stage? = null
        var controller: io.github.sushiericworkspace.sushiericservermanager.feature.modconfig.ModConfigController? = null
        try {
            val loaded = onFx {
                val loader = FXMLLoader(javaClass.getResource(AppScreen.MOD_CONFIG.fxml!!))
                val rootNode = loader.load<Parent>()
                val ctrl = loader.getController<io.github.sushiericworkspace.sushiericservermanager.feature.modconfig.ModConfigController>()
                val s = Stage().apply { scene = Scene(rootNode, 800.0, 600.0); show() }
                stage = s
                controller = ctrl
                ctrl.initData(service)
                s to ctrl
            }
            val (_, ctrl) = loaded
            val contentField = ctrl.javaClass.getDeclaredField("contentArea").apply { isAccessible = true }
            awaitCondition { onFx { ctrl.canClose && (contentField.get(ctrl) as javafx.scene.control.TextArea).isEditable } }
            val closed = CompletableFuture<Boolean>()
            onFx { ctrl.prepareClose { closed.complete(it) } }
            assertTrue(closed.get(15, TimeUnit.SECONDS), "照合中のMod設定prepareCloseが失敗しました")
        } finally {
            controller?.let { ctrl -> onFx { ctrl.dispose() } }
            stage?.let { s -> onFx { s.close() } }
            service.closeIo()
            connection.close()
        }
        assertContentEquals(originalBefore, originalFile.readBytes())
        assertContentEquals(pendingBefore, pendingFile.readBytes())
        assertDirectoryUnchanged(documentsBefore, documentsDir, "Mod設定prepareClose後のautosave/documents")
    }

    @Test fun `localServiceに保存済み文書がある状態で照合してもbackupの親ディレクトリが変わらない`() = withFixture { f ->
        f.pending("closed")
        val localBody = f.service.localService.shops.encodeDocument(f.service.localService.shops.createDefault("fixture.local_apple"))
        assertIs<StoreResult.Success<LocalDocumentRecord>>(f.service.localService.shops.updateLocalDocument("fixture.local_apple") {
            it.copy(editing = localBody, saved = localBody, original = localBody)
        })
        f.service.closeIo()
        f.active = false
        val root = f.session.workspace.parentFile.parentFile
        val backupParent = root.resolve("isolated-backup-parent").apply { mkdirs() }
        val documentsDir = backupParent.resolve("documents")
        root.resolve("documents").copyRecursively(documentsDir)
        val originalFile = f.session.workspace.resolve("host-original.json")
        val pendingFile = f.session.workspace.resolve("shop-pending.json")
        val lockFile = f.session.workspace.resolve("shop-pending.json.lock")
        lockFile.delete()
        val originalBefore = originalFile.readBytes()
        val pendingBefore = pendingFile.readBytes()
        val parentBefore = snapshotDirectory(backupParent)

        val connection = ManagedEditorConnection(f.profile,
            lookupBackup = ManagedLookupBackup(originalFile, documentsDir), lookupClient = { f.peer })
        val service = connection.open()
        try {
            // localService の保存済み文書を復号しても backup.documents.parentFile へ document-codec を作らないこと
            val observed = assertIs<StoreResult.Success<Pair<MutableShopProductData, LocalDocumentRecord>>>(
                service.localService.shops.observeStore("fixture.local_apple")).value
            assertEquals("fixture.local_apple", observed.first.id)
            // 送信予約の保存・削除と 0 引数 reconcile() が照合専用では拒否されること
            assertIs<StoreResult.Failure>(UploadPlanService(service).save(UploadPlan(service.documentSource as EditorDocumentSource.Server)))
            assertFailsWith<IllegalStateException> { requireNotNull(service.sourceStore.shopProducts).reconcile() }
        } finally {
            service.closeIo()
            connection.close()
        }
        assertContentEquals(originalBefore, originalFile.readBytes())
        assertContentEquals(pendingBefore, pendingFile.readBytes())
        assertFalse(lockFile.exists(), "0引数reconcile拒否時に.lockを作成しない")
        assertDirectoryUnchanged(parentBefore, backupParent, "localService復号後のbackup.documents.parentFile")
    }

    @Test fun `Pが別TOKENを拒否しcheckの別bindingも公開しない`() = withFixture { f ->
        f.pending("closed")
        val file = f.session.workspace.resolve("host-original.json")
        val raw = file.readBytes()
        f.peer.calls.clear()
        assertEquals("STALE_LEASE", assertFailsWith<SupervisorFailure> {
            restore(f.profile.copy(leaseId = "other-lease"), file) { f.peer }
        }.code)
        f.peer.bad = "binding"
        assertFailsWith<IllegalArgumentException> { restore(f.profile, file) { f.peer } }
        assertTrue(f.peer.calls.all { it.first == "writer-check" })
        assertContentEquals(raw, file.readBytes())
    }

    @Test fun `Darwinの別volumeとFILEIDと旧deviceは元session復元前に拒否する`() = withFixture { f ->
        f.pending("closed")
        val file = f.session.workspace.resolve("host-original.json")
        val raw = file.readBytes()
        val pending = f.session.workspace.resolve("shop-pending.json").readBytes()
        val saved = Json.parseToJsonElement(raw.decodeToString()).jsonObject
        val binding = saved.getValue("binding").jsonObject
        val original = binding.getValue("worldIdentity").jsonPrimitive.content
        assertEquals("darwin-file-v1:12345678-1234-4234-8234-123456789abc:18446744073709551615", original)
        for (identity in listOf(
            original.replace("12345678-1234-4234-8234-123456789abc", "22345678-1234-4234-8234-123456789abc"),
            original.replace("18446744073709551615", "18446744073709551614"), "(dev=16777220,ino=123)")) {
            file.writeText(JsonObject(saved + ("binding" to JsonObject(binding + ("worldIdentity" to JsonPrimitive(identity))))).toString())
            val changed = file.readBytes()
            f.peer.calls.clear()
            assertFailsWith<IllegalArgumentException> { restore(f.profile, file) { f.peer } }
            assertTrue(f.peer.calls.all { it.first == "writer-check" })
            assertContentEquals(changed, file.readBytes())
            assertContentEquals(pending, f.session.workspace.resolve("shop-pending.json").readBytes())
        }
        file.writeBytes(raw)
    }

    @Test fun `改変metadataと別profileをP接続前に拒否する`() = withFixture { f ->
        f.pending("closed")
        val file = f.session.workspace.resolve("host-original.json")
        val raw = file.readBytes()
        val saved = Json.parseToJsonElement(raw.decodeToString()).jsonObject
        for (field in listOf("sessionId", "requestJson", "requestBodySha256", "requestSha256", "binding")) {
            val value = if (field == "binding") JsonObject(saved.getValue(field).jsonObject + ("worldUuid" to JsonPrimitive(UUID.randomUUID().toString())))
                else JsonPrimitive(if (field == "sessionId") UUID.randomUUID().toString() else "changed")
            file.writeText(JsonObject(saved + (field to value)).toString())
            var connected = false
            assertFailsWith<IllegalArgumentException> { restore(f.profile, file) { connected = true; f.peer } }
            assertFalse(connected, field)
        }
        file.writeBytes(raw)
        for (profile in listOf(f.profile.copy(instanceId = "other-instance"), f.profile.copy(epoch = 2),
            f.profile.copy(fixedBinding = buildJsonObject { put("expectedGeneration", UUID.randomUUID().toString()) }),
            f.profile.copy(target = (f.profile.target as ManagedTarget.Local).copy(root = file.toPath().toAbsolutePath())))) {
            var connected = false
            assertFailsWith<IllegalArgumentException> { restore(profile, file) { connected = true; f.peer } }
            assertFalse(connected)
        }
        assertContentEquals(raw, file.readBytes())
    }

    @Test fun `再生成lookupの非COMPLETEは元台帳と方針とpendingを保持する`() {
        for (outcome in PostgresOfflineLookupOutcome.entries.filter { it != PostgresOfflineLookupOutcome.COMPLETE }) withFixture { f ->
            val operation = f.pending("closed")
            val raw = f.session.workspace.resolve("host-original.json").readBytes()
            val pending = f.session.workspace.resolve("shop-pending.json").readBytes()
            f.service.closeIo()
            val session = restore(f.profile, f.session.workspace.resolve("host-original.json")) { f.peer }
            val root = f.session.workspace.parentFile.parentFile
            val service = EditorDataService(ManagedEditorDataStore(session, ManagerCompatibility.Unchecked), root.resolve("autosave"), root.resolve("documents"), root.resolve("local"))
            try {
                f.peer.outcome = outcome
                val result = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(service, service).readback(operation)).value
                assertEquals(SavedUploadState.UNKNOWN, result.steps.single().state)
                assertEquals(operation.inputs, result.inputs)
                assertEquals(operation.steps.single().productRequest, result.steps.single().productRequest)
                assertContentEquals(raw, f.session.workspace.resolve("host-original.json").readBytes())
                assertContentEquals(pending, f.session.workspace.resolve("shop-pending.json").readBytes())
            } finally { service.closeIo() }
        }
    }

    internal fun restoredSsh(profile: ConnectionProfile, root: Path) {
        val f = Fixture(root, false) { client -> ManagedTarget.Ssh(profile, "test-owner", client) }
        try {
            f.pending("closed")
            f.service.closeIo()
            f.peer.calls.clear()
            val session = restore(f.profile, f.session.workspace.resolve("host-original.json")) { f.peer }
            assertEquals(listOf("writer-open", "writer-check"), f.peer.calls.map { it.first })
            assertEquals(JsonPrimitive("test-owner"), f.peer.calls.first().second["owner"])
            assertFalse(f.peer.calls.first().second.containsKey("pid"))
            val transport = ManagedOfflineShopTransport(session)
            assertFalse(transport.canExecuteNew())
            assertEquals(HostAdapterStatus.SUCCESS, transport.reconcile(f.request).status)
            session.close {}
            assertEquals(listOf("writer-open", "writer-check", "writer-io", "writer-close"), f.peer.calls.map { it.first })
        } finally { f.service.closeIo() }
    }

    @Test fun `各lookup接続状態でCOMPLETEだけを元product stepの証拠にし新Readを送らない`() {
        for (state in listOf("lookup", "unknown", "closed")) withFixture { f ->
            val operation = f.pending(state)
            f.peer.calls.clear()
            val result = assertIs<StoreResult.Success<SavedUploadOperation>>(
                UploadPlanExecution(f.service).readback(UploadPlanGroup("original", "fixture", emptyList(), operationId = operation.id)))
            assertTrue(result.value.complete, state)
            assertEquals(SavedUploadState.CONFIRMED, result.value.steps.single().state)
            assertEquals(listOf("writer-open", "writer-io"), f.peer.calls.map { it.first })
            assertEquals("lookup", f.peer.calls.first().second["intent"]?.jsonPrimitive?.content)
            assertEquals("host-lookup", f.peer.calls.last().second["request"]?.jsonObject?.get("action")?.jsonPrimitive?.content)
            assertFalse(f.store.isAvailable)
            assertFalse(f.store.isWritable)
            assertTrue(f.session.workspace.resolve("host-original.json").isFile)
            assertFalse(f.session.workspace.resolve("shop-pending.json").exists())
            assertTrue(f.service.shops.localDocuments() is StoreResult.Success)
            f.assertNewOperationsDenied()
        }
    }

    @Test fun `非COMPLETEと証拠不正は元本文pendingと台帳を保全する`() {
        for (outcome in PostgresOfflineLookupOutcome.entries.filter { it != PostgresOfflineLookupOutcome.COMPLETE })
            withFixture { f ->
                val operation = f.pending("unknown")
                val raw = f.session.workspace.resolve("host-original.json").readBytes()
                f.peer.outcome = outcome
                val result = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(f.service, f.service).readback(operation))
                assertEquals(SavedUploadState.UNKNOWN, result.value.steps.single().state, outcome.name)
                assertContentEquals(raw, f.session.workspace.resolve("host-original.json").readBytes())
                assertTrue(f.session.workspace.resolve("shop-pending.json").isFile)
                f.assertNewOperationsDenied()
            }
        for (bad in listOf("hash", "body", "journal", "marker", "binding")) withFixture { f ->
            val operation = f.pending("closed")
            f.peer.bad = bad
            val result = SavedUploadExecutor(f.service, f.service).readback(operation)
            if (result is StoreResult.Success) assertEquals(SavedUploadState.UNKNOWN, result.value.steps.single().state)
            assertTrue(f.session.workspace.resolve("shop-pending.json").isFile)
            assertFalse(f.store.isWritable)
            if (bad == "binding") {
                assertFalse(f.store.canReconcileProduct(f.request, f.peer.binding))
                assertEquals("writer-open", f.peer.calls.last().first)
            }
        }
    }

    @Test fun `複合operationは元productだけを確認し他stepをUNKNOWNに保つ`() = withFixture { f ->
        val operation = f.pending("unknown", compound = true)
        f.peer.calls.clear()
        val result = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(f.service, f.service).readback(operation)).value
        assertEquals(listOf(SavedUploadState.CONFIRMED, SavedUploadState.UNKNOWN), result.steps.map { it.state })
        assertFalse(result.complete)
        assertEquals(1, f.peer.calls.count { it.first == "writer-io" })
        assertEquals("host-lookup", f.peer.calls.last().second["request"]?.jsonObject?.get("action")?.jsonPrimitive?.content)
    }

    @Test fun `元metadataのない要求や別bindingは照合も新規保存も送信しない`() = withFixture { f ->
        f.pending("unknown")
        f.peer.calls.clear()
        val changed = f.request.copy(requestId = UUID.randomUUID().toString())
        f.store.prepareProductReconcile(changed, f.peer.binding)
        assertFalse(f.store.canReconcileProduct(changed, f.peer.binding))
        assertIs<StoreResult.Failure>(f.shop.upload(changed, reconcile = true, binding = f.peer.binding))
        f.store.prepareProductReconcile(f.request, f.peer.binding.copy(worldIdentity = "other"))
        assertTrue(f.peer.calls.isEmpty())
    }

    @Test fun `同じHで複数保存し価格変更はstock Unchangedのまま送る`() = withFixture { f ->
        f.peer.failEdit = false
        val original = assertIs<StoreResult.Success<HostProductRead>>(f.shop.load("fixture.apple")).value
        repeat(2) { index ->
            val data = io.github.sushiericworkspace.sushiericservermanager.editor.shop.ShopEditorStore.mutable(original)
                .apply { purchasePrice = 20L + index }
            assertIs<StoreResult.Success<Unit>>(f.shop.save(data, original))
        }
        val edits = f.peer.calls.filter { it.first == "writer-io" }.mapNotNull {
            it.second["request"]?.jsonObject?.get("requestJson")?.jsonPrimitive?.content
        }.map { HostAdapterCodec.decodeRequest(it.encodeToByteArray()) }.filter { it.action is HostAdapterAction.Edit }
        assertEquals(2, edits.size)
        assertTrue(edits.all { ((it.action as HostAdapterAction.Edit).products.single() as HostProductChange.Save).stock == HostStockEdit.Unchanged })
        assertEquals(1, f.peer.calls.count { it.first == "writer-open" })
        assertFalse(f.peer.calls.any { it.first.startsWith("monitor-") })
        assertTrue(f.store.isWritable)
    }

    @Test fun `保存価格31と取得基準22の単件反映は予約なしでfake Pまで到達する`() = withFixture { f ->
        f.peer.failEdit = false
        val item = f.service.items.createDefault("apple")
        f.peer.bootstrapItems = mapOf("apple.yml" to f.service.items.encodeDocument(item))
        f.peer.product = f.peer.product.copy(definition = f.peer.product.definition.copy(purchasePrice = 22, itemInternalId = item.internalId.value))
        val access = f.service.shops
        val initial = assertIs<StoreResult.Success<Pair<MutableShopProductData, LocalDocumentRecord>>>(
            access.observeStore("fixture.apple")).value
        val saved = assertIs<StoreResult.Success<LocalDocumentRecord>>(access.saveLocalDocument("fixture.apple",
            initial.first.apply { purchasePrice = 31 }, emptyMap(),
            versions = mapOf("fixture.apple" to LocalDocumentVersion(initial.second.key, initial.second.revision)))).value
        assertEquals(true, saved.unreflected); assertFalse(saved.unsaved)
        val planner = SavedUploadPlanner(f.service, f.service)
        val prepared = planner.preview(listOf(SavedUploadSelection(saved.key)))
        val preview = assertIs<StoreResult.Success<SavedUploadPreview>>(prepared, prepared.toString()).value
        val built = planner.build(preview, emptyMap())
        val operation = assertIs<StoreResult.Success<SavedUploadOperation>>(built, built.toString()).value
        val request = assertNotNull(operation.steps.single().productRequest)
        val change = assertIs<HostProductChange.Save>((request.action as HostAdapterAction.Edit).products.single())
        assertEquals(31L, change.definition.purchasePrice)
        assertEquals(HostStockEdit.Unchanged, change.stock)
        assertEquals(22L, f.peer.product.definition.purchasePrice)
        assertTrue(f.peer.calls.none { it.first == "writer-io" && it.second["request"]?.jsonObject?.get("action") == JsonPrimitive("host-edit") })
        val result = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(f.service, f.service).execute(operation)).value
        assertTrue(result.complete)
        val after = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.documents.single { it.key == saved.key }
        assertEquals(false, after.unreflected)
        assertEquals(31L, f.peer.product.definition.purchasePrice)
        assertEquals(HostCurrentStock(7, 3), f.peer.product.stock)
        assertTrue(assertIs<StoreResult.Success<UploadPlan>>(UploadPlanService(f.service).read()).value.groups.isEmpty())
    }

    @Test fun `元要求のdeadlineとraw本文をlookupへ維持しhash用途を分ける`() = withFixture { f ->
        val operation = f.pending("unknown")
        val before = Json.parseToJsonElement(f.session.workspace.resolve("host-original.json").readText()).jsonObject
        assertNotEquals(before["requestBodySha256"], before["requestSha256"])
        SavedUploadExecutor(f.service, f.service).readback(operation)
        val lookup = f.peer.calls.last { it.first == "writer-io" }.second.getValue("request").jsonObject
        assertEquals(before["requestJson"], lookup["requestJson"])
        assertEquals(1L, HostAdapterCodec.decodeRequest(lookup.getValue("requestJson").jsonPrimitive.content.encodeToByteArray()).deadlineEpochMillis)
    }

    @Test fun `停止中bootstrapの保護pathと汎用更新および監視queueはPへ送らない`() = withFixture { f ->
        f.peer.calls.clear()
        for ((action, path) in listOf("read" to "shop_data/fixture/apple.yml", "list" to "shop_history", "read" to "shop_history/file",
            "read" to "player_data/file", "server-read" to "usercache.json", "write" to "config.yml", "delete" to "config.yml")) {
            assertFails { f.session.io(buildJsonObject { put("action", action); put("path", path) }) }
        }
        val executor = java.util.concurrent.Executor { it.run() }
        assertFalse(f.session.enqueueIo(buildJsonObject { put("action", "api") }, executor, {}, {}))
        assertTrue(f.peer.calls.isEmpty())
    }

    @Test fun `lease失効中は元metadataがあっても照合しない`() = withFixture { f ->
        val operation = f.pending("unknown")
        f.peer.calls.clear()
        f.active = false
        assertIs<StoreResult.Failure>(SavedUploadExecutor(f.service, f.service).readback(operation))
        assertFalse(f.store.canReconcileProduct(f.request, f.peer.binding))
        assertTrue(f.peer.calls.isEmpty())
        assertTrue(f.session.workspace.resolve("shop-pending.json").isFile)
    }

    @Test fun `別の台帳ownerが予約中ならlookup attachより前に停止する`() = withFixture { f ->
        val operation = f.pending("unknown")
        f.peer.calls.clear()
        assertIs<StoreResult.Success<Unit>>(f.service.documents.reserve("other-owner", operation.targetRevisions.associate { it.key to it.revision }))
        try {
            assertIs<StoreResult.Failure>(SavedUploadExecutor(f.service, f.service).readback(operation))
            assertTrue(f.peer.calls.isEmpty())
            assertTrue(f.session.workspace.resolve("shop-pending.json").isFile)
        } finally { f.service.documents.release("other-owner") }
    }

    @Test fun `完了した過大Readを作用前拒否と偽らず次の新規要求を許す`() = withFixture { f ->
        f.peer.oversizeRead = true
        val request = f.request.copy(action = HostAdapterAction.Products(listOf("fixture.apple")))
        val response = ManagedOfflineShopTransport(f.session).execute(request)
        assertEquals(HostAdapterStatus.REJECTED, response.status)
        assertEquals("RESPONSE_TOO_LARGE", response.code)
        assertFalse(response.rejectedBeforeEffect)
        assertTrue(f.store.isWritable)
        f.peer.oversizeRead = false
        assertIs<StoreResult.Success<HostProductRead>>(f.shop.load("fixture.apple"))
    }

    @Test fun `shop一覧をPのlistから走査し内容は型付きH Readだけで取得する`() = withFixture { f ->
        f.peer.calls.clear()
        val resources = assertIs<StoreResult.Success<List<StoreResource>>>(f.store.list(EditorDataDescriptors.shop)).value
        assertEquals(listOf("fixture.apple", "fixture.nested.pear"), resources.map { it.id })
        assertEquals(listOf("shop_data", "shop_data/fixture", "shop_data/fixture/nested"),
            f.peer.calls.map { it.second.getValue("request").jsonObject.getValue("path").jsonPrimitive.content })
        val directories = assertIs<StoreResult.Success<List<String>>>(f.store.listDirectories(EditorDataDescriptors.shop)).value
        assertEquals(listOf("fixture", "fixture.nested"), directories)
        val entries = assertIs<StoreResult.Success<List<StorePathEntry>>>(f.store.listPath("shop_data/fixture")).value
        assertEquals(listOf(StorePathEntry("apple.yml", false), StorePathEntry("nested", true)), entries)
        resources.forEach { resource ->
            assertEquals(resource.id, assertIs<StoreResult.Success<io.github.sushiericworkspace.sushiericdatamodel.data.shop.model.mutable.MutableShopProductData>>(
                f.store.load(EditorDataDescriptors.shop, resource.id)).value.id)
        }
        val requests = f.peer.calls.map { it.second.getValue("request").jsonObject }
        assertEquals(2, requests.count { it["action"] == JsonPrimitive("host") && it["kind"] == JsonPrimitive("read") })
        assertTrue(requests.all { it["action"]?.jsonPrimitive?.content in setOf("list", "host") })
        assertFalse(f.peer.calls.any { it.first.startsWith("monitor-") })
    }

    @Test fun `lookup UNKNOWN CLOSEDのshop一覧とFS内容取得や更新はPへ送らない`() {
        for (state in listOf("lookup", "unknown", "closed")) withFixture { f ->
            f.pending(state)
            f.peer.calls.clear()
            assertIs<StoreResult.Failure>(f.store.list(EditorDataDescriptors.shop))
            assertIs<StoreResult.Failure>(f.store.listDirectories(EditorDataDescriptors.shop))
            assertIs<StoreResult.Failure>(f.store.listPath("shop_data/fixture"))
            assertIs<StoreResult.Failure>(f.store.readText("shop_data/fixture/apple.yml"))
            assertIs<StoreResult.Failure>(f.store.writeText("shop_data/fixture/apple.yml", "forbidden"))
            assertTrue(f.peer.calls.isEmpty(), state)
        }
    }

    @Test fun `CLOSINGと無効なshop pathからlistを送らずFS内容取得や更新も許さない`() = withFixture { f ->
        f.peer.calls.clear()
        for (path in listOf("shop_data/fixture.nested", "shop_data//fixture", "shop_data/fixture/..", "shop_data/../config", "shop_database"))
            assertFails { f.session.io(buildJsonObject { put("action", "list"); put("path", path) }) }
        assertIs<StoreResult.Failure>(f.store.readText("shop_data/fixture/apple.yml"))
        assertIs<StoreResult.Failure>(f.store.writeText("shop_data/fixture/apple.yml", "forbidden"))
        assertTrue(f.peer.calls.isEmpty())
        f.peer.onClose = {
            val count = f.peer.calls.size
            assertIs<StoreResult.Failure>(f.store.list(EditorDataDescriptors.shop))
            assertIs<StoreResult.Failure>(f.store.listDirectories(EditorDataDescriptors.shop))
            assertEquals(count, f.peer.calls.size)
        }
        f.session.close {}
    }

    @Test fun `shop子directoryのlist失敗を部分一覧の成功にしない`() = withFixture { f ->
        f.peer.listFailurePath = "shop_data/fixture/nested"
        f.peer.calls.clear()
        assertIs<StoreResult.Failure>(f.store.list(EditorDataDescriptors.shop))
        assertTrue(f.peer.calls.all { it.second.getValue("request").jsonObject["action"] == JsonPrimitive("list") })
    }

    @Test fun `共有SSH clientのattach後も貸出journalとtickと元要求再照合を継続する`() = withFixture(sharedSsh = true) { f ->
        f.peer.failEdit = false
        assertIs<StoreResult.Success<Unit>>(f.shop.upload(f.request, binding = f.peer.binding))
        repeat(2) {
            f.store.prepareProductReconcile(f.request, f.peer.binding)
            requireNotNull(f.lease).tick()
            assertEquals(ManagedLease.State.ACTIVE, f.lease.state)
            assertTrue(f.store.canReconcileProduct(f.request, f.peer.binding))
            assertIs<StoreResult.Success<Unit>>(f.shop.upload(f.request, reconcile = true, binding = f.peer.binding))
        }
        assertEquals(0, f.freshClients)
        val process = f.processes.single()
        assertTrue(process.isAlive)
        assertEquals(2, process.commands.count { it == "renew" })
        assertEquals(2, process.commands.count { it == "journal" })
        assertEquals(2, process.commands.count { it == "finish" })
        f.session.close {}
        assertFalse(process.binding)
        assertTrue(process.isAlive, "共有controlはwriter-closeで終了しない")
        requireNotNull(f.lease).tick()
    }

    @Test fun `bootstrapとcheckの通信失敗は能力を閉じ元metadataと未送信pendingを保全する`() {
        for (action in listOf("list", "writer-check"))
            for (error in listOf(java.io.EOFException("切断"), SupervisorFailure("RESULT_UNKNOWN"), IllegalStateException("終了済みclient")))
                withFixture { f ->
                    f.peer.failEdit = false
                    assertIs<StoreResult.Success<Unit>>(f.shop.upload(f.request, binding = f.peer.binding))
                    val original = f.session.workspace.resolve("host-original.json").readBytes()
                    f.peer.failureAction = action
                    f.peer.failure = error
                    if (action == "list") assertIs<StoreResult.Failure>(f.store.list(EditorDataDescriptors.shop))
                    else assertFails { requireNotNull(f.session.offline).checkOriginal(f.request) }
                    assertFalse(f.store.isWritable)
                    assertFalse(f.store.canReconcileProduct(f.request, f.peer.binding))
                    assertEquals("UNKNOWN", requireNotNull(f.session.offline).resourceState)
                    val count = f.peer.calls.size
                    assertIs<StoreResult.Failure>(f.shop.upload(f.request.copy(requestId = UUID.randomUUID().toString()), binding = f.peer.binding))
                    assertFails { f.shop.prepareUpload(f.request.action as HostAdapterAction.Edit) }
                    assertEquals(count, f.peer.calls.size)
                    assertContentEquals(original, f.session.workspace.resolve("host-original.json").readBytes())
                    assertFalse(f.session.workspace.resolve("shop-pending.json").exists())
                    f.peer.failureAction = null
                    f.store.prepareProductReconcile(f.request, f.peer.binding)
                    assertTrue(f.store.canReconcileProduct(f.request, f.peer.binding))
                    assertFalse(f.store.isWritable)
                    assertIs<StoreResult.Success<Unit>>(f.shop.upload(f.request, reconcile = true, binding = f.peer.binding))
                }
    }

    @Test fun `bootstrap切断後に初回の未送信要求をpendingや元metadataとして作らない`() = withFixture { f ->
        f.peer.failureAction = "list"
        f.peer.failure = java.io.EOFException("切断")
        assertIs<StoreResult.Failure>(f.store.list(EditorDataDescriptors.shop))
        assertFalse(f.store.isWritable)
        val count = f.peer.calls.size
        assertIs<StoreResult.Failure>(f.shop.upload(f.request, binding = f.peer.binding))
        assertFalse(f.session.workspace.resolve("shop-pending.json").exists())
        assertFalse(f.session.workspace.resolve("host-original.json").exists())
        assertEquals(count, f.peer.calls.size)
    }

    @Test fun `bootstrapの既知の作用前拒否では接続と元要求照合能力を維持する`() = withFixture { f ->
        f.peer.failEdit = false
        assertIs<StoreResult.Success<Unit>>(f.shop.upload(f.request, binding = f.peer.binding))
        f.peer.failureAction = "list"
        f.peer.failure = SupervisorFailure("PATH_DENIED", rejectedBeforeEffect = true)
        assertIs<StoreResult.Failure>(f.store.list(EditorDataDescriptors.shop))
        assertTrue(f.store.isWritable)
        assertTrue(f.store.canReconcileProduct(f.request, f.peer.binding))
        assertFalse(f.session.workspace.resolve("shop-pending.json").exists())
    }

    @Test fun `lookup後のH CLOSEDでもwriter-closeでbindingを解放し所有fresh clientを終了する`() {
        for (outcome in listOf(PostgresOfflineLookupOutcome.COMPLETE, PostgresOfflineLookupOutcome.NOT_FOUND)) withFixture { f ->
            f.peer.failEdit = false
            assertIs<StoreResult.Success<Unit>>(f.shop.upload(f.request, binding = f.peer.binding))
            f.session.holdUnknown()
            f.reconnectWithSsh = true
            f.peer.outcome = outcome
            f.store.prepareProductReconcile(f.request, f.peer.binding)
            val process = f.processes.single()
            f.shop.upload(f.request, reconcile = true, binding = f.peer.binding)
            assertEquals("CLOSED", requireNotNull(f.session.offline).resourceState)
            f.session.close {}
            assertEquals(1, f.peer.calls.count { it.first == "writer-close" })
            assertFalse(process.binding)
            assertEquals(1, process.commands.count { it == "finish-client" })
            assertFalse(process.isAlive)
            f.session.close {}
            assertEquals(1, f.peer.calls.count { it.first == "writer-close" })
            assertTrue(f.session.workspace.resolve("host-original.json").isFile)
        }
    }

    @Test fun `H資源終了だけではwriter終了を証明せず閉門失敗を保持する`() = withFixture { f ->
        f.peer.closeGate = "UNKNOWN"
        assertFailsWith<IllegalStateException> { f.session.close {} }
        f.peer.closeGate = "CLOSED"
        f.session.close {}
    }

    @Test fun `ShopSaveSessionのpendingが残るとHの正常終端後も返却を保留する`() = withFixture(sharedSsh = true) { f ->
        val offline = requireNotNull(f.session.offline)
        assertFalse(offline.hasUnresolvedOriginal)
        f.session.workspace.resolve("shop-pending.json").writeText(buildJsonObject {
            put("storageContractVersion", 2)
            put("binding", Json.parseToJsonElement(Json.encodeToString(PostgresRunBinding.serializer(), f.peer.binding)))
            put("request", Json.parseToJsonElement(HostAdapterCodec.encodeRequest(f.request).decodeToString()))
        }.toString())
        assertTrue(offline.hasUnresolvedOriginal)
        assertFalse(offline.canExecuteNew())
        assertFalse(f.store.isAvailable)
        assertFalse(f.store.isWritable)
        assertFails { ManagedOfflineShopTransport(f.session).execute(f.request.copy(requestId = UUID.randomUUID().toString())) }
        f.session.close {}
        val lease = requireNotNull(f.lease)
        lease.writerClosed(offline.hasUnresolvedOriginal)
        assertFalse(lease.canRelease)
        assertTrue(f.session.workspace.resolve("shop-pending.json").isFile)
    }

    @Test fun `同じHの価格反映を2回確認してもAppFrameが通信切断を通知しない`() = withFixture { f ->
        f.peer.failEdit = false
        withFrame(f) { frame ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                for (price in listOf(22L, 31L)) {
                    val baseline = assertIs<StoreResult.Success<HostProductRead>>(f.shop.load("fixture.apple")).value
                    val before = f.service.shops.encodeDocument(ShopEditorStore.mutable(baseline))
                    val data = ShopEditorStore.mutable(baseline).apply { purchasePrice = price }
                    val body = f.service.shops.encodeDocument(data)
                    val record = assertIs<StoreResult.Success<LocalDocumentRecord>>(f.service.shops.updateLocalDocument(data.id) {
                        it.copy(editing = body, original = body, saved = body, baseline = before, baselineKnown = true)
                    }).value
                    val request = f.request.copy(requestId = UUID.randomUUID().toString(),
                        action = HostAdapterAction.Edit(listOf(ShopSavePlan.save(baseline, data))))
                    val operation = SavedUploadOperation(UUID.randomUUID().toString(), f.service.documentSource as EditorDocumentSource.Server,
                        listOf(SavedUploadDocument(record.key, record.revision, body, false, emptyMap())),
                        listOf(SavedUploadTargetVersion(record.key, record.revision)),
                        listOf(SavedUploadStep(record.key, before, body, productRequest = request, productBinding = f.peer.binding)))
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    f.peer.onEdit = { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
                    val progress = onFx { SavedUploadProgress(null).also { it.attach(operation) } }
                    val future = worker.submit<StoreResult<SavedUploadOperation>> {
                        SavedUploadExecutor(f.service, f.service).execute(operation)
                    }
                    try {
                        assertTrue(entered.await(10, TimeUnit.SECONDS))
                        assertFalse(f.store.isAvailable)
                        assertFalse(f.store.isWritable)
                        assertTrue(f.session.workspace.resolve("host-original.json").isFile)
                        assertTrue(f.session.workspace.resolve("shop-pending.json").isFile)
                        assertFails { ManagedOfflineShopTransport(f.session).execute(request.copy(requestId = UUID.randomUUID().toString())) }
                        onFx {
                            updateFrame(frame)
                            assertTrue(EditorSession.notifications.snapshot().none {
                                it.scope.target == operation.id && it.text.contains("通信が切断")
                            })
                        }
                    } finally { release.countDown() }
                    val completed = assertIs<StoreResult.Success<SavedUploadOperation>>(future.get(20, TimeUnit.SECONDS)).value
                    assertTrue(completed.complete)
                    assertEquals(SavedUploadState.CONFIRMED, completed.steps.single().state)
                    val snapshot = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
                    onFx {
                        progress.finish(snapshot.uploads)
                        updateFrame(frame)
                        val notices = EditorSession.notifications.snapshot().filter { it.scope.target == operation.id }
                        assertTrue(notices.none { it.text.contains("切断") })
                        assertTrue(notices.any { it.text == "全件の反映を確認しました" })
                    }
                    assertEquals(price, assertIs<StoreResult.Success<HostProductRead>>(f.shop.load(data.id)).value.definition.purchasePrice)
                }
            } finally { worker.shutdown(); assertTrue(worker.awaitTermination(30, TimeUnit.SECONDS)) }
        }
    }

    @Test fun `実切断は元要求を保全し旧成功が後発の失敗通知を消さない`() = withFixture { f ->
        withFrame(f) { frame ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val worker = Executors.newSingleThreadExecutor()
            val notifications = EditorSession.notifications
            val scope = onFx { notifications.scope("server", "アップロード", "failed-request") }
            val notice = onFx { notifications.start(scope, "upload:failed-request", "反映確認中") }
            f.peer.onEdit = { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
            val future = worker.submit<StoreResult<Unit>> { f.shop.upload(f.request, binding = f.peer.binding) }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                val original = f.session.workspace.resolve("host-original.json").readBytes()
                val pending = f.session.workspace.resolve("shop-pending.json").readBytes()
                release.countDown()
                assertIs<StoreResult.Failure>(future.get(20, TimeUnit.SECONDS))
                onFx {
                    updateFrame(frame)
                    assertTrue(notifications.snapshot().any { it.scope.target == scope.target && it.text.contains("通信が切断") })
                    val later = notifications.start(scope, "upload:failed-request", "同じ要求の照合")
                    notifications.result(later, "upload:failed-request", "照合結果を確認できません")
                    assertFalse(notifications.result(notice, "upload:failed-request", null))
                    assertTrue(notifications.snapshot().any { it.text == "照合結果を確認できません" })
                }
                assertContentEquals(original, f.session.workspace.resolve("host-original.json").readBytes())
                assertContentEquals(pending, f.session.workspace.resolve("shop-pending.json").readBytes())
                f.assertNewOperationsDenied()
            } finally {
                release.countDown()
                worker.shutdown()
                assertTrue(worker.awaitTermination(30, TimeUnit.SECONDS))
            }
        }
    }

    private fun withFrame(f: Fixture, action: (AppFrame) -> Unit) {
        val ready = CountDownLatch(1)
        try { Platform.startup { Platform.setImplicitExit(false); ready.countDown() } }
        catch (_: IllegalStateException) { ready.countDown() }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        val mode = EditorSession::class.java.getDeclaredField("mode").apply { isAccessible = true }
        val service = EditorSession::class.java.getDeclaredField("dataService").apply { isAccessible = true }
        val previous = onFx { mode.get(null) to service.get(null) }
        try {
            val frame = onFx {
                mode.set(null, AppMode.ONLINE)
                service.set(null, f.service)
                EditorSession.notifications.beginSession("test-managed")
                AppFrame(AppScreen.HOME, VBox())
            }
            action(frame)
        } finally {
            onFx {
                EditorSession.notifications.endSession()
                mode.set(null, previous.first)
                service.set(null, previous.second)
            }
        }
    }

    private fun updateFrame(frame: AppFrame) {
        AppFrame::class.java.getDeclaredMethod("updateStatus").apply { isAccessible = true }.invoke(frame)
    }

    private fun <T> onFx(action: () -> T): T {
        val task = FutureTask(action)
        Platform.runLater(task)
        return task.get(10, TimeUnit.SECONDS)
    }

    private fun withFixture(sharedSsh: Boolean = false, test: (Fixture) -> Unit) {
        val root = createTempDirectory("managed-offline-readback-")
        val fixture = Fixture(root, sharedSsh)
        try { test(fixture) } finally {
            try { fixture.service.closeIo() } finally {
                fixture.lease?.abort()
                fixture.processes.forEach { it.outputStream.close(); check(it.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) }
                root.toFile().deleteRecursively()
            }
        }
    }

    private class Fixture(root: Path, sharedSsh: Boolean, target: ((SupervisorClient) -> ManagedTarget)? = null) {
        val peer = FakeP()
        val profile = ManagedProfile(target?.invoke(peer) ?: ManagedTarget.Local(root.resolve("supervisor"), root.resolve("python"), root.resolve("cli")),
            "persistent-01", "private-test-lease", 1, buildJsonObject {
                put("expectedGeneration", peer.binding.generation); put("sessionId", peer.session)
            }, ManagedMode.OFFLINE_PG)
        val processes = mutableListOf<BridgeProcess>()
        private fun sshClient(): SupervisorClient = SshSupervisorClient(BridgeProcess(peer).also { processes += it })
        private val client = if (sharedSsh) sshClient() else if (target != null) SupervisorClient(peer::request) else peer
        val lease = if (sharedSsh) ManagedLease(ManagedLease.Source.MANAGER, "test-owner", client,
            buildJsonObject {
                put("instanceId", profile.instanceId); put("leaseId", profile.leaseId); put("epoch", profile.epoch)
                put("expectedGeneration", peer.binding.generation)
            }, System.currentTimeMillis() / 1000.0 + 3600, null,
            journal = { command, payload, operation, result ->
                client.request(if (result == null) "journal" else "finish", buildJsonObject {
                    put("operation", command); put("payload", payload)
                }, operation)
            }) else null
        var active = true
        val session = ManagedSession.open(profile, root, client, admissionGuard = { check(active); lease?.ensureActive() }).also {
            lease?.watchFailure(it::holdUnknown)
        }
        var reconnectWithSsh = sharedSsh
        var freshClients = 0
        val store = ManagedEditorDataStore(session, ManagerCompatibility.Compatible("1.0.0"), reconnect = {
            freshClients++
            if (reconnectWithSsh) sshClient() else peer
        })
        val shop = requireNotNull(store.shopProducts)
        val service = EditorDataService(store, root.resolve("autosave").toFile(),
            documentDirectory = root.resolve("documents").toFile(), localDirectory = root.resolve("local").toFile())
        val request = HostAdapterRequest(requestId = UUID.randomUUID().toString(), worldUuid = peer.binding.worldUuid,
            deadlineEpochMillis = 1, action = HostAdapterAction.Edit(listOf(HostProductChange.Save("fixture.apple", "a".repeat(64),
                HostDefinition(UUID.randomUUID().toString(), purchasePrice = 20), HostStockEdit.Unchanged))))

        fun pending(state: String, compound: Boolean = false): SavedUploadOperation {
            assertIs<StoreResult.Failure>(shop.upload(request, binding = peer.binding))
            when (state) {
                "unknown" -> session.holdUnknown()
                "closed" -> session.close {}
                "lookup" -> store.prepareProductReconcile(request, peer.binding)
            }
            assertFalse(store.isWritable)
            val body = service.shops.encodeDocument(service.shops.createDefault("fixture.apple"))
            val record = assertIs<StoreResult.Success<LocalDocumentRecord>>(service.shops.updateLocalDocument("fixture.apple") {
                it.copy(editing = body, saved = body, original = body, baselineKnown = false)
            }).value
            val extra = record.key.copy(category = "text", id = "config.yml")
            val operation = SavedUploadOperation("original-operation", service.documentSource as EditorDocumentSource.Server,
                listOf(SavedUploadDocument(record.key, record.revision, record.saved, false, emptyMap())),
                listOf(SavedUploadTargetVersion(record.key, record.revision)) + if (compound) listOf(SavedUploadTargetVersion(extra, 0)) else emptyList(),
                listOf(SavedUploadStep(record.key, null, body, state = SavedUploadState.UNKNOWN, productRequest = request, productBinding = peer.binding)) +
                    if (compound) listOf(SavedUploadStep(extra, null, "preserved", state = SavedUploadState.UNKNOWN)) else emptyList())
            return assertIs<StoreResult.Success<LocalDocumentSnapshot>>(service.documents.publish(emptyMap(), emptyList(), upload = operation)).value.uploads.single()
        }

        fun assertNewOperationsDenied() {
            peer.calls.clear()
            assertIs<StoreResult.Failure>(shop.upload(request.copy(requestId = UUID.randomUUID().toString()), binding = peer.binding))
            assertFails { shop.prepareUpload(request.action as HostAdapterAction.Edit) }
            assertIs<StoreResult.Failure>(store.save(EditorDataDescriptors.shop, "fixture.apple", service.shops.createDefault("fixture.apple")))
            assertIs<StoreResult.Failure>(store.move(EditorDataDescriptors.shop, "fixture.apple", "other"))
            assertIs<StoreResult.Failure>(store.delete(EditorDataDescriptors.shop, "fixture.apple"))
            assertIs<StoreResult.Failure>(store.writeText("config.yml", "forbidden"))
            assertFails { ManagedOfflineShopTransport(session).execute(request) }
            assertTrue(peer.calls.isEmpty(), "新規host Read/Edit・汎用writeは0件")
        }
    }

    /** 実SshSupervisorClientのframe・reader/sender・終了待機を動かす合成broker。OS processは生成しません。 */
    private class BridgeProcess(private val peer: FakeP) : Process() {
        val commands = java.util.concurrent.CopyOnWriteArrayList<String>()
        var binding = false
            private set
        private val ended = java.util.concurrent.CountDownLatch(1)
        private val input = java.io.PipedInputStream(131072)
        private val response = java.io.DataOutputStream(java.io.PipedOutputStream(input))
        private val output = object : java.io.ByteArrayOutputStream() {
            override fun flush() {
                if (size() == 0) return
                val reader = java.io.DataInputStream(java.io.ByteArrayInputStream(toByteArray()))
                val body = ByteArray(reader.readInt()).also { reader.readFully(it) }
                reset()
                val request = Json.parseToJsonElement(body.decodeToString()).jsonObject
                val command = request.getValue("command").jsonPrimitive.content
                val operation = request.getValue("operationId").jsonPrimitive.content
                val payload = request.getValue("payload").jsonObject
                commands += command
                val result = try {
                    val value = when (command) {
                        "journal", "finish" -> buildJsonObject { put("recorded", true) }
                        "renew" -> buildJsonObject {
                            put("instanceId", "persistent-01"); put("expiresAt", System.currentTimeMillis() / 1000.0 + 3600)
                        }
                        "finish-client" -> { check(!binding); buildJsonObject { put("closed", true) } }
                        else -> peer.request(command, payload, operation).also {
                            if (command == "writer-open") binding = true
                            if (command == "writer-close") binding = false
                        }
                    }
                    buildJsonObject { put("ok", true); put("operationId", operation); put("result", value) }
                } catch (error: Exception) {
                    buildJsonObject {
                        put("ok", false); put("operationId", operation)
                        putJsonObject("error") {
                            put("code", (error as? SupervisorFailure)?.code ?: "RESULT_UNKNOWN")
                            put("rejectedBeforeEffect", (error as? SupervisorFailure)?.rejectedBeforeEffect == true)
                        }
                    }
                }.toString().encodeToByteArray()
                response.writeInt(result.size); response.write(result); response.flush()
            }
            override fun close() { response.close(); ended.countDown() }
        }
        override fun getInputStream(): java.io.InputStream = input
        override fun getOutputStream(): java.io.OutputStream = output
        override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int { ended.await(); return 0 }
        override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit) = ended.await(timeout, unit)
        override fun exitValue(): Int { check(!isAlive); return 0 }
        override fun isAlive(): Boolean = ended.count > 0
        override fun destroy() = output.close()
    }

    private class FakeP : SupervisorClient {
        val session = UUID.randomUUID().toString()
        private val vector = Json.parseToJsonElement(requireNotNull(javaClass.getResourceAsStream("/managed/postgres-port-run-saved.json"))
            .use { it.readBytes() }.decodeToString()).jsonObject
        val binding = Json.decodeFromString<PostgresRunBinding>(vector.getValue("binding").toString())
        val calls = mutableListOf<Pair<String, JsonObject>>()
        var failureAction: String? = null
        var failure: Exception? = null
        var onClose: (() -> Unit)? = null
        var closeGate = "CLOSED"
        var listFailurePath: String? = null
        var oversizeRead = false
        var manifestFailure: Exception? = null
        var manifestBad = ""
        var onEdit: ((HostAdapterRequest) -> Unit)? = null
        var failEdit = true
        var bootstrapItems: Map<String, String> = emptyMap()
        var moveProducts: MutableMap<String, HostProductRead>? = null
        var dropMoveResponse = false
        var hideMovedTargetAfterReads: Int? = null
        var hiddenProductId: String? = null
        private var movedTarget: String? = null
        private var movedTargetReads = 0
        var outcome = PostgresOfflineLookupOutcome.COMPLETE
        var bad = ""
        private var resource = "OPEN"
        private var revision = 5L
        private var run = "a".repeat(64)
        private var access = "edit"
        var product = HostProductRead("fixture.apple", HostDefinition(UUID.randomUUID().toString(), purchasePrice = 10), "a".repeat(64), HostCurrentStock(7, 3))

        override fun request(command: String, payload: JsonObject, operationId: String): JsonObject {
            calls += command to payload
            if (payload["leaseId"] != JsonPrimitive("private-test-lease"))
                throw SupervisorFailure("STALE_LEASE", rejectedBeforeEffect = true)
            if (command == failureAction || command == "writer-io" &&
                payload["request"]?.jsonObject?.get("action")?.jsonPrimitive?.content == failureAction)
                throw requireNotNull(failure)
            assertEquals("offline-pg", payload["writerMode"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive(2), payload["storageContractVersion"])
            assertFalse(payload.containsKey("runId") || payload.containsKey("nonce"))
            assertEquals(session, payload["sessionId"]?.jsonPrimitive?.content)
            return when (command) {
                "writer-open" -> {
                    val lookup = payload["intent"]?.jsonPrimitive?.content == "lookup"
                    access = if (lookup) "lookup" else "edit"
                    buildJsonObject {
                        put("context", context())
                        if (lookup) put("originalOperationId", payload.getValue("originalOperationId"))
                        else addBody(this, "hostResponse", PostgresWriterCodec.encodeResponse(PostgresWriterResponse(status = PostgresWriterStatus.OPENED,
                            sessionUuid = session, runSha256 = run, stateRevision = revision)))
                    }
                }
                "writer-check" -> buildJsonObject {
                    put("context", context()); put("gateState", "CLOSED"); put("pending", false)
                    put("operationStatus", "UNKNOWN"); put("responseAvailable", false)
                }
                "writer-close" -> { onClose?.invoke(); resource = "CLOSED"; buildJsonObject { put("closed", true); put("resourceState", resource); put("gateState", closeGate) } }
                "writer-io" -> {
                    val message = payload.getValue("request").jsonObject
                    if (message["action"] == JsonPrimitive("list")) {
                        val path = message.getValue("path").jsonPrimitive.content
                        if (path == listFailurePath) throw SupervisorFailure("PATH_DENIED", rejectedBeforeEffect = true)
                        val entries = if (moveProducts != null) when (path) {
                            "shop_data" -> listOf("fixture" to true)
                            "shop_data/fixture" -> moveProducts!!.keys.filter { id ->
                                id != movedTarget || hideMovedTargetAfterReads?.let { movedTargetReads < it } != false
                            }.map { it.substringAfter('.') + ".yml" to false }
                            else -> error("想定外の商品directory: $path")
                        } else when (path) {
                            "item_data/stats" -> bootstrapItems.keys.map { it to false }
                            "ore_data/ores", "recipe_data" -> emptyList()
                            "shop_data" -> listOf("fixture" to true, "root.yml" to false, "hidden.json" to false, ".." to true)
                            "shop_data/fixture" -> listOf("apple.yml" to false, "nested" to true, "invalid.part.yml" to false,
                                "readme.txt" to false, "../outside" to true, "." to true)
                            "shop_data/fixture/nested" -> listOf("pear.yml" to false)
                            else -> error("承認されたshop_data以外へlistしました: $path")
                        }
                        return buildJsonObject {
                            putJsonArray("entries") {
                                entries.forEach { (name, directory) -> add(buildJsonObject { put("name", name); put("isDirectory", directory) }) }
                            }
                        }
                    }
                    if (message["action"] == JsonPrimitive("read")) return buildJsonObject {
                        put("text", bootstrapItems.getValue(message.getValue("path").jsonPrimitive.content.removePrefix("item_data/stats/")))
                    }
                    val request = HostAdapterCodec.decodeRequest(message.getValue("requestJson").jsonPrimitive.content.encodeToByteArray())
                    if (message["action"]?.jsonPrimitive?.content == "host-lookup") {
                        val response = PostgresOfflineLookupResponse(outcome, request.requestId,
                            if (bad == "hash") "f".repeat(64) else PostgresOfflineLookupCodec.requestHash(request), run,
                            if (bad == "journal") null else "b".repeat(64),
                            PostgresRunDatabaseState(PostgresRunOwner(session, 1), true, 12,
                                PostgresRunMarker(if (bad == "marker") UUID.randomUUID().toString() else request.requestId, 11)), listOf(1))
                        buildJsonObject { addBody(this, "lookupResponse", PostgresOfflineLookupCodec.encodeResponse(response), bad == "body") }
                    } else {
                        assertEquals(operationId, request.requestId)
                        assertEquals(run, message["expectedRunSha256"]?.jsonPrimitive?.content)
                        assertEquals(revision, message["expectedStateRevision"]?.jsonPrimitive?.long)
                        val edit = request.action is HostAdapterAction.Edit
                        if (!edit && oversizeRead) return buildJsonObject {
                            put("code", "RESPONSE_TOO_LARGE"); put("completed", true); put("responseAvailable", false)
                        }
                        if (edit) onEdit?.invoke(request)
                        if (edit && failEdit) throw SupervisorFailure("RESULT_UNKNOWN")
                        if (edit && moveProducts != null) {
                            when (val change = (request.action as HostAdapterAction.Edit).products.single()) {
                                is HostProductChange.Move -> {
                                    val source = moveProducts!!.getValue(change.sourceId)
                                    if (source.stock?.revision != change.sourceRevision || moveProducts!!.containsKey(change.targetId))
                                        throw SupervisorFailure("CONFLICT", rejectedBeforeEffect = true)
                                    moveProducts!!.remove(change.sourceId)
                                    moveProducts!![change.targetId] = source.copy(id = change.targetId,
                                        stock = HostCurrentStock(requireNotNull(source.stock).quantity, (change.targetRevision ?: 0) + 1))
                                    movedTarget = change.targetId
                                    if (dropMoveResponse) throw SupervisorFailure("RESULT_UNKNOWN")
                                }
                                is HostProductChange.Save -> {
                                    val source = moveProducts!!.getValue(change.id)
                                    moveProducts!![change.id] = source.copy(definition = change.definition)
                                    if (change.id == hiddenProductId) {
                                        movedTarget = change.id
                                        hideMovedTargetAfterReads = 0
                                    }
                                }
                                else -> error("想定外のchange: $change")
                            }
                        }
                        if (edit) {
                            run = "c".repeat(64); revision += 2
                            (request.action as HostAdapterAction.Edit).products.filterIsInstance<HostProductChange.Save>().forEach {
                                product = product.copy(id = it.id, definition = it.definition)
                            }
                        }
                        if (request.action is HostAdapterAction.DirectoryManifests && manifestFailure != null) {
                            throw requireNotNull(manifestFailure)
                        }
                        if (request.action is HostAdapterAction.DirectoryManifests && manifestBad == "host-rejected") {
                            return buildJsonObject {
                                addBody(this, "hostResponse", PostgresWriterCodec.encodeResponse(PostgresWriterResponse(
                                    status = PostgresWriterStatus.REJECTED, sessionUuid = session,
                                    requestId = request.requestId)))
                            }
                        }
                        val isManifest = request.action is HostAdapterAction.DirectoryManifests
                        buildJsonObject { addBody(this, "hostResponse", PostgresWriterCodec.encodeResponse(PostgresWriterResponse(
                            status = if (edit) PostgresWriterStatus.SAVED else PostgresWriterStatus.READ,
                            sessionUuid = if (isManifest && manifestBad == "session") UUID.randomUUID().toString() else session,
                            requestId = if (isManifest && manifestBad == "requestId") UUID.randomUUID().toString() else request.requestId,
                            runSha256 = if (isManifest && manifestBad == "run") "f".repeat(64) else run,
                            stateRevision = if (isManifest && manifestBad == "revision") revision + 1 else revision,
                            result = if (edit) null else when (val action = request.action) {
                                is HostAdapterAction.Products -> HostAdapterResult.Products(listOf(
                                    action.ids.single().let { id ->
                                        if (id == movedTarget) movedTargetReads++
                                        if (moveProducts == null) product.copy(id = id) else moveProducts!!.getValue(id)
                                    }))
                                is HostAdapterAction.DirectoryManifests -> when (manifestBad) {
                                    "resultType" -> HostAdapterResult.Products(listOf(product))
                                    "missingScope" -> HostAdapterResult.DirectoryManifests(
                                        action.ids.take(1).map { id -> HostDirectoryScope(id, sha256("manifest:$id".encodeToByteArray())) })
                                    "extraScope" -> HostAdapterResult.DirectoryManifests(
                                        action.ids.map { id -> HostDirectoryScope(id, sha256("manifest:$id".encodeToByteArray())) } +
                                            HostDirectoryScope("other", sha256("manifest:other".encodeToByteArray())))
                                    "badHash" -> HostAdapterResult.DirectoryManifests(
                                        action.ids.map { id -> HostDirectoryScope(id, "not-a-sha256") })
                                    else -> HostAdapterResult.DirectoryManifests(
                                        action.ids.map { id -> HostDirectoryScope(id, sha256("manifest:$id".encodeToByteArray())) })
                                }
                                else -> error("想定外のHost action: $action")
                            }))) }
                    }
                }
                else -> error("監視・FS・汎用APIへ迂回しました: $command")
            }
        }

        private fun context() = buildJsonObject {
            put("writerMode", "offline-pg"); put("storageContractVersion", 2)
            put("instanceId", "persistent-01"); put("epoch", 1); put("generation", binding.generation)
            put("artifactId", "fixed-formal-host-040"); put("sessionId", session)
            put("binding", if (bad == "binding") JsonObject(vector.getValue("binding").jsonObject + ("worldIdentity" to JsonPrimitive("other"))) else vector.getValue("binding"))
            put("access", access); put("resourceState", resource)
        }

        private fun addBody(builder: JsonObjectBuilder, prefix: String, bytes: ByteArray, badHash: Boolean = false) {
            builder.put(prefix + "Json", bytes.decodeToString())
            builder.put(prefix + "Sha256", if (badHash) "f".repeat(64) else sha256(bytes))
            builder.put("responseAvailable", true)
        }
    }
}
