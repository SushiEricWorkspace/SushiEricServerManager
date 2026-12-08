package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import io.github.sushiericworkspace.sushiericdatamodel.database.host.*
import io.github.sushiericworkspace.sushiericdatamodel.database.run.PostgresRunBinding
import io.github.sushiericworkspace.sushiericservermanager.communication.database.PostgresHostValidation
import io.github.sushiericworkspace.sushiericservermanager.editor.store.StorePathValidator
import kotlinx.serialization.json.*
import kotlinx.serialization.decodeFromString
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest

/** 単一Hの固定contextと元要求bytes。資源終了と保存結果を分離し、照合から編集権限を戻しません。 */
internal class ManagedOfflineSession(
    private val profile: ManagedProfile, private val token: JsonObject, private val workspace: File,
    private var client: SupervisorClient, private val guard: () -> Unit, val lookupOnly: Boolean = false
) {
    lateinit var context: JsonObject
        private set
    lateinit var databaseBinding: PostgresRunBinding
        private set
    @Volatile var resourceState = "UNKNOWN"
        private set
    @Volatile var access = "edit"
        private set
    @Volatile private var connected = false
    private var ownsClient = (profile.target as? ManagedTarget.Ssh)?.let { it.client !== client } == true
    private var writerClosed = false
    private var runSha256 = ""
    private var revision = 0L
    @Volatile private var unresolved = false
    internal val hasUnresolvedOriginal: Boolean get() = unresolved || workspace.resolve("shop-pending.json").exists()
    @Volatile private var original: JsonObject? = null
    @Volatile private var complete: HostAdapterRequest? = null
    val sessionId get() = token.getValue("sessionId").jsonPrimitive.content

    fun disconnected() {
        connected = false
        if (resourceState != "CLOSED") resourceState = "UNKNOWN"
    }

    val isConnected: Boolean get() = connected && resourceState == "OPEN" && active()

    internal fun isAcceptingNew(): Boolean = !lookupOnly && connected && access == "edit" && resourceState == "OPEN" && !unresolved && active()
    fun canExecuteNew(): Boolean = isAcceptingNew() && !hasUnresolvedOriginal
    internal fun canExecuteNew(request: HostAdapterRequest): Boolean = isAcceptingNew() &&
        (!hasUnresolvedOriginal || isCurrentPendingEdit(request))
    private fun active() = try { guard(); true } catch (_: Exception) { false }

    /** ShopSaveSessionが送信直前に保存した当該Edit自身のshop-pending.jsonだけを許容します。 */
    private fun isCurrentPendingEdit(request: HostAdapterRequest): Boolean {
        if (request.action !is HostAdapterAction.Edit || unresolved || matches(request)) return false
        val file = workspace.resolve("shop-pending.json")
        if (!file.isFile) return false
        return try {
            val saved = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            saved["storageContractVersion"] == JsonPrimitive(2) &&
                saved["binding"] == Json.encodeToJsonElement(databaseBinding) &&
                Json.decodeFromString<HostAdapterRequest>(saved.getValue("request").toString()) == request
        } catch (_: Exception) { false }
    }

    private fun identity(): JsonObject = when (val target = profile.target) {
        is ManagedTarget.Ssh -> buildJsonObject { put("owner", target.owner) }
        is ManagedTarget.Local -> {
            val process = ProcessHandle.current()
            buildJsonObject {
                put("pid", process.pid()); put("startMillis", process.info().startInstant().orElseThrow().toEpochMilli())
                put("cwd", java.nio.file.Path.of("").toRealPath().toString())
            }
        }
    }

    fun open() {
        check(!lookupOnly)
        guard()
        val response = rpc("writer-open", JsonObject(identity() + ("intent" to JsonPrimitive("edit"))))
        acceptContext(response.getValue("context").jsonObject, "edit")
        require(resourceState == "OPEN")
        val opened = PostgresWriterCodec.decodeResponse(body(response, "hostResponse"))
        require(opened.version == 1 && opened.status == PostgresWriterStatus.OPENED && opened.sessionUuid == sessionId &&
            opened.requestId == null && opened.runSha256?.matches(Regex("[0-9a-f]{64}")) == true &&
            opened.stateRevision != null && opened.stateRevision!! >= 0)
        runSha256 = requireNotNull(opened.runSha256)
        revision = requireNotNull(opened.stateRevision)
        connected = true
    }

    private fun acceptContext(value: JsonObject, expectedAccess: String) {
        require(value["writerMode"] == token["writerMode"] && value["storageContractVersion"] == JsonPrimitive(2) &&
            value["instanceId"] == token["instanceId"] && value["epoch"] == token["epoch"] &&
            value["generation"] == token["expectedGeneration"] && value["sessionId"] == token["sessionId"] &&
            value["access"]?.jsonPrimitive?.content == expectedAccess)
        val binding = Json.decodeFromString<PostgresRunBinding>(value.getValue("binding").toString())
        original?.let { require(value["binding"] == it["binding"]) }
        require(binding.generation == token.getValue("expectedGeneration").jsonPrimitive.content)
        listOf(binding.deploymentUuid, binding.databaseUuid, binding.worldUuid, binding.generation, sessionId).forEach {
            require(java.util.UUID.fromString(it).toString() == it)
        }
        require(binding.connectionReference.matches(Regex("[a-z][a-z0-9_]{0,62}")) &&
            listOf(binding.worldRoot, binding.worldIdentity, binding.ownershipDirectory, binding.ownershipIdentity).all { it.isNotBlank() })
        require(value.getValue("artifactId").jsonPrimitive.content.isNotBlank())
        val state = value.getValue("resourceState").jsonPrimitive.content
        require(state in setOf("OPEN", "CLOSING", "CLOSED", "UNKNOWN"))
        if (::context.isInitialized) require(value["binding"] == context["binding"] && value["artifactId"] == context["artifactId"])
        context = value
        databaseBinding = binding
        access = expectedAccess
        resourceState = state
    }

    @Synchronized fun bootstrap(request: JsonObject): JsonObject {
        check(canExecuteNew())
        val action = request["action"]?.jsonPrimitive?.content
        val path = request["path"]?.jsonPrimitive?.content ?: error("読取pathが必要です。")
        val directories = setOf("item_data", "ore_data", "recipe_data")
        val allowed = when (action) {
            "read" -> path in setOf("manager-compat.json", "config.yml") || directories.any {
                path.startsWith("$it/") && path.endsWith(".yml") &&
                    StorePathValidator.isValidId(
                        path.removePrefix("$it/").removeSuffix(".yml").replace('/', '.'))
            }
            "list" -> path.isEmpty() || directories.any { path == it || path.startsWith("$it/") } ||
                path == "shop_data" || path.startsWith("shop_data/") &&
                path.removePrefix("shop_data/").split('/').all(StorePathValidator::isValidName)
            "server-read" -> path == "config/SushiEricServerMod/manager-compat.json"
            else -> false
        }
        require(allowed && (path.isEmpty() || StorePathValidator.isValidRelativePath(path)))
        return rpc("writer-io", buildJsonObject { put("request", request) })
    }

    @Synchronized fun execute(request: HostAdapterRequest): HostAdapterResponse {
        check(canExecuteNew(request)) { "停止中PGは新規操作を受け付けられません。" }
        require(request.worldUuid == databaseBinding.worldUuid && request.version == 1)
        val raw = HostAdapterCodec.encodeRequest(request).decodeToString(throwOnInvalidSequence = true)
        require(raw.encodeToByteArray().size <= 56 * 1024)
        val edit = request.action is HostAdapterAction.Edit
        val payload = buildJsonObject {
            put("action", "host"); put("kind", if (edit) "edit" else "read"); put("requestJson", raw)
            put("expectedRunSha256", runSha256); put("expectedStateRevision", revision)
        }
        if (edit) {
            val saved = buildJsonObject {
                put("sessionId", sessionId); put("binding", context.getValue("binding")); put("requestJson", raw)
                put("requestBodySha256", sha256(raw.encodeToByteArray()))
                put("requestSha256", PostgresOfflineLookupCodec.requestHash(request))
            }
            persist(saved, request)
            original = saved
            complete = null
            unresolved = true
        }
        try {
            val result = rpc("writer-io", buildJsonObject { put("request", payload) }, request.requestId)
            if (!edit && result["code"]?.jsonPrimitive?.content == "RESPONSE_TOO_LARGE" &&
                result["completed"] == JsonPrimitive(true) && result["responseAvailable"] == JsonPrimitive(false))
                return HostAdapterResponse(requestId = request.requestId, status = HostAdapterStatus.REJECTED, code = "RESPONSE_TOO_LARGE")
            val response = PostgresWriterCodec.decodeResponse(body(result, "hostResponse"))
            if (response.status == PostgresWriterStatus.REJECTED) {
                require(response.version == 1 && response.sessionUuid == sessionId && response.requestId == request.requestId)
                resourceState = "UNKNOWN"
                return HostAdapterResponse(requestId = request.requestId, status = HostAdapterStatus.UNKNOWN, code = "HOST_REJECTED")
            }
            val accepted = PostgresHostValidation.result(response, request, sessionId, runSha256, revision)
            runSha256 = requireNotNull(response.runSha256)
            revision = requireNotNull(response.stateRevision)
            if (edit) unresolved = false
            return accepted
        } catch (error: Exception) {
            if (error !is SupervisorFailure || !error.rejectedBeforeEffect) {
                resourceState = "UNKNOWN"
                if (error is SupervisorFailure) connected = false
            } else if (edit) {
                unresolved = false
                return HostAdapterResponse(requestId = request.requestId, status = HostAdapterStatus.REJECTED,
                    code = error.code, rejectedBeforeEffect = true)
            }
            throw error
        }
    }

    fun matches(request: HostAdapterRequest): Boolean = try {
        val saved = original ?: workspace.resolve("host-original.json").takeIf { it.isFile }?.let {
            Json.parseToJsonElement(it.readText(Charsets.UTF_8)).jsonObject.also { value -> original = value }
        }
        saved != null && saved["sessionId"] == token["sessionId"] && saved["binding"] == Json.encodeToJsonElement(databaseBinding) &&
            saved["requestBodySha256"]?.jsonPrimitive?.content == sha256(saved.getValue("requestJson").jsonPrimitive.content.encodeToByteArray()) &&
            PostgresOfflineLookupCodec.decodeRequest(saved.getValue("requestJson").jsonPrimitive.content.encodeToByteArray()) == request &&
            saved["requestSha256"]?.jsonPrimitive?.content == PostgresOfflineLookupCodec.requestHash(request)
    } catch (_: Exception) { false }

    @Synchronized fun holdUnconfirmed(request: HostAdapterRequest) {
        if (matches(request)) {
            unresolved = true
            complete = null
        }
    }

    fun canReconcileOriginal(request: HostAdapterRequest): Boolean = matches(request) && connected && active() &&
        resourceState != "CLOSING" && (resourceState != "CLOSED" || access == "lookup")
    fun confirmed(request: HostAdapterRequest): Boolean = complete == request && matches(request)

    /** 保存metadataを編集用openへ通さず、限定P要求で元sessionとbindingを検証します。 */
    fun restore(saved: JsonObject) {
        check(lookupOnly)
        original = saved
        databaseBinding = Json.decodeFromString<PostgresRunBinding>(saved.getValue("binding").toString())
        access = "lookup"
        val request = PostgresOfflineLookupCodec.decodeRequest(saved.getValue("requestJson").jsonPrimitive.content.encodeToByteArray())
        require(matches(request))
        if (profile.target is ManagedTarget.Ssh) {
            attachLookup(request) { client }
            checkOriginal(request)
        } else {
            val result = rpc("writer-check", buildJsonObject { put("originalOperationId", request.requestId) })
            val value = result.getValue("context").jsonObject
            val oldAccess = value.getValue("access").jsonPrimitive.content
            require(oldAccess in setOf("edit", "lookup"))
            acceptContext(value, oldAccess)
            attachLookup(request) { client }
        }
    }

    /** 明示の元保存照合からだけ呼びます。切断後は新しいSupervisor接続でlookup attachし、Hを生成しません。 */
    @Synchronized fun attachLookup(request: HostAdapterRequest, fresh: () -> SupervisorClient) {
        require(matches(request))
        guard()
        val reusable = (client as? SshSupervisorClient)?.isAvailable ?: connected
        if (!reusable) {
            finishClient()
            client = fresh()
            ownsClient = client is SshSupervisorClient
        }
        connected = false
        writerClosed = false
        val result = rpc("writer-open", JsonObject(identity() + mapOf(
            "intent" to JsonPrimitive("lookup"), "originalOperationId" to JsonPrimitive(request.requestId))))
        require(result["originalOperationId"]?.jsonPrimitive?.content == request.requestId)
        acceptContext(result.getValue("context").jsonObject, "lookup")
        connected = true
        unresolved = true
    }

    @Synchronized fun reconcile(request: HostAdapterRequest): HostAdapterResponse {
        check(canReconcileOriginal(request))
        access = "lookup"
        unresolved = true
        complete = null
        try {
            val result = rpc("writer-io", buildJsonObject {
                put("request", buildJsonObject {
                    put("action", "host-lookup"); put("originalOperationId", request.requestId)
                    put("requestJson", requireNotNull(original).getValue("requestJson"))
                })
            })
            val response = PostgresOfflineLookupCodec.decodeResponse(body(result, "lookupResponse"))
            if (response.outcome == PostgresOfflineLookupOutcome.COMPLETE) {
                val database = requireNotNull(response.database)
                require(listOf(response.runSha256, response.journalSha256).all {
                    it != null && it.matches(Regex("[0-9a-f]{64}"))
                } && database.fenced && database.owner?.uuid == sessionId &&
                    database.marker?.uuid == request.requestId && database.marker!!.revision >= 0 &&
                    database.revision == Math.addExact(database.marker!!.revision, 1))
            }
            val accepted = PostgresHostValidation.lookup(response, request)
            resourceState = "CLOSED"
            if (accepted.status == HostAdapterStatus.SUCCESS) complete = request
            return accepted
        } catch (error: Exception) {
            resourceState = "UNKNOWN"
            if (error is SupervisorFailure && !error.rejectedBeforeEffect) connected = false
            throw error
        }
    }

    /** 状態確認は元要求だけに限定し、未知結果を成功・再送許可へ変換しません。 */
    @Synchronized fun checkOriginal(request: HostAdapterRequest): JsonObject {
        require(matches(request) && connected && active())
        return rpc("writer-check", buildJsonObject { put("originalOperationId", request.requestId) }).also {
            acceptContext(it.getValue("context").jsonObject, access)
        }
    }

    @Synchronized fun close() {
        if (!writerClosed) {
            if (resourceState != "CLOSED") resourceState = "CLOSING"
            try {
                val result = rpc("writer-close", buildJsonObject { put("drained", true); put("disconnected", true) })
                check(result["closed"] == JsonPrimitive(true) && result["resourceState"] == JsonPrimitive("CLOSED")
                    && result["gateState"] == JsonPrimitive("CLOSED"))
                resourceState = "CLOSED"
                writerClosed = true
            } catch (error: Exception) {
                disconnected()
                try { finishClient() } catch (closing: Exception) { error.addSuppressed(closing) }
                throw error
            }
        }
        connected = false
        finishClient()
    }

    /** 接続公開前の失敗でも、自身が生成した仲介は終了を確認します。元要求の記録は削除しません。 */
    fun failedOpen() { disconnected(); finishClient() }

    private fun finishClient() {
        if (!ownsClient) return
        val ssh = client as? SshSupervisorClient
        if (!writerClosed) ssh?.abandon()
        ssh?.finish()
        ownsClient = false
    }

    private fun rpc(command: String, extra: JsonObject, id: String = operationId()): JsonObject {
        val input = JsonObject(token + extra)
        val seconds = requireNotNull(offlineTimeout(command, input))
        val payload = JsonObject(input + ("timeoutSeconds" to JsonPrimitive(seconds)))
        val envelope = buildJsonObject {
            put("version", 1); put("command", command); put("operationId", id); put("payload", payload); put("dryRun", false)
        }
        if (envelope.toString().encodeToByteArray().size > CliSupervisorClient.IPC_LIMIT)
            throw SupervisorFailure("MESSAGE_TOO_LARGE", rejectedBeforeEffect = true)
        return try { client.request(command, payload, id) } catch (error: Exception) {
            if (error !is SupervisorFailure || !error.rejectedBeforeEffect) disconnected()
            throw error
        }
    }

    private fun persist(value: JsonObject, request: HostAdapterRequest) {
        check(!hasUnresolvedOriginal || isCurrentPendingEdit(request)) { "未解決の元要求が残っているため上書きできません。" }
        workspace.mkdirs()
        val file = Files.createTempFile(workspace.toPath(), ".host-original-", ".tmp")
        try {
            FileChannel.open(file, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(value.toString().encodeToByteArray())
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(file, workspace.resolve("host-original.json").toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(file) }
    }

    private fun body(result: JsonObject, prefix: String): ByteArray {
        val bytes = result.getValue(prefix + "Json").jsonPrimitive.content.encodeToByteArray()
        require(bytes.size <= PostgresWriterCodec.MAX_BYTES &&
            sha256(bytes) == result.getValue(prefix + "Sha256").jsonPrimitive.content)
        return bytes
    }
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
