package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*

/** 画面の明示操作だけを貸出へ変換します。UNKNOWNや保持中の貸出を再acquireしません。 */
class ManagedConnectionService(val profile: ConnectionProfile, private val client: SupervisorClient = profile.client()) {
    var lease: ManagedLease? = null
        private set
    private var handoffId: String? = null
    internal var preparationState: PreparationState? = null
        private set
    @Volatile var uncertain = profile.pendingManagerOperation
        private set
    /** プロファイルの候補だけを返し、貸出tokenは列挙しません。 */
    fun instances(): List<JsonObject> {
        val candidates = profile.instances.map { it.getValue("instanceId").jsonPrimitive.content }.toSet()
        return client.request("list", buildJsonObject {}, operationId()).getValue("instances").jsonArray.map { it.jsonObject }
            .filter { it["instanceId"]?.jsonPrimitive?.content in candidates }
    }
    /** 同じprivate保存先からmanager宛ての期限内OFFERED記録を取得します。秘密tokenは返しません。 */
    fun handoffs(rows: List<JsonObject> = instances()): List<JsonObject> =
        profile.bridge("offers").getValue("offers").jsonArray.map { it.jsonObject }.filter { offered ->
            rows.any { row ->
                row["instanceId"] == offered["instanceId"] && row["owner"] == offered["owner"]
                    && row["epoch"] == offered["epoch"] && row["generation"] == offered["expectedGeneration"]
                    && row["runId"] == offered["runId"] && row["nonce"] == offered["nonce"]
                    && row["state"]?.jsonPrimitive?.content == "RUNNING" && row["leaseExpired"]?.jsonPrimitive?.boolean == false
                    && row["generationBound"]?.jsonPrimitive?.boolean == true
                    && row["writerSessions"]?.jsonArray?.none { it.jsonObject["status"]?.jsonPrimitive?.content == "UNKNOWN" } == true
            }
        }

    /** 選んだ枠へ明示接続します。保持貸出を再利用し、正常切断済みの引継ぎは同じ貸出へ再発行します。 */
    fun connect(instance: String, handoff: JsonObject?, mode: ManagedMode = ManagedMode.RUNNING): ManagedLease {
        check(!uncertain)
        lease?.let { current ->
            if (current.state != ManagedLease.State.DETACHED) {
                check(current.instanceId == instance)
                current.ensureActive()
                check(mode != ManagedMode.OFFLINE_PG || current.offlineEditCandidate) { "新規ゲームの準備直後は停止中PG編集できません。正式な保存済み世代が必要です。" }
                return current
            }
            if (current.instanceId == instance) {
                val payload = buildJsonObject { put("handoffId", checkNotNull(handoffId)); put("owner", current.owner) }
                val operation = operationId()
                try {
                    journal("reconnect", payload, operation, null)
                    val offered = profile.bridge("reoffer", payload, operation)
                    journal("reconnect", payload, operation, offered)
                    lease = null
                    return claim(offered.getValue("handoffId").jsonPrimitive.content, current.owner, "manager")
                } catch (error: Exception) { uncertain = true; throw error }
            }
            lease = null
            handoffId = null
        }
        require(mode == ManagedMode.RUNNING) { "停止中PG編集にはManagerが保持する貸出を選択してください。" }
        require(handoff != null) { "起動側でManagerへの引継ぎを発行してください。" }
        val selected = handoffs().single { it["handoffId"] == handoff["handoffId"] && it["instanceId"]?.jsonPrimitive?.content == instance }
        return claim(selected.getValue("handoffId").jsonPrimitive.content, selected.getValue("owner").jsonPrimitive.content, "manager")
    }

    /** 起動の進捗は、環境照合・貸出確認・世代準備・起動の完了工程数です。所要時間を推定しません。 */
    fun start(instance: String, preset: ManagedServerPreset, onProgress: (Int, Int, String) -> Unit = { _, _, _ -> }) {
        check(!uncertain)
        check(preparationState != PreparationState.ALLOCATION_REQUIRED) { "承認済み準備記録から正式準備を完了してください。" }
        onProgress(0, 4, "接続先とテストサーバーを確認しています。")
        val loan = prepareLease(instance, preset, onProgress)
        onProgress(3, 4, "サーバーを起動しています。")
        loan.runtime("start")
        onProgress(4, 4, "起動が完了しました。")
    }

    /** 貸出照合・templateからの準備・新世代照合の完了工程数を通知します。起動は別操作です。 */
    fun reset(instance: String, preset: ManagedServerPreset, onProgress: (Int, Int, String) -> Unit = { _, _, _ -> }) {
        check(!uncertain)
        check(preparationState != PreparationState.ALLOCATION_REQUIRED) { "承認済み準備記録から正式準備を完了してください。" }
        val loan = checkNotNull(lease)
        check(loan.source == ManagedLease.Source.MANAGER && loan.instanceId == instance)
        val preparation = preset.preparation(true)
        onProgress(0, 3, "使用中のテストサーバーを確認しています。")
        val checked = loan.checkLease()
        check(checked["state"]?.jsonPrimitive?.content == "LEASED_STOPPED")
        onProgress(1, 3, "初期データから作り直しています。完了まで数分かかります。")
        loan.prepareGeneration(preparation.first, preparation.second)
        onProgress(2, 3, "準備したデータを確認しています。")
        check(loan.checkLease()["state"]?.jsonPrimitive?.content == "READY")
        onProgress(3, 3, "データを作り直しました。開始ボタンで編集へ進めます。")
    }

    internal enum class PreparationState { ALLOCATION_REQUIRED, PREPARED }

    /** NEW_GAMEの初回は借用で止め、同じ貸出への正式割当後に明示準備します。起動・接続は別操作です。 */
    internal fun prepareStopped(instance: String, preset: ManagedServerPreset, preparation: ManagedPreparation,
        snapshotId: String = "", onProgress: (Int, Int, String) -> Unit = { _, _, _ -> }): PreparationState {
        check(!uncertain)
        onProgress(0, 4, "接続先と準備ファイルを確認しています。")
        val row = instances().single { it["instanceId"]?.jsonPrimitive?.content == instance }
        preparation.verify(profile, instance)
        val plan = preparation.plan(preset, row["generation"] != JsonNull, snapshotId)
        if (preparation.purpose == "NEW_GAME" && lease == null) {
            onProgress(1, 4, "テストサーバーの使用を開始しています。")
            val loan = borrow(instance, preset.owner)
            check(loan.token["expectedGeneration"] == row["generation"]) { "借用時に世代が変わりました。準備は送信していません。" }
            val checked = loan.checkLease()
            if (checked["state"] != JsonPrimitive("LEASED_STOPPED") || checked["generationBound"] != JsonPrimitive(false)) {
                loan.holdUnknown()
                error("正式割当前の貸出状態を確認できません。")
            }
            onProgress(4, 4, "運用担当者の作業を待っています。担当者に、このテストサーバーで準備ファイルのデータ使用許可を完了するよう依頼してください。")
            preparationState = PreparationState.ALLOCATION_REQUIRED
            return PreparationState.ALLOCATION_REQUIRED
        }
        val loan = prepareLease(instance, preset, onProgress, plan)
        onProgress(3, 4, "準備したデータを確認しています。")
        try {
            val checked = loan.checkLease()
            check(checked["state"]?.jsonPrimitive?.content in setOf("READY", "LEASED_STOPPED")
                && checked["generationBound"]?.jsonPrimitive?.boolean == true)
        } catch (error: Exception) { loan.holdUnknown(); throw error }
        onProgress(4, 4, if (loan.offlineEditCandidate)
            "データの準備が完了しました。編集できることを確認しています。"
            else "新しいデータを準備しました。初回はサーバーを起動して正常に停止した後に編集できます。")
        preparationState = PreparationState.PREPARED
        return PreparationState.PREPARED
    }

    internal enum class BeginResult { WAITING_FOR_PERMISSION, DATA_READY, CONNECT }

    /**
     * 開始時に確認した条件を順に実行します。既存照会には割当完了の証明がないため、待機後は明示の続行が必要です。
     * continueAfterPermissionは再開の意思だけを表し、完了証明の検査は既存のprepare/reset/restoreへ委譲します。
     */
    internal fun begin(instance: String, mode: ManagedMode, preset: ManagedServerPreset?,
        preparation: ManagedPreparation?, snapshot: String, handoff: JsonObject?,
        continueAfterPermission: Boolean = false, onProgress: (Int, Int, String) -> Unit = { _, _, _ -> }): BeginResult {
        check(!uncertain)
        val row = instances().single { it["instanceId"]?.jsonPrimitive?.content == instance }
        if (mode == ManagedMode.RUNNING && row["state"] == JsonPrimitive("RUNNING")) {
            onProgress(3, 4, "編集接続を確認しています。")
            connect(instance, handoff, mode)
            return BeginResult.CONNECT
        }
        val current = lease
        if (current == null || row["generationBound"] != JsonPrimitive(true)) {
            if (preparationState == PreparationState.ALLOCATION_REQUIRED && !continueAfterPermission)
                return BeginResult.WAITING_FOR_PERMISSION
            val result = prepareStopped(instance, requireNotNull(preset), requireNotNull(preparation), snapshot, onProgress)
            if (result == PreparationState.ALLOCATION_REQUIRED) return BeginResult.WAITING_FOR_PERMISSION
        } else {
            check(current.instanceId == instance && current.source == ManagedLease.Source.MANAGER)
            current.checkLease()
        }
        if (mode == ManagedMode.RUNNING) {
            onProgress(3, 4, "サーバーを起動しています。")
            checkNotNull(lease).runtime("start")
        } else if (!checkNotNull(lease).offlineEditCandidate) {
            onProgress(4, 4, "データを準備しました。初回はサーバーを起動して正常に停止した後に編集できます。")
            return BeginResult.DATA_READY
        }
        onProgress(4, 4, "編集接続を確認しています。")
        connect(instance, null, mode)
        return BeginResult.CONNECT
    }

    /** 自身の停止中貸出だけを照合して返します。writerと元保存の未解決結果があれば送信しません。 */
    fun releaseStopped(instance: String) {
        check(!uncertain)
        val loan = checkNotNull(lease)
        check(loan.source == ManagedLease.Source.MANAGER && loan.instanceId == instance)
        loan.ensureActive()
        check(loan.canRelease) { "編集接続または元保存の未解決結果を保全しています。" }
        val checked = loan.checkLease()
        check(checked["state"]?.jsonPrimitive?.content in setOf("READY", "LEASED_STOPPED"))
        loan.release()
    }

    private fun prepareLease(instance: String, preset: ManagedServerPreset,
        onProgress: (Int, Int, String) -> Unit, fixedPlan: Pair<String, JsonObject>? = null): ManagedLease {
        val row = instances().single { it["instanceId"]?.jsonPrimitive?.content == instance }
        val current = lease
        onProgress(1, 4, if (current == null) "テストサーバーの使用を開始しています。" else "使用中のテストサーバーを確認しています。")
        return if (current == null) {
            check(row["state"]?.jsonPrimitive?.content == "AVAILABLE" && row["owner"] == JsonNull)
            val preparation = fixedPlan ?: preset.preparation(row["generation"] != JsonNull)
            borrow(instance, preset.owner).also {
                check(it.token["expectedGeneration"] == row["generation"]) { "借用時に世代が変わりました。準備を送信していません。同じ貸出を確認して返却してください。" }
                onProgress(2, 4, "データを準備しています。完了まで数分かかります。")
                it.prepareGeneration(preparation.first, preparation.second)
            }
        } else {
            check(current.source == ManagedLease.Source.MANAGER && current.instanceId == instance)
            val checked = current.checkLease()
            check(checked["state"]?.jsonPrimitive?.content in setOf("READY", "LEASED_STOPPED"))
            onProgress(2, 4, "使用するデータを確認しています。")
            if (checked["generationBound"]?.jsonPrimitive?.boolean != true) {
                val preparation = fixedPlan ?: preset.preparation(checked["generation"] != JsonNull)
                current.prepareGeneration(preparation.first, preparation.second)
            }
            current
        }
    }

    private fun journal(command: String, payload: JsonObject, operation: String, result: JsonObject?) {
        profile.bridge(if (result == null) "journal" else "finish", buildJsonObject {
            if (result == null) { put("operation", command); put("payload", payload) } else put("result", result)
        }, operation)
    }
    /** AVAILABLEを明示借用し、送信前にprivate記録を残します。起動は行いません。 */
    fun borrow(instance: String, owner: String): ManagedLease {
        check(lease == null && !uncertain)
        require(profile.instances.any { it["instanceId"]?.jsonPrimitive?.content == instance })
        require(Regex("[a-z0-9][a-z0-9-]{0,127}").matches(owner))
        val row = instances().single { it["instanceId"]?.jsonPrimitive?.content == instance }
        check(row["state"]?.jsonPrimitive?.content == "AVAILABLE" && row["owner"] == JsonNull)
        val payload = buildJsonObject { put("instanceId", instance); put("owner", owner); put("ttlSeconds", 3600) }
        val operation = operationId()
        try {
            journal("acquire", payload, operation, null)
            val response = client.request("acquire", payload, operation)
            check(!uncertain) { "キャンセル後の貸出応答は保全します。" }
            journal("acquire", payload, operation, response)
            check(response["instanceId"]?.jsonPrimitive?.content == instance)
            val token = buildJsonObject {
                put("instanceId", instance); put("leaseId", response.getValue("leaseId")); put("epoch", response.getValue("epoch"))
                put("expectedGeneration", response.getValue("generation"))
            }
            return ManagedLease(ManagedLease.Source.MANAGER, owner, client, token, response.getValue("expiresAt").jsonPrimitive.double,
                null, ::journal).also { lease = it; it.startWatching() }
        } catch (error: Exception) { uncertain = true; throw error }
    }
    /** 同一owner・受取clientの一記録を消費します。取得・更新・返却責任は発行元に残ります。 */
    fun claim(handoff: String, owner: String, targetClient: String): ManagedLease {
        check(lease == null && !uncertain)
        val identifier = Regex("[a-z0-9][a-z0-9-]{0,127}")
        require(identifier.matches(handoff)) { "引継ぎIDは発行元から受け取った識別子を入力してください。" }
        require(identifier.matches(owner)) { "貸出ownerは小文字の英数字・ハイフンで入力してください。" }
        require(identifier.matches(targetClient)) { "受取clientは小文字の英数字・ハイフンで、発行元と同じ値を入力してください。" }
        try {
            val claimed = profile.bridge("claim", buildJsonObject {
                put("handoffId", handoff); put("owner", owner); put("targetClient", targetClient)
            })
            check(!uncertain) { "キャンセル後の引継ぎ応答は保全します。" }
            val record = claimed.getValue("handoff").jsonObject
            val checked = claimed.getValue("checked").jsonObject
            val token = record.getValue("token").jsonObject
            val fixed = buildJsonObject {
                put("expectedGeneration", token.getValue("expectedGeneration")); put("runId", record.getValue("runId"))
                put("nonce", record.getValue("nonce")); put("sessionId", record.getValue("sessionId"))
            }
            return ManagedLease(ManagedLease.Source.HANDOFF, owner, client, token, checked.getValue("expiresAt").jsonPrimitive.double,
                fixed, ::journal).also { lease = it; handoffId = handoff; it.startWatching() }
        } catch (error: Exception) { uncertain = true; throw error }
    }
    fun abort() { uncertain = true; lease?.abort(); (client as? SshSupervisorClient)?.abandon() }
}
