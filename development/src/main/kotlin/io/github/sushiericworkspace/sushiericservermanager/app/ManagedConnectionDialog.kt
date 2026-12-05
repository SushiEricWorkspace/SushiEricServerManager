package io.github.sushiericworkspace.sushiericservermanager.app

import io.github.sushiericworkspace.sushiericservermanager.communication.managed.*
import io.github.sushiericworkspace.sushiericservermanager.config.FilePath
import io.github.sushiericworkspace.sushiericservermanager.editor.session.EditorSession
import io.github.sushiericworkspace.sushiericservermanager.util.Utility
import io.github.sushiericworkspace.sushiericservermanager.util.Utility.applyCommonStyle
import javafx.animation.PauseTransition
import javafx.application.Platform
import javafx.geometry.Insets
import javafx.scene.control.*
import javafx.scene.layout.FlowPane
import javafx.scene.layout.VBox
import javafx.stage.DirectoryChooser
import javafx.stage.FileChooser
import javafx.stage.Modality
import javafx.stage.Stage
import javafx.util.Duration
import javafx.util.StringConverter
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Properties
import kotlin.concurrent.thread

internal enum class ManagedConnectionPurpose(val label: String, val mode: ManagedMode?) {
    OFFLINE("サーバーを起動せずにデータを編集する", ManagedMode.OFFLINE_PG),
    RUNNING("起動中のサーバーを編集する", ManagedMode.RUNNING),
    LOOKUP("前回の保存結果を確認する", null);
    override fun toString() = label
}

/** 目的に必要な入力を示し、開始時に確認した操作を既存の管理接続へ渡します。 */
internal object ManagedConnectionDialog {
    data class Selection(val profile: ManagedProfile, val lease: ManagedLease? = null, val lookupBackup: ManagedLookupBackup? = null)
    private var service: ManagedConnectionService? = null
    private val settingsFile get() = FilePath.dataDirectory().resolve("development-connection.properties")
    private val settings = Properties()
    private var settingsLoaded = false
    @Volatile private var busy = false
    fun abort() { service?.abort() }

    fun show(ownerStage: Stage): Selection? {
        if (!settingsLoaded) {
            if (settingsFile.isFile) settingsFile.inputStream().use { settings.load(it) }
            settingsLoaded = true
        }
        val purpose = ComboBox<ManagedConnectionPurpose>().apply {
            id = "managed-purpose"; items.setAll(ManagedConnectionPurpose.entries); value = ManagedConnectionPurpose.OFFLINE
        }
        val environments = ComboBox<Path>().apply { id = "managed-environment"; maxWidth = Double.MAX_VALUE }
        environments.converter = object : StringConverter<Path>() {
            override fun toString(path: Path?): String = path?.let { settings.getProperty("environment-name.$it", it.fileName.toString()) } ?: ""
            override fun fromString(text: String): Path = error("一覧から接続先を選んでください。")
        }
        var selectingEnvironment = false
        fun rememberEnvironment(profile: ConnectionProfile) {
            settings.setProperty("registered-environment.${profile.file}", profile.file.toString())
            settings.setProperty("environment-name.${profile.file}", profile.name)
            selectingEnvironment = true
            environments.items.setAll(settings.stringPropertyNames().filter { it.startsWith("registered-environment.") }
                .map { Path.of(settings.getProperty(it)) }.sortedBy { settings.getProperty("environment-name.$it", it.fileName.toString()) })
            environments.value = profile.file
            selectingEnvironment = false
        }
        fun text(value: String = "", controlId: String? = null) = TextField(value).apply { id = controlId }
        fun explanation(value: String = "") = Label(value).apply { isWrapText = true }
        fun field(title: String, control: Control, hint: String) =
            VBox(4.0, Label(title).apply { labelFor = control }, control, explanation(hint))
        val profileLabel = explanation("接続先ファイルを追加してください。")
        val details = explanation()
        val diagnostic = explanation().apply { id = "managed-diagnostic" }
        val status = explanation().apply { id = "managed-status" }
        val responsibility = explanation().apply { id = "managed-responsibility" }
        val instance = ComboBox<JsonObject>().apply { id = "managed-instance"; maxWidth = Double.MAX_VALUE }
        fun instanceText(row: JsonObject): String {
            val name = service?.profile?.instances?.find { it["instanceId"] == row["instanceId"] }?.get("displayName")?.jsonPrimitive?.content
                ?: row.getValue("instanceId").jsonPrimitive.content
            val state = when (row["state"]?.jsonPrimitive?.content) {
                "AVAILABLE" -> "未使用"; "RUNNING" -> "起動中"; "READY" -> "データ準備済み"; "LEASED_STOPPED" -> "停止中"; else -> "担当者の確認が必要"
            }
            return "$name / $state" + if (row["leaseExpired"]?.jsonPrimitive?.boolean == true) " / 使用期限切れ" else ""
        }
        instance.setCellFactory { object : ListCell<JsonObject>() {
            override fun updateItem(item: JsonObject?, empty: Boolean) { super.updateItem(item, empty); text = if (empty || item == null) "" else instanceText(item) }
        } }
        instance.buttonCell = object : ListCell<JsonObject>() {
            override fun updateItem(item: JsonObject?, empty: Boolean) { super.updateItem(item, empty); text = if (empty || item == null) "" else instanceText(item) }
        }
        val handoff = ComboBox<JsonObject>().apply { id = "managed-handoff-choice"; maxWidth = Double.MAX_VALUE }
        fun handoffText(row: JsonObject): String = "起動担当：${row.getValue("owner").jsonPrimitive.content} / " +
            Instant.ofEpochMilli((row.getValue("expiresAt").jsonPrimitive.double * 1000).toLong()).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm:ssまで")) +
            " / ${row.getValue("handoffId").jsonPrimitive.content.takeLast(8)}"
        handoff.setCellFactory { object : ListCell<JsonObject>() {
            override fun updateItem(item: JsonObject?, empty: Boolean) { super.updateItem(item, empty); text = if (empty || item == null) "" else handoffText(item) }
        } }
        handoff.buttonCell = object : ListCell<JsonObject>() {
            override fun updateItem(item: JsonObject?, empty: Boolean) { super.updateItem(item, empty); text = if (empty || item == null) "" else handoffText(item) }
        }
        var offers = emptyList<JsonObject>()
        var preparation: ManagedPreparation? = null
        var preparationInstance: String? = null
        var selectedRecordText: String? = null
        var continueStart: (() -> Unit)? = null
        val recordPath = text(controlId = "managed-preparation-path")
        val choosePreparation = Button("準備ファイルを選択").apply { id = "managed-preparation-record" }
        val preparationFile = explanation("まだ選択していません。")
        val snapshot = text(controlId = "managed-preparation-snapshot")
        val presetOwner = text(controlId = "managed-preset-owner")
        val seed = text("0", "managed-preset-seed")
        val template = text(controlId = "managed-preset-template")
        val clientPython = text(settings.getProperty("clientPython", ""))
        val clientCli = text(settings.getProperty("clientCli", ""))
        val knownHosts = text(settings.getProperty("knownHosts", ""))
        fun clientTools(): ManagedClientTools? = if (listOf(clientPython, clientCli, knownHosts).all { it.text.isNotBlank() })
            ManagedClientTools(Path.of(clientPython.text), Path.of(clientCli.text), Path.of(knownHosts.text)) else null
        fun prefix() = "connection-setup-" + MessageDigest.getInstance("SHA-256")
            .digest(service!!.profile.json.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) } + "."
        fun saveSettings() {
            settingsFile.parentFile.mkdirs()
            settingsFile.outputStream().use { settings.store(it, "development connection (non-secret)") }
        }
        fun loadSettings() {
            preparation = null; preparationInstance = null; selectedRecordText = null
            preparationFile.text = "まだ選択していません。"
            val key = prefix()
            presetOwner.text = settings.getProperty(key + "owner", service!!.profile.operator)
            seed.text = settings.getProperty(key + "seed", "0")
            template.text = settings.getProperty(key + "template", "")
        }
        fun configured(): ManagedServerPreset {
            val selected = requireNotNull(preparation) { "準備ファイルを選んでください。" }
            val seedValue = if (selected.purpose == "NEW_GAME")
                seed.text.toLongOrNull() ?: throw IllegalArgumentException("詳細設定のワールド生成値を整数で入力してください。") else 0L
            return ManagedServerPreset(presetOwner.text, selected.artifactId, seedValue, template.text)
        }
        var result: Selection? = null
        val stage = Stage().apply { initOwner(ownerStage); initModality(Modality.APPLICATION_MODAL); title = "開発用サーバーに接続" }
        val select = Button("接続先ファイルを追加・変更").apply { id = "managed-profile" }
        val save = Button("詳細設定を保存").apply { id = "managed-preset-save" }
        val refresh = Button("状態を更新").apply { id = "managed-refresh" }
        val begin = Button("開始").apply { id = "managed-begin" }
        val resume = Button("割当が終わったら続ける").apply { id = "managed-continue" }
        val stop = Button("サーバーを止める").apply { id = "managed-stop" }
        val release = Button("使用を終了する").apply { id = "managed-release" }
        val reset = Button("初期データから作り直す").apply { id = "managed-reset" }
        val resetFile = Button("作り直し用の準備ファイルを選択").apply { id = "managed-reset-file" }
        val resetFileName = explanation().apply { textProperty().bind(preparationFile.textProperty()) }
        val startReason = explanation().apply { id = "managed-begin-reason" }
        val stopReason = explanation()
        val releaseReason = explanation()
        val resetReason = explanation()
        val profileReason = explanation()
        val refreshReason = explanation()
        val saveReason = explanation()
        val recordReason = explanation()
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        var changing = false
        fun cancelPending() { cancelled.set(true) }
        val cancel = Button("閉じる").apply { setOnAction { cancelPending(); stage.close() } }
        stage.setOnCloseRequest { event -> if (busy && changing) event.consume() else cancelPending() }
        val progress = ProgressBar(0.0).apply { prefWidth = 360.0 }
        val progressText = explanation().apply { id = "managed-progress-percent" }
        val progressRow = VBox(4.0, progressText, progress)
        val preparationInputs = VBox(8.0,
            field("準備ファイル", recordPath, "運用担当者から受け取った、このテストサーバーで使用するデータを許可するファイルを選んでください。"),
            choosePreparation, recordReason, preparationFile).apply { id = "managed-preparation-input" }
        val handoffInput = field("起動担当者から受け取る接続", handoff, "表示された担当者と期限を確認して選んでください。")
        val seedInput = field("ワールドの生成値（seed）", seed, "新しいゲームデータの作成時だけ使用します。既定値は0です。")
        val templateInput = field("登録済み初期データ（template ID）", template, "運用担当者が承認した初期データのIDです。バックアップから復元する場合は不要です。")
        val snapshotInput = field("復元元バックアップ（snapshot ID）", snapshot, "運用担当者から受け取ったIDを入力します。空欄なら登録済み初期データを使います。")
        fun visible(node: javafx.scene.Node, shown: Boolean) { node.isVisible = shown; node.isManaged = shown }
        fun disable(button: Button, reason: Label, message: String) {
            button.isDisable = message.isNotEmpty(); reason.text = message; visible(reason, message.isNotEmpty())
        }
        fun display() {
            val current = service
            val row = instance.value
            val state = row?.get("state")?.jsonPrimitive?.content
            val loan = current?.lease
            val held = loan != null && loan.state != ManagedLease.State.DETACHED
            val reconnectable = loan?.state == ManagedLease.State.DETACHED && loan.instanceId == row?.get("instanceId")?.jsonPrimitive?.content
                && row["owner"]?.jsonPrimitive?.content == loan.owner && row["epoch"] == loan.token["epoch"]
                && row["generation"] == loan.token["expectedGeneration"] && row["leaseExpired"]?.jsonPrimitive?.boolean == false
            val usable = current != null && !current.uncertain && loan?.state != ManagedLease.State.UNKNOWN && EditorSession.connection == null
            val owned = usable && loan?.source == ManagedLease.Source.MANAGER && loan.state == ManagedLease.State.ACTIVE && loan.instanceId == row?.get("instanceId")?.jsonPrimitive?.content
            val lookup = purpose.value == ManagedConnectionPurpose.LOOKUP
            val bound = row?.get("generationBound") == JsonPrimitive(true)
            val needsPreparation = !lookup && state != "RUNNING" && !(owned && bound)
            profileLabel.text = current?.profile?.let { it.name + " / " + it.json.getValue("host").jsonPrimitive.content } ?: "接続先ファイルを追加してください。"
            details.text = current?.profile?.let { it.description + "\n承認参照：" + it.json.getValue("approval").jsonObject.getValue("reference").jsonPrimitive.content +
                (loan?.let { active -> "\n" + active.responsibility } ?: "") } ?: ""
            responsibility.text = when {
                current?.uncertain == true || loan?.state == ManagedLease.State.UNKNOWN -> "操作の結果を確認できません。記録と編集内容を残して運用担当者に連絡してください。"
                loan?.source == ManagedLease.Source.MANAGER -> "このアプリが使用期限を更新します。編集をやめてもサーバーは止まりません。作業後に停止し、使用を終了してください。"
                loan?.source == ManagedLease.Source.HANDOFF || handoff.value != null -> "停止と使用終了は起動担当者が行います。このアプリは編集接続だけを閉じます。"
                else -> "接続先と目的を選び、必要なファイルを選んで「開始」を押してください。"
            }
            if (current?.preparationState == ManagedConnectionService.PreparationState.ALLOCATION_REQUIRED)
                responsibility.text += "\n運用担当者の作業を待っています。担当者に、このテストサーバーで準備ファイルのデータ使用許可を完了するよう依頼してください。終わったら続行してください。"
            if (owned && !loan.offlineEditCandidate)
                responsibility.text += "\n新しいデータは、初回の起動と正常停止を終えてから、サーバーを起動せずに編集できます。"
            val message = when {
                busy -> "処理が終わるまでお待ちください。"
                current == null -> "接続先ファイルを追加して選んでください。"
                !lookup && !usable -> "使用状態を確認できません。編集を閉じるか、運用担当者に確認してください。"
                lookup && EditorSession.connection != null -> "現在の編集接続を閉じてください。"
                continueStart != null -> "運用担当者の作業が終わったら、続行ボタンを押してください。"
                lookup -> ""
                row == null -> "使用するテストサーバーを選んでください。"
                purpose.value == ManagedConnectionPurpose.OFFLINE && state == "RUNNING" -> "サーバーを止めるか、起動中のサーバーを編集する目的を選んでください。"
                owned && purpose.value == ManagedConnectionPurpose.OFFLINE && bound && !loan.offlineEditCandidate -> "初回はサーバーを起動し、正常に停止してから編集できます。"
                owned && !loan.canRelease -> "編集接続と前回の保存結果を確認してください。"
                state == "RUNNING" && !held && handoff.value == null && !reconnectable -> "起動担当者に編集接続の受け渡しを依頼してください。"
                !owned && state != "RUNNING" && (held || state != "AVAILABLE" || row["owner"] != JsonNull || row["leaseExpired"] != JsonPrimitive(false)) -> "このサーバーは使用できません。状態を更新するか、運用担当者に確認してください。"
                needsPreparation && (preparation == null || preparationInstance != row["instanceId"]?.jsonPrimitive?.content || selectedRecordText != recordPath.text) -> "運用担当者から受け取った準備ファイルを選んでください。"
                needsPreparation -> try { preparation!!.plan(configured(), row["generation"] != JsonNull, snapshot.text); "" } catch (error: IllegalArgumentException) { error.message ?: "詳細設定を確認してください。" }
                else -> ""
            }
            disable(begin, startReason, message)
            visible(preparationInputs, needsPreparation)
            visible(seedInput, needsPreparation && preparation?.purpose == "NEW_GAME")
            visible(templateInput, needsPreparation && preparation?.purpose == "RESTORE_EMPTY" || owned && state == "LEASED_STOPPED")
            visible(snapshotInput, needsPreparation && preparation?.purpose == "RESTORE_EMPTY")
            visible(handoffInput, !lookup && purpose.value == ManagedConnectionPurpose.RUNNING && handoff.items.size > 1 && !held)
            visible(resume, continueStart != null)
            resume.isDisable = busy || !usable
            disable(select, profileReason, if (busy || held || current?.uncertain == true) "使用中の接続先は変更できません。作業を終えてから変更してください。" else "")
            disable(save, saveReason, if (busy || held || current == null || current.uncertain) "接続先を選び、使用していないときに保存できます。" else "")
            disable(refresh, refreshReason, if (busy || current == null) "接続先を選び、処理が終わってから更新できます。" else "")
            disable(choosePreparation, recordReason, if (busy || !usable || continueStart != null) "使用状態の確認中や待機中は準備ファイルを変更できません。" else "")
            disable(stop, stopReason, if (busy || !owned || state != "RUNNING" || !loan.canRelease) "このアプリで使用中のサーバーを、編集接続を閉じてから停止できます。" else "")
            disable(release, releaseReason, if (busy || !owned || state !in setOf("READY", "LEASED_STOPPED") || !loan.canRelease) "このアプリで使用中のサーバーを、編集を閉じて停止した後に終了できます。" else "")
            disable(reset, resetReason, if (busy || !owned || state != "LEASED_STOPPED" || !loan.canRelease || template.text.isBlank() || preparation == null || selectedRecordText != recordPath.text || current.preparationState == ManagedConnectionService.PreparationState.ALLOCATION_REQUIRED)
                "編集を閉じて停止し、準備ファイルと詳細設定の初期データを確認してください。" else "")
            visible(stop, !lookup && loan?.source == ManagedLease.Source.MANAGER && state == "RUNNING")
            visible(release, !lookup && loan?.source == ManagedLease.Source.MANAGER)
            visible(stopReason, stop.isVisible && stop.isDisable)
            visible(releaseReason, release.isVisible && release.isDisable)
            visible(reset, !lookup && loan?.source == ManagedLease.Source.MANAGER)
            visible(resetReason, reset.isVisible && reset.isDisable)
            visible(resetFile, reset.isVisible)
            visible(resetFileName, reset.isVisible)
            resetFile.isDisable = busy || !usable || continueStart != null
            visible(progressRow, progressText.text.isNotEmpty())
            environments.isDisable = busy || held || current?.uncertain == true
            purpose.isDisable = busy || continueStart != null
            instance.isDisable = busy || held
            handoff.isDisable = busy || held
            recordPath.isDisable = choosePreparation.isDisable
            listOf(presetOwner, seed, template, snapshot, clientPython, clientCli, knownHosts).forEach { it.isDisable = busy || held }
            template.isDisable = busy || !usable || continueStart != null
            cancel.isDisable = busy && changing
        }
        fun updateProgress(completed: Int, total: Int, message: String) {
            Platform.runLater { if (!cancelled.get()) {
                progress.progress = completed.toDouble() / total
                progressText.text = "段階 ${minOf(completed + 1, total)}/$total"
                status.text = message
            } }
        }
        fun updateHandoffs() {
            val selected = handoff.value?.get("handoffId")
            handoff.items.setAll(offers.filter { it["instanceId"] == instance.value?.get("instanceId") })
            val previous = handoff.items.find { it["handoffId"] == selected }
            if (previous != null) handoff.value = previous else if (handoff.items.size == 1) handoff.selectionModel.selectFirst() else handoff.selectionModel.clearSelection()
        }
        fun background(mutating: Boolean = true, message: String, action: () -> (() -> Unit)) {
            check(!busy)
            busy = true; changing = mutating; status.text = message; diagnostic.text = ""
            if (mutating) { progress.progress = 0.0; progressText.text = "段階 1/4" }
            display()
            thread(isDaemon = true, name = "managed-profile-action") {
                try {
                    val complete = action()
                    Platform.runLater { if (!cancelled.get()) { complete(); display() } else if (mutating) service?.abort() }
                } catch (error: Exception) {
                    Platform.runLater { if (!cancelled.get()) {
                        status.text = if (mutating) "操作を完了できませんでした。記録と編集内容を残して運用担当者に連絡してください。"
                            else "ファイルまたは接続先を確認できませんでした。詳細設定を確認し、必要なら運用担当者に連絡してください。"
                        diagnostic.text = (error as? SupervisorFailure)?.code ?: error.message.orEmpty()
                        display()
                    } }
                } finally { Platform.runLater { busy = false; changing = false; if (!cancelled.get()) display() } }
            }
        }
        fun refreshRows(selectedId: String?, load: Boolean = false): () -> Unit {
            val rows = service!!.instances()
            val received = service!!.handoffs(rows)
            return {
                if (load) { loadSettings(); rememberEnvironment(service!!.profile) }
                offers = received; instance.items.setAll(rows)
                val id = service!!.lease?.instanceId ?: selectedId ?: settings.getProperty(prefix() + "instance")
                instance.value = rows.find { it["instanceId"]?.jsonPrimitive?.content == id } ?: rows.firstOrNull()
                updateHandoffs()
            }
        }
        fun connection(loan: ManagedLease, mode: ManagedMode): () -> Unit {
            val selected = Selection(loan.connectionProfile(service!!.profile, mode), loan)
            return { result = selected; stage.close() }
        }
        fun confirm(message: String): Boolean = Alert(Alert.AlertType.CONFIRMATION, message, ButtonType.OK, ButtonType.CANCEL)
            .apply { initOwner(stage); headerText = null; applyCommonStyle() }.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK
        fun runBegin(id: String, mode: ManagedMode, configured: ManagedServerPreset?, selected: ManagedPreparation?, snapshotId: String, offered: JsonObject?, continuing: Boolean = false) {
            background(message = "接続先と使用するデータを確認しています。") {
                val outcome = service!!.begin(id, mode, configured, selected, snapshotId, offered, continuing, ::updateProgress)
                val refreshed = refreshRows(id)
                val connected = if (outcome == ManagedConnectionService.BeginResult.CONNECT) connection(service!!.lease!!, mode) else null
                return@background {
                    refreshed()
                    when (outcome) {
                        ManagedConnectionService.BeginResult.WAITING_FOR_PERMISSION -> {
                            continueStart = { runBegin(id, mode, configured, selected, snapshotId, offered, true) }
                            status.text = "運用担当者の作業を待っています。準備ファイルのデータ使用許可を担当者に依頼してください。"
                            progressText.text = "段階 2/4：運用担当者の作業待ち"
                        }
                        ManagedConnectionService.BeginResult.DATA_READY -> {
                            continueStart = null
                            status.text = "データの準備が完了しました。初回は「起動中のサーバーを編集する」で起動し、正常に停止してから、起動せずに編集できます。"
                            progressText.text = "段階 4/4：データ準備完了"
                        }
                        ManagedConnectionService.BeginResult.CONNECT -> { continueStart = null; connected!!() }
                    }
                }
            }
        }
        instance.valueProperty().addListener { _, _, row ->
            updateHandoffs(); display()
            if (row != null && service != null) { settings.setProperty(prefix() + "instance", row.getValue("instanceId").jsonPrimitive.content); saveSettings() }
        }
        purpose.valueProperty().addListener { _, _, _ -> display() }
        listOf(recordPath, snapshot, seed, template, presetOwner).forEach { it.textProperty().addListener { _, _, _ -> display() } }
        handoff.valueProperty().addListener { _, _, _ -> display() }
        environments.valueProperty().addListener { _, _, file ->
            if (!selectingEnvironment && file != null) {
                val tools = clientTools()
                background(false, "接続先を確認しています。") {
                    service?.profile?.closeUnused()
                    service = ManagedConnectionService(ConnectionProfile.load(file, tools))
                    val complete = refreshRows(null, true)
                    return@background { complete(); settings.setProperty("profile", file.toString()); saveSettings() }
                }
            }
        }
        select.setOnAction {
            val file = FileChooser().apply { title = "運用担当者から受け取った接続先ファイルを選択"; extensionFilters.add(FileChooser.ExtensionFilter("接続先ファイル", "*.json")) }.showOpenDialog(stage) ?: return@setOnAction
            val tools = clientTools()
            background(false, "接続先を確認しています。") {
                service?.profile?.closeUnused()
                service = ManagedConnectionService(ConnectionProfile.load(file.toPath(), tools))
                val complete = refreshRows(null, true)
                return@background {
                    complete(); settings.setProperty("profile", file.absolutePath)
                    settings.setProperty("clientPython", clientPython.text); settings.setProperty("clientCli", clientCli.text); settings.setProperty("knownHosts", knownHosts.text); saveSettings()
                }
            }
        }
        save.setOnAction {
            val key = prefix()
            settings.setProperty(key + "owner", presetOwner.text); settings.setProperty(key + "seed", seed.text); settings.setProperty(key + "template", template.text)
            settings.setProperty("clientPython", clientPython.text); settings.setProperty("clientCli", clientCli.text); settings.setProperty("knownHosts", knownHosts.text)
            saveSettings(); status.text = "詳細設定を保存しました。"
        }
        refresh.setOnAction {
            val id = instance.value?.get("instanceId")?.jsonPrimitive?.content
            background(false, status.text.ifEmpty { "接続先の状態を確認しています。" }) { refreshRows(id) }
        }
        choosePreparation.setOnAction {
            val id = instance.value?.get("instanceId")?.jsonPrimitive?.content ?: return@setOnAction
            val file = if (recordPath.text.isNotBlank()) File(recordPath.text) else FileChooser().apply {
                title = "運用担当者から受け取った準備ファイルを選択"; extensionFilters.add(FileChooser.ExtensionFilter("準備ファイル", "*.json"))
            }.showOpenDialog(stage) ?: return@setOnAction
            recordPath.text = file.path; preparation = null; selectedRecordText = null
            val pathText = recordPath.text
            val profile = service!!.profile
            background(false, "準備ファイルを確認しています。") {
                val selected = ManagedPreparation.load(profile, file.toPath(), id)
                return@background { preparation = selected; preparationInstance = id; selectedRecordText = pathText; preparationFile.text = file.name; status.text = "準備ファイルを確認しました。「開始」を押してください。" }
            }
        }
        resetFile.setOnAction { recordPath.clear(); choosePreparation.fire() }
        begin.setOnAction {
            if (purpose.value == ManagedConnectionPurpose.LOOKUP) {
                fun file(title: String) = FileChooser().apply { this.title = title; extensionFilters.add(FileChooser.ExtensionFilter("保存記録", "*.json")) }.showOpenDialog(stage)
                val original = file("前回の保存記録（host-original.json）を選択") ?: return@setOnAction
                val record = file("前回の使用記録（完了した操作のJSON）を選択") ?: return@setOnAction
                val documents = DirectoryChooser().apply { title = "前回の保存元と宛先を保管したバックアップフォルダーを選択" }.showDialog(stage) ?: return@setOnAction
                val local = DirectoryChooser().apply { title = "前回のローカル保存先フォルダーを選択" }.showDialog(stage) ?: return@setOnAction
                val current = service!!.profile
                val owner = presetOwner.text
                if (!confirm("前回の保存結果だけを確認します。新しい編集や保存の再送はしません。選んだ記録とバックアップは保持します。")) return@setOnAction
                background(message = "前回の保存結果を確認する接続を準備しています。") {
                    val selected = Selection(current.lookupProfile(record.toPath(), owner), lookupBackup = ManagedLookupBackup(original, documents, local))
                    return@background { result = selected; stage.close() }
                }
            } else {
                val row = instance.value
                val id = row.getValue("instanceId").jsonPrimitive.content
                val mode = purpose.value.mode!!
                val needsPreparation = row["state"] != JsonPrimitive("RUNNING") && (service!!.lease == null || row["generationBound"] != JsonPrimitive(true))
                val selected = if (needsPreparation) preparation!! else null
                val configured = if (needsPreparation) configured() else null
                val snapshotId = snapshot.text
                val offered = handoff.value
                val preparationText = if (selected == null) "準備済みのデータを使います。" else
                    if (selected.purpose == "NEW_GAME") "選んだ準備ファイルで新しいゲームデータを作成します（ワールド生成値：${configured!!.seed}）。運用担当者のデータ使用許可を待ちます。" else
                        if (snapshotId.isNotEmpty()) "バックアップ $snapshotId から別のデータを準備します。元のデータは保持します。" else
                            "登録済み初期データ ${configured!!.templateId} から別のデータを準備します。元のデータは保持します。"
                val ending = if (mode == ManagedMode.RUNNING) "必要ならサーバーを起動し、その後に編集へ接続します。" else
                    "サーバー本体は起動しません。新しいゲームデータは、初回の起動と正常停止を終えるまで編集できません。"
                if (!confirm("接続先：${service!!.profile.name} / ${service!!.profile.json.getValue("host").jsonPrimitive.content}\n${instanceText(row)}を使用します。\n準備ファイル：${if (selected == null) "不要" else preparationFile.text}\n$preparationText\n$ending\nこの条件での操作を承認し、Minecraft EULAに同意して開始します。")) return@setOnAction
                runBegin(id, mode, configured, selected, snapshotId, offered)
            }
        }
        resume.setOnAction { val action = continueStart ?: return@setOnAction; continueStart = null; action() }
        stop.setOnAction {
            val id = service!!.lease!!.instanceId
            background(message = "データを保存してサーバーを止めています。") {
                service!!.lease!!.runtime("stop"); val complete = refreshRows(id)
                return@background { complete(); status.text = "サーバーを停止しました。編集を再開するか、使用を終了できます。" }
            }
        }
        reset.setOnAction {
            val current = service!!; val id = current.lease!!.instanceId
            val selected = preparation!!; val preset = configured()
            if (!confirm("登録済み初期データ ${preset.templateId} からデータを作り直します。元のデータは保持し、サーバーは起動しません。Minecraft EULAに同意し、この操作を承認します。")) return@setOnAction
            background(message = "初期データから作り直しています。") {
                selected.verify(current.profile, id)
                current.reset(id, preset, ::updateProgress); val complete = refreshRows(id)
                return@background { complete(); status.text = "データを作り直しました。開始ボタンで編集へ進めます。" }
            }
        }
        release.setOnAction {
            if (!confirm("このテストサーバーの使用を終了します。編集接続を閉じたことを確認します。データとバックアップは保持します。")) return@setOnAction
            val id = service!!.lease!!.instanceId
            background(message = "テストサーバーの使用を終了しています。") {
                service!!.releaseStopped(id)
                val profile = service!!.profile; profile.closeUnused()
                service = ManagedConnectionService(ConnectionProfile.load(profile.file, profile.tools))
                val complete = refreshRows(null, true)
                return@background { continueStart = null; complete(); status.text = "使用を終了しました。データとバックアップは保持しています。" }
            }
        }
        val sshSettings = TitledPane("別PCへの接続ツール（SSH）", VBox(6.0,
            field("このPCのPython 3.12", clientPython, "接続を仲介する実行ファイルの絶対パスです。"),
            field("このPCの管理CLI", clientCli, "運用担当者が指定した管理CLIの絶対パスです。接続先PCのパスではありません。"),
            field("確認済みknown_hosts", knownHosts, "接続先のホスト鍵を確認済みのファイルを指定します。自動登録はしません。"))).apply { isExpanded = false }
        val advanced = TitledPane("詳細設定", VBox(8.0,
            field("使用者（owner）", presetOwner, "接続先で承認された運用者を既定にします。通常は変更不要です。"),
            seedInput, templateInput, snapshotInput, sshSettings, save, saveReason, resetFile, resetFileName, reset, resetReason,
            TitledPane("接続先情報・診断", VBox(8.0, details, diagnostic)).apply { isExpanded = false })).apply { isExpanded = false }
        val form = VBox(12.0,
            explanation("開発用サーバーのデータを編集します。目的に必要な項目を選んで開始してください。"),
            field("何をしますか", purpose, "このPCだけで編集する場合は、前の画面でオフラインモードを選んでください。"),
            field("接続先", environments, "運用担当者から受け取った接続先ファイルを追加し、接続先を選んでください。"), select, profileReason, profileLabel,
            field("使用するテストサーバー", instance, "接続先に登録されたテストサーバーを選んでください。").apply { id = "managed-instance-input" },
            handoffInput, preparationInputs, begin, startReason, resume, progressRow, status, responsibility,
            FlowPane(8.0, 8.0, stop, release, refresh), stopReason, releaseReason, refreshReason, advanced, cancel)
            .apply { styleClass.add("common-root"); padding = Insets(16.0) }
        stage.scene = Utility.createScene(AppScreen.WIDGETS_ONLY, 740.0, 620.0, customRoot = ScrollPane(form).apply {
            isFitToWidth = true; styleClass.add("managed-connection")
        }).apply { stylesheets.add(requireNotNull(ManagedConnectionDialog::class.java.getResource("/css/managed/connection.css")).toExternalForm()) }
        purpose.valueProperty().addListener { _, _, value -> visible(form.lookup("#managed-instance-input"), value != ManagedConnectionPurpose.LOOKUP) }
        display()
        val waiting = PauseTransition(Duration.millis(100.0))
        fun initialRefresh() {
            if (cancelled.get()) return
            if (busy) { waiting.setOnFinished { initialRefresh() }; waiting.play(); return }
            if (service != null || settings.getProperty("profile") != null) {
                val remembered = settings.getProperty("profile"); val tools = clientTools()
                background(false, "接続先の状態を確認しています。") {
                    if (service == null) service = ManagedConnectionService(ConnectionProfile.load(Path.of(remembered), tools))
                    refreshRows(null, true)
                }
            }
        }
        initialRefresh(); stage.showAndWait(); waiting.stop()
        return result
    }
}
