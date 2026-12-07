package io.github.sushiericworkspace.sushiericservermanager.editor.upload

import io.github.sushiericworkspace.sushiericservermanager.app.AppScreen
import io.github.sushiericworkspace.sushiericservermanager.app.NotificationState
import io.github.sushiericworkspace.sushiericservermanager.editor.session.EditorSession
import io.github.sushiericworkspace.sushiericservermanager.editor.render.ItemPreviewService
import io.github.sushiericworkspace.sushiericservermanager.editor.main.recipe.recipeDataReview
import io.github.sushiericworkspace.sushiericservermanager.editor.merge.ConflictValueFormatter
import io.github.sushiericworkspace.sushiericservermanager.editor.merge.DataFieldPath
import io.github.sushiericworkspace.sushiericservermanager.editor.service.EditorDocumentKey
import io.github.sushiericworkspace.sushiericservermanager.editor.store.EditorDataDescriptors
import io.github.sushiericworkspace.sushiericservermanager.editor.view.formatShopPriceSummary
import javafx.beans.binding.Bindings
import javafx.event.ActionEvent
import javafx.event.EventHandler
import javafx.geometry.Insets
import javafx.scene.control.*
import javafx.scene.layout.VBox
import javafx.stage.Modality
import javafx.stage.Stage
import javafx.stage.WindowEvent

internal data class SavedUploadConfirmation(
    val localPaths: Map<EditorDocumentKey, Set<DataFieldPath>>,
    val confirmUnknownBaseline: Boolean
)

/** 確認中も対象外文書を操作できる、保存済み世代のアップロード確認です。 */
internal object SavedUploadDialog {
    fun show(owner: Stage?, targetName: String, preview: SavedUploadPreview, previews: ItemPreviewService): SavedUploadConfirmation? {
        val apply = ButtonType("確認した保存済み内容をアップロード", ButtonBar.ButtonData.OK_DONE)
        val unknown = preview.candidates.any { !it.baselineKnown }
        val unknownChoice = CheckBox("比較元がない文書の内容と宛先を確認しました").apply { isSelected = !unknown }
        val groups = linkedMapOf<Pair<EditorDocumentKey, DataFieldPath>, ToggleGroup>()
        val rows = VBox(12.0)
        val refreshPlans = mutableListOf<() -> Unit>()
        rows.children += Label("宛先: " + targetName)
        rows.children += Label("編集中の未保存内容は送信しません。対象文書だけを固定し、他の文書は操作できます。").apply { isWrapText = true }
        preview.candidates.forEach { candidate ->
            val operation = when {
                candidate.input.deleted -> "削除"
                candidate.relocationKey != null -> "改名・移動"
                candidate.before == null -> "追加"
                else -> "更新"
            }
            val source = candidate.relocationKey?.id ?: candidate.input.key.id
            val destination = if (candidate.input.deleted && candidate.relocationKey != null)
                "（" + candidate.targetKey.id + " が未生成のまま不在であることも確認）"
                else if (source != candidate.targetKey.id) " → " + candidate.targetKey.id else ""
            rows.children += Label(operation + ": " + candidate.targetKey.category + " / " + source + destination)
            val recipe = candidate.recipePreview
            val planned = VBox(6.0)
            if (recipe == null) rows.children += previews.review(candidate.previews)
            else {
                rows.children.addAll(
                    recipeDataReview("比較元", recipe.base, null, previews),
                    recipeDataReview("保存済み", recipe.saved, recipe.localItems, previews),
                    recipeDataReview("最新サーバー", recipe.latest, recipe.serverItems, previews), planned)
            }
            fun refreshPlanned() {
                if (recipe == null) return
                val choices = candidate.merge.conflicts.map { groups[candidate.input.key to it.path]?.selectedToggle }
                val itemConflicts = preview.candidates.filter { it.targetKey.category == EditorDataDescriptors.item.dataType.categoryDirName }.flatMap { item ->
                    item.merge.conflicts.map { groups[item.input.key to it.path]?.selectedToggle }
                }
                if (choices.any { it == null } || itemConflicts.any { it == null }) {
                    planned.children.setAll(Label("反映予定: 競合値をすべて選択してください"))
                    return
                }
                val local = candidate.merge.conflicts.filterIndexed { index, _ -> choices[index]?.userData == true }.mapTo(mutableSetOf()) { it.path }
                val paths = preview.candidates.associate { entry ->
                    entry.input.key to entry.merge.conflicts.filter { conflict ->
                        groups[entry.input.key to conflict.path]?.selectedToggle?.userData == true
                    }.mapTo(mutableSetOf()) { it.path }
                }
                val items = plannedUploadItems(recipe.serverItems, preview.candidates, paths)
                val data = recipe.planned(local)
                planned.children.setAll(if (data == null) Label("反映予定: 文書なし（削除）")
                    else recipeDataReview("反映予定", data, items, previews))
            }
            refreshPlans += ::refreshPlanned
            if (!candidate.baselineKnown) rows.children += Label("サーバー基準未取得: 自動統合しません")
            for (conflict in candidate.merge.conflicts) {
                val group = ToggleGroup()
                groups[candidate.input.key to conflict.path] = group
                group.selectedToggleProperty().addListener { _, _, _ -> refreshPlans.forEach { it() } }
                rows.children += VBox(6.0,
                    Label(conflict.displayName),
                    Label("比較元: " + ConflictValueFormatter.format(conflict.baseValue)).apply { isWrapText = true },
                    RadioButton("保存済み: " + ConflictValueFormatter.format(conflict.localValue)).apply {
                        toggleGroup = group
                        userData = true
                        isWrapText = true
                    },
                    RadioButton("サーバー: " + ConflictValueFormatter.format(conflict.remoteValue)).apply {
                        toggleGroup = group
                        userData = false
                        isWrapText = true
                    })
            }
        }
        refreshPlans.forEach { it() }
        if (unknown) rows.children += unknownChoice
        rows.children += Label("確認後のサーバー変更を完全に排除するものではありません。結果不明の工程は新規要求で再送せず、読戻し・商品の元要求照合で確認します。").apply { isWrapText = true }
        val notifications = EditorSession.notifications
        val conflictScope = notifications.scope(
            preview.candidates.map { it.input.key.source.directory }.distinct().sorted().joinToString(",") + " → " +
                preview.candidates.map { it.targetKey.source.directory }.distinct().sorted().joinToString(","),
            "アップロード競合", preview.candidates.map { it.targetKey.category + "/" + it.targetKey.id }.sorted().joinToString(","))
        val hasConflict = groups.isNotEmpty() || unknown
        if (hasConflict) notifications.condition(conflictScope, "conflict", "保存済み内容とサーバーの比較を確認してください。")
        else notifications.resolve(conflictScope, "conflict")
        val confirmation = Dialog<SavedUploadConfirmation>().apply {
            title = "アップロードの確認"
            initModality(Modality.NONE)
            owner?.let(::initOwner)
            dialogPane.stylesheets += SavedUploadDialog::class.java.getResource(AppScreen.WIDGETS_ONLY.css)!!.toExternalForm()
            dialogPane.buttonTypes.addAll(apply, ButtonType.CANCEL)
            dialogPane.content = ScrollPane(rows).apply {
                isFitToWidth = true
                prefViewportWidth = 780.0
                prefViewportHeight = 520.0
                rows.padding = Insets(12.0)
            }
            val dependencies = groups.values.map { it.selectedToggleProperty() } + unknownChoice.selectedProperty()
            dialogPane.lookupButton(apply).disableProperty().bind(Bindings.createBooleanBinding({
                !unknownChoice.isSelected || groups.values.any { it.selectedToggle == null }
            }, *dependencies.toTypedArray()))
            setResultConverter { button ->
                if (button != apply) null else SavedUploadConfirmation(
                    preview.candidates.associate { candidate ->
                        candidate.input.key to candidate.merge.conflicts.filter { conflict ->
                            groups[candidate.input.key to conflict.path]?.selectedToggle?.userData == true
                        }.mapTo(mutableSetOf()) { it.path }
                    }, unknownChoice.isSelected)
            }
        }.showAndWait().orElse(null)
        if (confirmation != null) notifications.resolve(conflictScope, "conflict")
        return confirmation
    }
}

/** 取消は次の未実行工程にだけ作用し、進行中の結果確認を待ちます。 */
internal class SavedUploadProgress(owner: Stage?, source: String = "") {
    private val notifications = EditorSession.notifications
    private val scope = notifications.scope(source, "アップロード")
    private var operationNotice: NotificationState.Operation? = null
    private val requests = mutableMapOf<String, NotificationState.Operation>()
    private val operations = mutableMapOf<String, SavedUploadOperation>()

    private fun describeStepTarget(step: SavedUploadStep): String {
        val id = step.destination?.let { "${step.key.id} → ${it.id}" } ?: step.key.id
        if (step.key.category != "shops") return id
        val saved = if (step.after == null && step.before != null) "削除" else formatShopPriceSummary(step.after)
        val baseline = formatShopPriceSummary(step.before)
        return "$id（保存値: $saved / 反映基準: $baseline）"
    }

    private fun operationSummary(operation: SavedUploadOperation): String =
        operation.steps.joinToString("、", transform = ::describeStepTarget)

    @Synchronized fun attach(operation: SavedUploadOperation) {
        if (!running || operation.id == operationNotice?.scope?.target) return
        operationNotice?.let(notifications::finish)
        operations[operation.id] = operation
        val summary = operationSummary(operation)
        val text = if (summary.isBlank()) "反映確認中" else "$summary｜反映確認中"
        operationNotice = notifications.start(scope.copy(target = operation.id), "upload:${operation.id}", text)
        requests[operation.id] = operationNotice!!
    }

    @Volatile var cancelled: Boolean = false
        private set
    private var running = true
    private val label = Label("確認した保存済み内容を反映しています…").apply { isWrapText = true }
    private val closeRequest = EventHandler<WindowEvent> { event ->
        if (running) { requestCancel(); event.consume() }
    }
    private val dialog = Dialog<ButtonType>().apply {
        title = "アップロード"
        initModality(Modality.NONE)
        owner?.let(::initOwner)
        dialogPane.stylesheets += SavedUploadProgress::class.java.getResource(AppScreen.WIDGETS_ONLY.css)!!.toExternalForm()
        dialogPane.content = label
        dialogPane.prefWidth = 520.0
        dialogPane.buttonTypes += ButtonType.CANCEL
        dialogPane.lookupButton(ButtonType.CANCEL).addEventFilter(ActionEvent.ACTION) { event ->
            requestCancel()
            event.consume()
        }
        setOnCloseRequest { event -> if (running) { requestCancel(); event.consume() } }
    }

    @Synchronized private fun requestCancel() {
        cancelled = true
        label.text = "取消を要求しました。進行中の反映確認が終わるまでお待ちください。"
        operationNotice?.let { notice ->
            val summary = operations[notice.scope.target]?.let(::operationSummary).orEmpty()
            val prefix = if (summary.isBlank()) "" else "$summary｜"
            notifications.update(notice, "${prefix}取消要求済み・進行中の反映確認を待っています")
        }
    }

    fun show() {
        dialog.show()
        dialog.dialogPane.scene.window.apply {
            removeEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, closeRequest)
            addEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, closeRequest)
        }
    }

    @Synchronized fun update(operation: SavedUploadOperation) {
        if (!running) return
        val notice = requests[operation.id] ?: return
        operations[operation.id] = operation
        val confirmed = operation.steps.count { it.state == SavedUploadState.CONFIRMED }
        val summary = operationSummary(operation)
        val prefix = if (summary.isBlank()) "" else "$summary｜"
        notice.let { notifications.update(it, prefix + if (cancelled) "取消要求済み・反映確認" else "反映確認", confirmed, operation.steps.size) }
        label.text = "反映確認 " + confirmed + " / " + operation.steps.size +
            if (cancelled) "（取消要求済み）" else ""
    }

    @Synchronized fun finish(recorded: List<SavedUploadOperation> = emptyList()) {
        running = false
        operationNotice?.let(notifications::finish)
        requests.forEach { (id, notice) ->
            val result = recorded.singleOrNull { it.id == id }
            val target = scope.copy(target = id)
            if (result?.complete == true) {
                if (notifications.result(notice, "upload:$id", null))
                    notifications.toast(target, "全件の反映を確認しました", NotificationState.Severity.SUCCESS)
            } else {
                val unknown = result == null || result.needsReadback
                val detail = when {
                    result != null -> result.steps.joinToString("、") { "${describeStepTarget(it)}: ${it.state.displayName}" }
                    else -> operations[id]?.steps?.joinToString("、") { "${describeStepTarget(it)}: 結果不明（読戻しが必要）" }
                        ?: "結果不明"
                }
                val next = if (unknown) {
                    "結果不明の要求は自動再送しません。「結果不明の要求を確認・照合…」から同じ要求を読戻しで確認してください。"
                } else {
                    "未反映です。内容を確認して「サーバーへ反映…」からやり直してください。"
                }
                notifications.result(notice, "upload:$id", "$detail｜$next")
            }
        }
        dialog.dialogPane.scene?.window?.removeEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, closeRequest)
        dialog.close()
    }
}
