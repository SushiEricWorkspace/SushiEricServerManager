package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import io.github.sushiericworkspace.sushiericdatamodel.database.host.*
import io.github.sushiericworkspace.sushiericservermanager.editor.store.ManagedEditorDataStore
import io.github.sushiericworkspace.sushiericservermanager.update.ManagerCompatibility
import io.github.sushiericworkspace.sushiericservermanager.update.evaluateManagerCompatibility
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/** 専用P/PG fixtureから起動する受入入口。TOKENはprivateファイルとstdinだけで受け渡します。 */
internal object ManagedStoppedPgAcceptance {
    @JvmStatic fun main(args: Array<String>) {
        val config = Json.parseToJsonElement(Files.readString(Path.of(args.single()))).jsonObject
        fun path(key: String) = Path.of(config.getValue(key).jsonPrimitive.content)
        val work = path("work")
        System.setProperty("sushieric.test.configRoot", work.resolve("config").toString())
        val profile = ConnectionProfile.load(path("profile"))
        val calls = ConcurrentLinkedQueue<String>()
        val cli = CliSupervisorClient(profile.root, profile.python, profile.cli)
        val watched = SupervisorClient { command, payload, id -> calls += command; cli.request(command, payload, id) }
        val service = ManagedConnectionService(profile, watched)
        val instance = config.getValue("instanceId").jsonPrimitive.content
        val owner = config.getValue("owner").jsonPrimitive.content
        val report = linkedMapOf<String, JsonElement>()
        val loan = service.borrow(instance, owner)
        try {
            Files.writeString(path("token"), loan.token.toString())
            println("BORROWED"); System.out.flush()
            proceed()
            val preparedConfig = Json.parseToJsonElement(Files.readString(Path.of(args.single()))).jsonObject
            val record = ManagedPreparation.load(profile, path("record"), instance)
            val snapshot = config["snapshotId"]?.jsonPrimitive?.content ?: ""
            service.prepareStopped(instance, ManagedServerPreset(owner,
                preparedConfig.getValue("artifactId").jsonPrimitive.content, 7, ""), record, snapshot)
            check(loan.token["expectedGeneration"] == JsonPrimitive(record.generation))
            Files.writeString(path("token"), loan.token.toString())
            println("PREPARED"); System.out.flush()
            proceed()
            if (record.purpose == "NEW_GAME") {
                check(!loan.offlineEditCandidate)
                check(runCatching { service.connect(instance, null, ManagedMode.OFFLINE_PG) }.isFailure)
                val rejected = try {
                    val forced = ManagedProfile(ManagedTarget.Local(profile.root, profile.python, profile.cli),
                        instance, loan.token.getValue("leaseId").jsonPrimitive.content, loan.token.getValue("epoch").jsonPrimitive.long,
                        buildJsonObject { put("expectedGeneration", record.generation); put("sessionId", UUID.randomUUID().toString()) },
                        ManagedMode.OFFLINE_PG)
                    ManagedSession.open(forced, work, client = watched)
                    error("NEW_GAMEからH編集を開始しました。")
                } catch (error: SupervisorFailure) { error.code }
                check(rejected == "INVALID_STATE")
                report["newGameHRejected"] = JsonPrimitive(true)
            } else {
                val session = ManagedSession.open(loan.connectionProfile(profile, ManagedMode.OFFLINE_PG), work,
                    client = watched, admissionGuard = { loan.ensureActive() }, onUnknown = { loan.holdUnknown() })
                try {
                    val compatibility = try {
                        evaluateManagerCompatibility(session.io(buildJsonObject {
                            put("action", "read"); put("path", "manager-compat.json")
                        }).getValue("text").jsonPrimitive.content)
                    } catch (error: SupervisorFailure) {
                        if (error.code == "FILE_NOT_FOUND") ManagerCompatibility.Missing else throw error
                    }
                    val store = ManagedEditorDataStore(session, compatibility)
                    check(store.isWritable)
                    val transport = ManagedOfflineShopTransport(session)
                    val prefix = "io.github.sushiericworkspace.sushiericdatamodel.database.host."
                    fun host(action: JsonObject): HostAdapterResponse {
                        val request = HostAdapterCodec.decodeRequest(buildJsonObject {
                            put("version", 1); put("requestId", UUID.randomUUID().toString()); put("worldUuid", transport.worldUuid())
                            put("action", action)
                        }.toString().encodeToByteArray())
                        val response = transport.execute(request)
                        check(response.status == HostAdapterStatus.SUCCESS)
                        return response
                    }
                    fun read(): JsonArray {
                        val response = host(buildJsonObject {
                            put("type", prefix + "HostAdapterAction.Products")
                            putJsonArray("ids") { add("fixture.apple") }
                        })
                        return Json.parseToJsonElement(Json.encodeToString(response)).jsonObject
                            .getValue("result").jsonObject.getValue("products").jsonArray
                    }
                    host(buildJsonObject { put("type", prefix + "HostAdapterAction.HistoryStart") })
                    host(Json.parseToJsonElement("""{"type":"${prefix}HostAdapterAction.Edit","products":[{
                        "type":"${prefix}HostProductChange.Save","id":"fixture.apple","expectedHash":null,
                        "definition":{"itemInternalId":"missing-item","purchasePrice":10,"salePrice":5,
                        "increaseStockOnSale":false,"displayOrder":0},
                        "stock":{"type":"${prefix}HostStockEdit.Register","quantity":7,"revision":null}}]}""").jsonObject)
                    var products = read()
                    for (quantity in listOf(9, 12)) {
                        val product = products.single().jsonObject
                        host(buildJsonObject {
                            put("type", prefix + "HostAdapterAction.Edit")
                            putJsonArray("products") { add(buildJsonObject {
                                put("type", prefix + "HostProductChange.Save"); put("id", "fixture.apple")
                                put("expectedHash", product.getValue("definitionSha256")); put("definition", product.getValue("definition"))
                                putJsonObject("stock") {
                                    put("type", prefix + "HostStockEdit.Set"); put("quantity", quantity)
                                    put("revision", product.getValue("stock").jsonObject.getValue("revision"))
                                }
                            }) }
                        })
                        products = read()
                        check(products.single().jsonObject.getValue("stock").jsonObject["quantity"] == JsonPrimitive(quantity))
                    }
                    fun denied(command: String, payload: JsonObject, expected: String) {
                        val code = try { cli.request(command, payload, operationId()); error("拒否されませんでした。") }
                            catch (error: SupervisorFailure) { error.code }
                        check(code == expected)
                        report[expected] = JsonPrimitive(true)
                    }
                    denied("release", loan.token, "BUSY")
                    denied("lease-check", JsonObject(loan.token + ("owner" to JsonPrimitive("another-owner"))), "OWNER_MISMATCH")
                    denied("release", JsonObject(loan.token + ("epoch" to JsonPrimitive(loan.token.getValue("epoch").jsonPrimitive.long + 1))), "STALE_LEASE")
                    report["stockQuantity"] = JsonPrimitive(12)
                } finally {
                    session.close {}
                    loan.writerClosed(session.offline?.hasUnresolvedOriginal == true)
                }
                check(loan.canRelease)
                report["hostClosed"] = JsonPrimitive(true)
            }
            Files.writeString(path("token"), loan.token.toString())
            println("CLOSED"); System.out.flush()
            proceed()
            val old = loan.token
            service.releaseStopped(instance)
            check(loan.state == ManagedLease.State.RELEASED)
            val reloaded = ConnectionProfile.load(profile.file)
            check(!reloaded.pendingManagerOperation)
            val next = ManagedConnectionService(reloaded, watched)
            try {
                val replacement = next.borrow(instance, owner)
                check(replacement.token.getValue("epoch").jsonPrimitive.long > old.getValue("epoch").jsonPrimitive.long)
                val stale = try { cli.request("release", old, operationId()); error("旧TOKENを受理しました。") }
                    catch (error: SupervisorFailure) { error.code }
                check(stale == "STALE_LEASE")
                check(replacement.checkLease()["generationBound"] == JsonPrimitive(false))
                next.releaseStopped(instance)
            } finally { next.lease?.abort() }
            check(calls.none { it == "start" || it == "stop" || it.startsWith("monitor") })
            report["released"] = JsonPrimitive(true)
            report["reborrowedAndUnboundCancel"] = JsonPrimitive(true)
            report["runtimeStartStopCount"] = JsonPrimitive(0)
            report["commands"] = JsonArray(calls.map(::JsonPrimitive))
            Files.writeString(path("result"), JsonObject(report).toString())
            println("DONE"); System.out.flush()
        } finally { loan.abort() }
    }

    private fun proceed() {
        check(CompletableFuture.supplyAsync { readlnOrNull() }.get(600, TimeUnit.SECONDS) == "CONTINUE") {
            "正式fixtureの準備完了を確認できませんでした。"
        }
    }
}
