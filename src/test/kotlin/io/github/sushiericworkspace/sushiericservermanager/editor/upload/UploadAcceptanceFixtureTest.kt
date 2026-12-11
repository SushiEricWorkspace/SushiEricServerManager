package io.github.sushiericworkspace.sushiericservermanager.editor.upload

import io.github.sushiericworkspace.sushiericdatamodel.data.core.ManagedData
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.mutable.MutableItemBaseData
import io.github.sushiericworkspace.sushiericservermanager.app.AppFrame
import io.github.sushiericworkspace.sushiericservermanager.app.AppScreen
import io.github.sushiericworkspace.sushiericservermanager.app.workspace.WorkspaceManager
import io.github.sushiericworkspace.sushiericservermanager.app.workspace.WorkspaceView
import io.github.sushiericworkspace.sushiericservermanager.config.WorkspaceFeature
import io.github.sushiericworkspace.sushiericservermanager.editor.controller.MainController
import io.github.sushiericworkspace.sushiericservermanager.editor.service.*
import io.github.sushiericworkspace.sushiericservermanager.editor.session.EditorConnection
import io.github.sushiericworkspace.sushiericservermanager.editor.session.EditorSession
import io.github.sushiericworkspace.sushiericservermanager.editor.store.*
import io.github.sushiericworkspace.sushiericservermanager.editor.view.EditorView
import io.github.sushiericworkspace.sushiericservermanager.editor.view.EditorWindowManager
import io.github.sushiericworkspace.sushiericservermanager.update.ManagerCompatibility
import javafx.animation.KeyFrame
import javafx.animation.Timeline
import javafx.application.Platform
import javafx.event.Event
import javafx.fxml.FXMLLoader
import javafx.scene.Scene
import javafx.scene.control.*
import javafx.scene.input.*
import javafx.scene.layout.HBox
import javafx.scene.layout.VBox
import javafx.stage.Stage
import javafx.stage.Window
import javafx.util.Duration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.io.File
import java.util.concurrent.*
import kotlin.test.*

/** Manager #337 項目1（複数宛先送信・失敗6状態・再取得と再起動復元）の自動受入テスト。 */
@EnabledOnOs(OS.WINDOWS, OS.MAC)
class UploadAcceptanceFixtureTest {
    @TempDir lateinit var directory: File

    @Test
    fun `複数宛先へのドラッグ予約は書込0で差分確認後に一括送信し再取得と再起動後も編集保存状態と送信履歴を復元する`() = fixture { f ->
        dropToDestination(f, listOf(
            UploadPlanRoot(f.service.localService.items.documentKey("one")),
            UploadPlanRoot(f.service.localService.items.documentKey("folder"), true),
            UploadPlanRoot(f.service.localService.items.documentKey("folder.two"))
        ), "event")
        dropToDestination(f, listOf(
            UploadPlanRoot(f.service.localService.items.documentKey("one")),
            UploadPlanRoot(f.service.localService.items.documentKey("folder"), true),
            UploadPlanRoot(f.service.localService.items.documentKey("folder.two"))
        ), "other")
        await { readPlan(f).groups.size == 2 }; idle(f)
        assertEquals(0, f.remote.writes)

        val plan = readPlan(f)
        val planner = SavedUploadPlanner(f.service.localService, f.service)
        val planService = UploadPlanService(f.service)
        val projectedTargets = plan.groups.flatMap { group ->
            val selections = assertIs<StoreResult.Success<List<SavedUploadSelection>>>(planService.selections(group)).value
            val preview = assertIs<StoreResult.Success<SavedUploadPreview>>(planner.preview(selections)).value
            preview.candidates.map { it.targetKey.id }
        }.toSet()
        assertEquals(setOf("event.one", "event.two", "other.one", "other.two"), projectedTargets)

        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        await {
            val uploads = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads
            uploads.size == 2 && uploads.all { it.complete }
        }
        idle(f)

        assertEquals(4, f.remote.writes)
        for (targetId in projectedTargets) {
            val stored = assertIs<StoreResult.Success<MutableItemBaseData>>(f.remote.files.load(f.service.items.descriptor, targetId)).value
            assertEquals("local", stored.display.displayName)
        }

        // 別文書に未保存編集（editing != saved）とローカル保存済み未反映（saved != baseline）を残す
        open(f, EditorDocumentSource.Local, "other")
        fx { edit(f.view.field, "unsaved-local-edit") }
        val savedOther = CompletableFuture<EditorView.SaveOutcome>()
        fx { f.view.onSave("other") { savedOther.complete(it) } }
        assertEquals(EditorView.SaveOutcome.SAVED, savedOther.get(15, TimeUnit.SECONDS))
        fx { edit(f.view.field, "still-dirty-after-save") }
        backup(f)
        await {
            val rec = localRecord(f, "other")
            rec.editing != null && rec.editing != rec.saved
        }

        // 再取得（EditorSyncService.fetchAll -> acceptFetched）
        val previousSnapshot = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value
        val syncResult = assertIs<StoreResult.Success<EditorSyncSnapshot<MutableItemBaseData>>>(EditorSyncService(f.service.items).fetchAll()).value
        assertIs<StoreResult.Success<*>>(f.service.items.acceptFetched(previousSnapshot, syncResult.data, syncResult.data, syncResult.data.keys))

        // 再起動相当: 同じ app ディレクトリを指す新しい EditorDataService + UploadPlanService を生成
        val restarted = EditorDataService(f.remote, directory.resolve("app"))
        try {
            val restartedSnapshot = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(restarted.documents.read()).value
            val restartedLocal = assertIs<StoreResult.Success<List<LocalDocumentRecord>>>(restarted.localService.items.localDocuments()).value
            val otherRec = restartedLocal.single { it.key.id == "other" }
            assertNotNull(otherRec.editing)
            assertNotEquals(otherRec.saved, otherRec.editing)
            val savedOtherText = assertNotNull(otherRec.saved)
            assertEquals("still-dirty-after-save", restarted.localService.items.decodeDocument("other", otherRec.editing).display.displayName)
            assertEquals("unsaved-local-edit", restarted.localService.items.decodeDocument("other", savedOtherText).display.displayName)

            val restoredPlan = assertIs<StoreResult.Success<UploadPlan>>(UploadPlanService(restarted).read()).value
            assertEquals(2, restoredPlan.groups.size)
            assertTrue(restoredPlan.groups.all { it.operationId != null })
            val confirmedIds = restartedSnapshot.uploads.filter { it.complete }.map { it.id }.toSet()
            assertEquals(confirmedIds, restoredPlan.groups.mapNotNull { it.operationId }.toSet())
        } finally {
            restarted.closeIo()
        }
    }

    @Test
    fun `送信予約と反映の失敗6状態でも画面に状態を表示しローカル編集と保存済み原本を失わない`() = fixture { f ->
        // ローカル未保存編集と保存済み原本を準備
        open(f, EditorDocumentSource.Local, "other")
        fx { edit(f.view.field, "local-saved-body") }
        val saved = CompletableFuture<EditorView.SaveOutcome>()
        fx { f.view.onSave("other") { saved.complete(it) } }
        assertEquals(EditorView.SaveOutcome.SAVED, saved.get(15, TimeUnit.SECONDS))
        fx { edit(f.view.field, "local-unsaved-draft") }
        backup(f)
        await { localRecord(f, "other").editing != localRecord(f, "other").saved }

        fun assertLocalPreserved() {
            val rec = localRecord(f, "other")
            assertEquals("local-saved-body", f.service.localService.items.decodeDocument("other", rec.saved!!).display.displayName)
            assertEquals("local-unsaved-draft", f.service.localService.items.decodeDocument("other", rec.editing!!).display.displayName)
        }

        // 1. 読取専用（writable = false）
        reserveSelection(f, listOf("one"), "event")
        await { readPlan(f).groups.size == 1 }; idle(f)
        f.remote.writable = false
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        idle(f)
        await({ "readonly notices=${fx { notificationTexts(f) }} state=${fx { planStateLabel(f).text }}" }) {
            fx { planStateLabel(f).text.contains("確認を準備できません") }
        }
        assertEquals(0, f.remote.writes)
        assertEquals(1, readPlan(f).groups.size)
        assertNull(readPlan(f).groups.single().operationId)
        assertLocalPreserved()
        f.remote.writable = true

        // 2. 競合（予約・確認前に remote の宛先を別値へ変更し、競合ダイアログで未選択時は OK 無効・取消で書込 0）
        val conflicting = f.service.items.createDefault("event.one").apply { display.displayName = "server-conflict" }
        assertIs<StoreResult.Success<*>>(f.remote.files.save(f.service.items.descriptor, "event.one", conflicting))
        // 既存グループを一旦削除し、基準作成後にサーバーを変更して競合状態を再現
        fx { groupList(f).selectionModel.select(0); button(f, "予約を削除").fire() }
        await { readPlan(f).groups.isEmpty() }; idle(f)
        reserveSelection(f, listOf("one"), "event")
        await { readPlan(f).groups.size == 1 }; idle(f)
        // 確認ダイアログが出たら自動応答せず、ボタン無効状態を確認してからキャンセルする
        f.holdDialog = true
        val writesBeforeConflict = f.remote.writes
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        await { fx { findUploadConfirmDialog(f) != null } }
        fx {
            val pane = assertNotNull(findUploadConfirmDialog(f))
            val okButton = pane.lookupButton(pane.buttonTypes.first { it.buttonData == ButtonBar.ButtonData.OK_DONE }) as Button
            val hasConflictChoice = pane.lookupAll(".radio-button").isNotEmpty()
            if (hasConflictChoice) assertTrue(okButton.isDisabled)
            val cancelButton = pane.lookupButton(pane.buttonTypes.first { it.buttonData == ButtonBar.ButtonData.CANCEL_CLOSE }) as Button
            cancelButton.fire()
        }
        f.holdDialog = false
        idle(f)
        assertEquals(writesBeforeConflict, f.remote.writes)
        assertLocalPreserved()

        // 3. 遅延（beforeWrite で待機中に対象が凍結し、非対象ローカル文書は編集・保存可能、解放後に完了）
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.remote.beforeWrite = { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        try {
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            open(f, EditorDocumentSource.Local, "one")
            fx {
                val status = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
                assertTrue(status.contains("反映確認中"), status)
            }
            open(f, EditorDocumentSource.Local, "other")
            fx {
                assertFalse(f.main.mainContentContainer.isDisabled)
                edit(f.view.field, "edited-during-delay")
                assertTrue(f.view.onUndo())
            }
        } finally {
            release.countDown()
            f.remote.beforeWrite = null
        }
        idle(f)
        await { assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads.any { it.complete } }
        assertLocalPreserved()

        // 4. 切断（STORE_UNAVAILABLE + interruptRemote 通知）
        fx { groupList(f).selectionModel.select(0); button(f, "予約を削除").fire() }
        await { readPlan(f).groups.isEmpty() }; idle(f)
        reserveSelection(f, listOf("one"), "other")
        await { readPlan(f).groups.size == 1 }; idle(f)
        f.remote.available = false
        fx { EditorSession.notifications.interruptRemote() }
        val writesBeforeDisconnect = f.remote.writes
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        await {
            fx {
                val notices = (f.stage.scene.root.lookup("#applicationNotifications") as VBox)
                    .lookupAll(".label").filterIsInstance<Label>().map { it.text }
                notices.any { it.contains("切断") || it.contains("中断") || it.contains("確認") } &&
                    (planStateLabel(f).text.contains("宛先一覧を取得できません") || planStateLabel(f).text.contains("確認を準備できません"))
            }
        }
        idle(f)
        assertEquals(writesBeforeDisconnect, f.remote.writes)
        assertLocalPreserved()
        f.remote.available = true

        // 5. 結果不明（UNKNOWN -> 自動再送 0 -> 同じ要求を読戻しで解決）
        fx { groupList(f).selectionModel.select(0); button(f, "予約を削除").fire() }
        await { readPlan(f).groups.isEmpty() }; idle(f)
        reserveSelection(f, listOf("one"), "other")
        await { readPlan(f).groups.size == 1 }; idle(f)
        f.remote.unknown = true
        val writesBeforeUnknown = f.remote.writes
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        idle(f)
        val unknownOpId = assertNotNull(readPlan(f).groups.single().operationId)
        assertEquals(writesBeforeUnknown + 1, f.remote.writes)
        open(f, EditorDocumentSource.Local, "one")
        fx {
            val status = (f.main.idTabContainer.lookup("#editor-document-status") as Label).text
            assertTrue(status.contains("結果不明"), status)
        }
        f.remote.readFailed = false
        f.remote.unknown = false
        f.requestToSelect = unknownOpId
        fx { groupList(f).selectionModel.select(0); button(f, "同じ要求を読戻し").fire() }
        idle(f)
        await {
            val op = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads.first { it.id == unknownOpId }
            op.complete
        }
        assertEquals(writesBeforeUnknown + 1, f.remote.writes)
        assertLocalPreserved()

        // 6. 部分成功（2件予約のうち 1件目成功・2件目 VALIDATION_FAILED -> 再実行時に成功済み工程を重複書込しない）
        assertIs<StoreResult.Success<*>>(f.remote.files.save(f.service.items.descriptor, "event.one",
            f.service.items.createDefault("event.one").apply { display.displayName = "server-before-partial" }))
        fx { groupList(f).selectionModel.select(0); button(f, "予約を削除").fire() }
        await { readPlan(f).groups.isEmpty() }; idle(f)

        reserveSelection(f, listOf("one", "two"), "event")
        await({ "partial group=${readPlan(f).groups.size} state=${fx { planStateLabel(f).text }} dialogs=${fx { Window.getWindows().filter { it.scene?.root is DialogPane }.map { (it as? Stage)?.title } }}" }) {
            readPlan(f).groups.size == 1
        }
        idle(f)
        f.remote.failIds.add("event.two")
        val writesBeforePartial = f.remote.writes
        fx { (f.stage.scene.root.lookup("#upload-plan-apply") as Button).fire() }
        idle(f)
        await {
            val group = readPlan(f).groups.single()
            val opId = group.operationId ?: return@await false
            val op = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads.firstOrNull { it.id == opId }
            op != null && op.steps.any { it.state == SavedUploadState.CONFIRMED } && op.steps.any { it.state == SavedUploadState.FAILED }
        }
        val partialOpId = assertNotNull(readPlan(f).groups.single().operationId)
        val partialOp = assertIs<StoreResult.Success<LocalDocumentSnapshot>>(f.service.documents.read()).value.uploads.first { it.id == partialOpId }
        assertEquals(SavedUploadState.CONFIRMED, partialOp.steps[0].state)
        assertEquals(SavedUploadState.FAILED, partialOp.steps[1].state)
        assertEquals(writesBeforePartial + 2, f.remote.writes)

        // 失敗要因を取り除いて SavedUploadExecutor で同操作を再開しても、CONFIRMED の 1件目は重複書込されない
        f.remote.failIds.clear()
        val resumed = assertIs<StoreResult.Success<SavedUploadOperation>>(SavedUploadExecutor(f.service.localService, f.service).execute(partialOp)).value
        assertTrue(resumed.complete)
        assertEquals(writesBeforePartial + 3, f.remote.writes)
        assertLocalPreserved()
    }

    private class Remote(val files: LocalEditorDataStore) : EditorDataStore by files {
        override val kind = EditorDataStoreKind.REMOTE
        override val documentSource = EditorDocumentSource.Server("ui-plan", "declared/root")
        var writable = true
        var available = true
        var writes = 0
        var unknown = false
        var readFailed = false
        val failIds = mutableSetOf<String>()
        var beforeWrite: (() -> Unit)? = null
        override val isWritable: Boolean get() = writable
        override val isAvailable: Boolean get() = available
        override val isConnected: Boolean get() = available
        override fun <T : ManagedData<T, *>> save(descriptor: EditorDataDescriptor<T>, id: String, data: T): StoreResult<Unit> {
            writes++
            beforeWrite?.invoke()
            if (!available) return StoreResult.Failure(StoreError(StoreErrorCode.STORE_UNAVAILABLE))
            if (!writable) return StoreResult.Failure(StoreError(StoreErrorCode.PERMISSION_DENIED))
            if (id in failIds) return StoreResult.Failure(StoreError(StoreErrorCode.VALIDATION_FAILED, "注入した失敗"))
            val result = files.save(descriptor, id, data)
            if (unknown) {
                readFailed = true
                return StoreResult.Failure(StoreError(StoreErrorCode.IO_ERROR))
            }
            return result
        }
        override fun <T : ManagedData<T, *>> load(descriptor: EditorDataDescriptor<T>, id: String): StoreResult<T> =
            if (!available) StoreResult.Failure(StoreError(StoreErrorCode.STORE_UNAVAILABLE))
            else if (readFailed) StoreResult.Failure(StoreError(StoreErrorCode.IO_ERROR))
            else files.load(descriptor, id)
    }

    private class View(main: MainController, service: EditorDataService) : EditorView<MutableItemBaseData>(main, service, service.items) {
        lateinit var field: TextField
        fun backupNow(onComplete: (Boolean) -> Unit) = executeAutoSave(onComplete)
        override fun setupSidebar(container: VBox, selectId: String?) {
            loadSidebar({}, { ids, _ ->
                registeredSidebarIds.clear(); registeredSidebarIds.addAll(ids)
                restoreDocumentTabs(ids, selectId)?.let(::selectTab)
            })
        }
        override fun setupMainContent(selectData: MutableItemBaseData) {
            field = TextField(selectData.display.displayName).apply {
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
        lateinit var frame: AppFrame
        lateinit var main: MainController
        lateinit var view: View
        lateinit var timer: Timeline
        val responses = mutableListOf<Pair<DialogPane, ButtonBar.ButtonData>>()
        val queuedResponses = mutableSetOf<DialogPane>()
        var holdDialog = false
        var requestToSelect: String? = null
    }

    private fun fixture(action: (Fixture) -> Unit) {
        startFx()
        val remote = Remote(LocalEditorDataStore(directory.resolve("remote")))
        val service = EditorDataService(remote, directory.resolve("app"))
        val f = Fixture(service, remote)
        listOf("one", "other", "two", "folder.two").forEach { id ->
            val local = service.localService.items.createDefault(id).apply { display.displayName = "local" }
            assertIs<StoreResult.Success<*>>(service.localService.items.saveLocalDocument(id, local, emptyMap()))
            assertIs<StoreResult.Success<*>>(remote.files.save(service.items.descriptor, id,
                service.items.createDefault(id).apply { display.displayName = "server" }))
        }
        for (path in listOf("event", "other")) {
            assertIs<StoreResult.Success<*>>(remote.files.createDirectory(service.items.descriptor, path))
        }
        val connection = object : EditorConnection {
            override val contextName = "in-process acceptance fixture"
            override val compatibility = ManagerCompatibility.Compatible("0.0.0")
            override fun open() = service
            override fun close() = Unit
            override fun abort() = Unit
        }
        fx {
            EditorSession.startConnection(connection)
            val home = VBox(Label("home"))
            val frame = AppFrame(AppScreen.HOME, home)
            f.frame = frame
            val workspace = WorkspaceView(frame, home, null, { feature ->
                if (feature == WorkspaceFeature.ITEM_EDITOR) EditorWindowManager.openEditor(feature, "Item",
                    FXMLLoader(javaClass.getResource(AppScreen.BASE.fxml!!))) { main ->
                    f.main = main; View(main, service).also { f.view = it }
                }
            }, { true }, {})
            frame.center = workspace
            f.stage = Stage().apply { scene = Scene(frame, 1400.0, 900.0); show() }
            f.timer = Timeline(KeyFrame(Duration.millis(20.0), {
                if (f.holdDialog) return@KeyFrame
                Window.getWindows().toList().filter { (it as? Stage)?.owner === f.stage }
                    .mapNotNull { it.scene?.root as? DialogPane }.forEach { pane ->
                    if (f.responses.none { it.first === pane } && f.queuedResponses.add(pane)) Platform.runLater {
                        try {
                            val window = pane.scene?.window as? Stage
                            if (window?.isShowing != true || window.owner !== f.stage || f.holdDialog) return@runLater
                            if (pane.buttonTypes.any { it.text == "この要求を確認" }) {
                                val request = f.requestToSelect
                                if (request != null) pane.lookupAll(".combo-box").filterIsInstance<ComboBox<*>>().forEach { box ->
                                    val index = box.items.indexOfFirst { it.toString().startsWith(request + " /") }
                                    if (index >= 0) box.selectionModel.select(index)
                                }
                            }
                            pane.lookupAll(".radio-button").filterIsInstance<RadioButton>().filter { it.userData == true }.forEach { it.isSelected = true }
                            pane.lookupAll(".check-box").filterIsInstance<CheckBox>().forEach { it.isSelected = true }
                            val affirmative = pane.buttonTypes.firstOrNull { it.buttonData == ButtonBar.ButtonData.OK_DONE }
                            affirmative?.let {
                                val control = pane.lookupButton(it) as Button
                                if (!control.isDisabled) {
                                    f.responses.add(pane to it.buttonData)
                                    control.fire()
                                }
                            }
                        } finally {
                            f.queuedResponses.remove(pane)
                        }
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
            throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            fun keep(failure: Throwable) {
                val previous = cleanupFailure
                if (previous == null) cleanupFailure = failure else previous.addSuppressed(failure)
            }
            f.remote.beforeWrite = null
            try { idle(f) } catch (failure: Throwable) { keep(failure) }
            try {
                val done = CompletableFuture<Boolean>()
                fx { EditorWindowManager.closeAll { done.complete(it) } }
                assertTrue(done.get(15, TimeUnit.SECONDS))
                EditorSession.resetMode()
            } catch (failure: Throwable) { keep(failure) }
            finally {
                try { fx { f.timer.stop(); f.stage.hide() } } catch (failure: Throwable) { keep(failure) }
            }
            cleanupFailure?.let { failure -> if (primary == null) throw failure else primary.addSuppressed(failure) }
        }
    }

    private fun dropToDestination(f: Fixture, roots: List<UploadPlanRoot>, destination: String) {
        val workspace = fx { WorkspaceManager.requireWorkspace() }
        val panels = workspace.javaClass.getDeclaredField("uploadPanels").apply { isAccessible = true }.get(workspace)!!
        val token = panels.javaClass.getDeclaredField("token").apply { isAccessible = true }.get(panels) as String
        panels.javaClass.getDeclaredField("dragged").apply { isAccessible = true }.set(panels, roots)
        assertTrue(fx {
            val server = tree(f, false)
            val target = nodes(server.root).first { it.value.key.category == "items" && it.value.directory && it.value.key.id == destination }
            server.scrollTo(server.getRow(target)); f.stage.scene.root.applyCss(); f.stage.scene.root.layout()
            val cell = server.lookupAll(".tree-cell").filterIsInstance<TreeCell<*>>().single { it.treeItem === target }
            val board = mock(Dragboard::class.java)
            `when`(board.getContent(any(DataFormat::class.java))).thenReturn(token)
            val event = DragEvent(DragEvent.DRAG_DROPPED, board, 0.0, 0.0, 0.0, 0.0, TransferMode.COPY, tree(f, true), cell, null)
            cell.onDragDropped.handle(event)
            event.isDropCompleted
        })
        idle(f)
    }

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
            (f.stage.scene.root.lookup("#upload-reserve-selection") as Button).fire()
            true
        } }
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

    private fun backup(f: Fixture) {
        val done = CompletableFuture<Boolean>()
        fx { f.view.backupNow { done.complete(it) } }
        assertTrue(done.get(15, TimeUnit.SECONDS))
    }

    @Suppress("UNCHECKED_CAST")
    private fun tree(f: Fixture, local: Boolean) =
        f.stage.scene.root.lookup(if (local) "#upload-local-tree" else "#upload-server-tree") as TreeView<UploadWorkspacePanels.Entry>

    private fun nodes(root: TreeItem<UploadWorkspacePanels.Entry>): List<TreeItem<UploadWorkspacePanels.Entry>> =
        root.children.flatMap { listOf(it) + nodes(it) }

    @Suppress("UNCHECKED_CAST")
    private fun groupList(f: Fixture) = f.stage.scene.root.lookup("#upload-plan-groups") as ListView<UploadPlanGroup>
    private fun button(f: Fixture, text: String) = f.stage.scene.root.lookupAll(".button").filterIsInstance<Button>().single { it.text == text }
    private fun planStateLabel(f: Fixture) =
        (f.stage.scene.root.lookup("#upload-plan") as VBox).children.filterIsInstance<HBox>().last().children.filterIsInstance<Label>().single()
    private fun findUploadConfirmDialog(f: Fixture): DialogPane? =
        Window.getWindows().filterIsInstance<Stage>().filter { it.owner === f.stage && it.title == "アップロードの確認" }
            .mapNotNull { it.scene?.root as? DialogPane }.firstOrNull()

    private fun readPlan(f: Fixture) =
        assertIs<StoreResult.Success<UploadPlan>>(f.service.submitIo { UploadPlanService(f.service).read() }.get(5, TimeUnit.SECONDS)).value

    private fun localRecord(f: Fixture, id: String): LocalDocumentRecord =
        assertIs<StoreResult.Success<List<LocalDocumentRecord>>>(f.service.localService.items.localDocuments()).value.single { it.key.id == id }

    private fun idle(f: Fixture) = await { fx {
        !WorkspaceManager.requireWorkspace().uploadRunning &&
            f.queuedResponses.isEmpty() &&
            Window.getWindows().none { it.scene?.root is DialogPane }
    } }

    private fun notificationTexts(f: Fixture): List<String> =
        (f.stage.scene.root.lookup("#applicationNotifications") as VBox)
            .lookupAll(".label").filterIsInstance<Label>().map { it.text } +
            EditorSession.notifications.snapshot().map { it.text }

    private fun await(describe: () -> String = { "fixture待機が期限を超えました" }, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            check(System.nanoTime() < deadline) { describe() }
            Thread.sleep(20)
        }
    }

    companion object {
        private fun startFx() {
            val ready = CountDownLatch(1)
            try { Platform.startup { Platform.setImplicitExit(false); ready.countDown() } }
            catch (_: IllegalStateException) { Platform.runLater { Platform.setImplicitExit(false); ready.countDown() } }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
        }

        private fun <T> fx(action: () -> T): T {
            val task = FutureTask(action)
            Platform.runLater(task)
            return task.get(15, TimeUnit.SECONDS)
        }
    }
}
