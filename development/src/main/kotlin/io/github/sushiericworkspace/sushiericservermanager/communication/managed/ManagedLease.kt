package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 貸出の取得元を保持し、借用分だけrenewします。停止・返却は明示操作であり切断から呼びません。 */
class ManagedLease internal constructor(
    val source: Source, val owner: String, private val client: SupervisorClient,
    token: JsonObject, private var expiresAt: Double, private val binding: JsonObject?,
    private val journal: (String, JsonObject, String, JsonObject?) -> Unit,
    private val clock: () -> Double = { Instant.now().toEpochMilli() / 1000.0 }
) {
    var token = token
        private set
    enum class Source { MANAGER, HANDOFF }
    enum class State { ACTIVE, UNKNOWN, RELEASED, DETACHED }
    @Volatile var state = State.ACTIVE
        private set
    private val scheduler = Executors.newSingleThreadScheduledExecutor { Thread(it, "managed-lease-watch").apply { isDaemon = true } }
    private var connectionTaken = false
    private var unresolvedOriginal = false
    private var newGameGeneration: JsonElement? = null
    /** 既知のNEW_GAMEを除外する表示用候補判定。正式P/H admissionは別に必要です。 */
    val offlineEditCandidate: Boolean get() = newGameGeneration == null || newGameGeneration != token["expectedGeneration"]
    /** 接続と元要求が解決済みの返却候補。期限・owner・PG証明は送信時に別途照合します。 */
    val canRelease: Boolean @Synchronized get() = state == State.ACTIVE && !connectionTaken && !unresolvedOriginal
    private var onFailure: () -> Unit = {}
    val instanceId = token.getValue("instanceId").jsonPrimitive.content
    val responsibility: String get() = if (source == Source.MANAGER)
        "取得元：Manager（$owner）。renewはこのアプリが担当。切断してもサーバー・貸出は残ります。終了前に停止・返却を確認してください。"
        else "取得元：引継ぎ元（$owner）。renew・サーバー・返却の責任は発行元に残ります。Managerは自身のwriterだけを終了します。"

    @Synchronized fun ensureActive() {
        if (state == State.ACTIVE && expiresAt <= clock()) holdUnknown()
        check(state == State.ACTIVE && expiresAt > clock()) { "貸出が期限切れまたは結果不明です。編集は保全してください。" }
    }

    @Synchronized fun checkLease(): JsonObject {
        ensureActive()
        try {
            val checked = client.request("lease-check", JsonObject(token + ("owner" to JsonPrimitive(owner))), operationId())
            check(checked["epoch"] == token["epoch"] && checked["generation"] == token["expectedGeneration"]
                && checked["owner"]?.jsonPrimitive?.content == owner && checked["instanceId"] == token["instanceId"])
            check(checked.getValue("expiresAt").jsonPrimitive.double > clock())
            if (binding != null) {
                check(checked["runId"] == binding["runId"] && checked["nonce"] == binding["nonce"])
                check(checked["state"]?.jsonPrimitive?.content == "RUNNING" && checked["generationBound"]?.jsonPrimitive?.boolean == true
                    && checked["pending"]?.jsonPrimitive?.int == 0
                    && checked["writerSessions"]?.jsonArray?.none { it.jsonObject["status"]?.jsonPrimitive?.content == "UNKNOWN" } == true)
            }
            expiresAt = checked.getValue("expiresAt").jsonPrimitive.double
            return checked
        } catch (error: Exception) { holdUnknown(); throw error }
    }

    /** schedulerを含む接続監視。引継ぎでは検査だけ行い発行元の期限を更新しません。 */
    fun startWatching() { scheduler.scheduleWithFixedDelay({ try { tick() } catch (_: Exception) { holdUnknown() } }, 10, 10, TimeUnit.SECONDS) }

    @Synchronized internal fun tick() {
        try {
            ensureActive()
            if (source == Source.MANAGER) {
                val payload = JsonObject(token + ("ttlSeconds" to JsonPrimitive(3600)))
                val operation = operationId()
                journal("renew", payload, operation, null)
                val response = client.request("renew", payload, operation)
                check(response["instanceId"] == token["instanceId"] && response.getValue("expiresAt").jsonPrimitive.double > clock())
                journal("renew", payload, operation, response)
                expiresAt = response.getValue("expiresAt").jsonPrimitive.double
            } else checkLease()
        } catch (error: Exception) { holdUnknown(); throw error }
    }

    /** RUNNINGかつ固定世代の正規lease-checkからwriterの識別を作ります。 */
    @Synchronized fun connectionProfile(profile: ConnectionProfile, mode: ManagedMode = ManagedMode.RUNNING): ManagedProfile {
        check(source == Source.MANAGER || !connectionTaken) { "引継ぎsessionは一度だけ使用できます。" }
        check(mode != ManagedMode.OFFLINE_PG || !connectionTaken && !unresolvedOriginal) { "元保存とwriterの終了を確認してください。" }
        check(mode != ManagedMode.OFFLINE_PG || offlineEditCandidate) { "新規ゲームの準備直後は停止中PG編集できません。正式な保存済み世代が必要です。" }
        val checked = checkLease()
        check(checked["state"]?.jsonPrimitive?.content in
            (if (mode == ManagedMode.OFFLINE_PG) setOf("READY", "LEASED_STOPPED") else setOf("RUNNING")) &&
            checked["generationBound"]?.jsonPrimitive?.boolean == true)
        require(mode != ManagedMode.OFFLINE_PG || source == Source.MANAGER) { "停止中接続には保持中の貸出が必要です。" }
        val fixed = if (mode == ManagedMode.OFFLINE_PG) buildJsonObject {
            put("expectedGeneration", token.getValue("expectedGeneration")); put("sessionId", operationId())
        } else binding ?: buildJsonObject {
            put("expectedGeneration", token.getValue("expectedGeneration")); put("runId", checked.getValue("runId"))
            put("nonce", checked.getValue("nonce")); put("sessionId", operationId())
        }
        connectionTaken = true
        val target = if (profile.ssh) ManagedTarget.Ssh(profile, owner, client)
            else ManagedTarget.Local(profile.root, profile.python, profile.cli)
        return ManagedProfile(target, instanceId, token.getValue("leaseId").jsonPrimitive.content,
            token.getValue("epoch").jsonPrimitive.long, fixed, mode)
    }

    /** 引継ぎwriterが正常終了した後だけ接続権を終了します。貸出のreleaseではありません。 */
    @Synchronized fun writerClosed(unresolved: Boolean = false) {
        unresolvedOriginal = unresolvedOriginal || unresolved
        onFailure = {}
        connectionTaken = false
        if (source == Source.HANDOFF && state == State.ACTIVE) { state = State.DETACHED; scheduler.shutdown() }
    }

    @Synchronized fun watchFailure(callback: () -> Unit) { onFailure = callback; if (state != State.ACTIVE) callback() }
    @Synchronized fun holdUnknown() {
        if (state != State.ACTIVE) return
        state = State.UNKNOWN
        (client as? SshSupervisorClient)?.abandon()
        scheduler.shutdown()
        onFailure()
    }
    /** 接続と独立した明示の世代準備。戻された世代だけを自身のtokenへ固定します。 */
    @Synchronized fun prepareGeneration(command: String, options: JsonObject) {
        require(source == Source.MANAGER && command in setOf("prepare", "reset", "restore"))
        ensureActive()
        check(!connectionTaken && !unresolvedOriginal) { "writerを終了してから世代を準備してください。" }
        val payload = JsonObject(token + options)
        val operation = operationId()
        try {
            journal(command, payload, operation, null)
            val response = client.request(command, payload, operation)
            check(response["prepared"]?.jsonPrimitive?.boolean == true && response["instanceId"] == token["instanceId"]
                && response["generation"] == options["generationId"])
            journal(command, payload, operation, response)
            token = JsonObject(token + ("expectedGeneration" to response.getValue("generation")))
            newGameGeneration = if (command == "prepare") response.getValue("generation") else null
        } catch (error: Exception) { holdUnknown(); throw error }
    }
    /** Manager取得分の起動・正常停止だけを明示実行します。writerを終了してからstopを選びます。 */
    @Synchronized fun runtime(command: String) {
        require(source == Source.MANAGER && command in setOf("start", "stop"))
        ensureActive()
        check(!connectionTaken && !unresolvedOriginal) { "writerを終了してから起動・停止してください。" }
        val checked = checkLease()
        check(checked["generationBound"]?.jsonPrimitive?.boolean == true)
        val payload = JsonObject(token + ("timeoutSeconds" to JsonPrimitive(if (command == "start") 300 else 120)))
        val operation = operationId()
        try {
            journal(command, payload, operation, null)
            val response = client.request(command, payload, operation)
            check(response["instanceId"] == token["instanceId"] && response["generation"] == token["expectedGeneration"])
            if (command == "start") check(response["running"]?.jsonPrimitive?.boolean == true)
            else check(response["runtimeStopped"]?.jsonPrimitive?.boolean == true && response["modSaveCompleted"]?.jsonPrimitive?.boolean == true
                && response["jvmAndChildrenExited"]?.jsonPrimitive?.boolean == true && response["exitCode"]?.jsonPrimitive?.int == 0)
            journal(command, payload, operation, response)
            if (command == "stop") newGameGeneration = null
        } catch (error: Exception) { holdUnknown(); throw error }
    }

    /** Manager取得分だけを、writer終了後の明示操作で返却します。監督が停止証明も検査します。 */
    @Synchronized fun release() {
        require(source == Source.MANAGER)
        ensureActive()
        check(!connectionTaken && !unresolvedOriginal) { "writerを終了してから返却してください。" }
        val operation = operationId()
        try {
            journal("release", token, operation, null)
            val response = client.request("release", token, operation)
            check(response["released"]?.jsonPrimitive?.boolean == true && response["instanceId"] == token["instanceId"]
                && response["epoch"] == token["epoch"])
            journal("release", token, operation, response)
            state = State.RELEASED
            scheduler.shutdown()
        } catch (error: Exception) { holdUnknown(); throw error }
    }
    /** アプリ異常終了ではClose/releaseを推測せず、private操作記録を残します。 */
    fun abort() { holdUnknown() }
}
