package io.github.sushiericworkspace.sushiericservermanager.editor.upload

import io.github.sushiericworkspace.sushiericdatamodel.database.host.*
import io.github.sushiericworkspace.sushiericdatamodel.database.run.*
import io.github.sushiericworkspace.sushiericservermanager.communication.managed.*
import io.github.sushiericworkspace.sushiericservermanager.editor.service.*
import io.github.sushiericworkspace.sushiericservermanager.editor.store.*
import io.github.sushiericworkspace.sushiericservermanager.update.ManagerCompatibility
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** JavaFX・PGを起動せず、保存台帳の読戻し入口から正式codecを使うfake Pまで接続します。 */
class ManagedOfflineReadbackTest {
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

    private fun withFixture(test: (Fixture) -> Unit) {
        val root = createTempDirectory("managed-offline-readback-")
        val fixture = Fixture(root)
        try { test(fixture) } finally { fixture.service.closeIo(); root.toFile().deleteRecursively() }
    }

    private class Fixture(root: Path) {
        val peer = FakeP()
        val profile = ManagedProfile(ManagedTarget.Local(root.resolve("supervisor"), root.resolve("python"), root.resolve("cli")),
            "persistent-01", "private-test-lease", 1, buildJsonObject {
                put("expectedGeneration", peer.binding.generation); put("sessionId", peer.session)
            }, ManagedMode.OFFLINE_PG)
        var active = true
        val session = ManagedSession.open(profile, root, peer, admissionGuard = { check(active) })
        val store = ManagedEditorDataStore(session, ManagerCompatibility.Compatible("1.0.0"), reconnect = { peer })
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

    private class FakeP : SupervisorClient {
        val session = UUID.randomUUID().toString()
        private val vector = Json.parseToJsonElement(requireNotNull(javaClass.getResourceAsStream("/managed/postgres-port-run-saved.json"))
            .use { it.readBytes() }.decodeToString()).jsonObject
        val binding = Json.decodeFromString<PostgresRunBinding>(vector.getValue("binding").toString())
        val calls = mutableListOf<Pair<String, JsonObject>>()
        var onClose: (() -> Unit)? = null
        var listFailurePath: String? = null
        var oversizeRead = false
        var failEdit = true
        var outcome = PostgresOfflineLookupOutcome.COMPLETE
        var bad = ""
        private var resource = "OPEN"
        private var revision = 5L
        private var run = "a".repeat(64)
        private val product = HostProductRead("fixture.apple", HostDefinition(UUID.randomUUID().toString(), purchasePrice = 10), "a".repeat(64), HostCurrentStock(7, 3))

        override fun request(command: String, payload: JsonObject, operationId: String): JsonObject {
            calls += command to payload
            assertEquals("offline-pg", payload["writerMode"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive(2), payload["storageContractVersion"])
            assertFalse(payload.containsKey("runId") || payload.containsKey("nonce"))
            assertEquals(session, payload["sessionId"]?.jsonPrimitive?.content)
            return when (command) {
                "writer-open" -> {
                    val lookup = payload["intent"]?.jsonPrimitive?.content == "lookup"
                    buildJsonObject {
                        put("context", buildJsonObject {
                            put("writerMode", "offline-pg"); put("storageContractVersion", 2)
                            put("instanceId", "persistent-01"); put("epoch", 1); put("generation", binding.generation)
                            put("artifactId", "fixed-formal-host-040"); put("sessionId", session)
                            put("binding", if (bad == "binding") JsonObject(vector.getValue("binding").jsonObject + ("worldIdentity" to JsonPrimitive("other"))) else vector.getValue("binding"))
                            put("access", if (lookup) "lookup" else "edit"); put("resourceState", resource)
                        })
                        if (lookup) put("originalOperationId", payload.getValue("originalOperationId"))
                        else addBody(this, "hostResponse", PostgresWriterCodec.encodeResponse(PostgresWriterResponse(status = PostgresWriterStatus.OPENED,
                            sessionUuid = session, runSha256 = run, stateRevision = revision)))
                    }
                }
                "writer-close" -> { onClose?.invoke(); resource = "CLOSED"; buildJsonObject { put("closed", true); put("resourceState", resource) } }
                "writer-io" -> {
                    val message = payload.getValue("request").jsonObject
                    if (message["action"] == JsonPrimitive("list")) {
                        val path = message.getValue("path").jsonPrimitive.content
                        if (path == listFailurePath) throw SupervisorFailure("PATH_DENIED", rejectedBeforeEffect = true)
                        val entries = when (path) {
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
                        if (edit && failEdit) throw SupervisorFailure("RESULT_UNKNOWN")
                        if (edit) { run = "c".repeat(64); revision += 2 }
                        buildJsonObject { addBody(this, "hostResponse", PostgresWriterCodec.encodeResponse(PostgresWriterResponse(
                            status = if (edit) PostgresWriterStatus.SAVED else PostgresWriterStatus.READ, sessionUuid = session,
                            requestId = request.requestId, runSha256 = run, stateRevision = revision,
                            result = if (edit) null else HostAdapterResult.Products(listOf(product.copy(id = (request.action as HostAdapterAction.Products).ids.single())))))) }
                    }
                }
                else -> error("監視・FS・汎用APIへ迂回しました: $command")
            }
        }

        private fun addBody(builder: JsonObjectBuilder, prefix: String, bytes: ByteArray, badHash: Boolean = false) {
            builder.put(prefix + "Json", bytes.decodeToString())
            builder.put(prefix + "Sha256", if (badHash) "f".repeat(64) else sha256(bytes))
            builder.put("responseAvailable", true)
        }
    }
}
