package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import io.github.sushiericworkspace.sushiericdatamodel.database.host.PostgresWriterCodec
import io.github.sushiericworkspace.sushiericdatamodel.database.host.PostgresWriterResponse
import io.github.sushiericworkspace.sushiericdatamodel.database.host.PostgresWriterStatus
import io.github.sushiericworkspace.sushiericdatamodel.database.run.PostgresRunBinding
import io.github.sushiericworkspace.sushiericservermanager.editor.store.ManagedEditorDataStore
import io.github.sushiericworkspace.sushiericservermanager.update.ManagerCompatibility
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class ManagedLeaseTest {
    @Test fun `Manager取得分だけ更新し元のlease世代とoperationをprivate記録へ送る`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        try {
            lease.tick()
            assertEquals(listOf("renew"), fixture.commands.map { it.first })
            assertEquals("lease-secret", fixture.commands.single().second["leaseId"]?.jsonPrimitive?.content)
            assertEquals("generation-1", fixture.commands.single().second["expectedGeneration"]?.jsonPrimitive?.content)
            assertEquals(listOf(false, true), fixture.journal.map { it.second })
            assertEquals(fixture.journal.first().first, fixture.journal.last().first)
        } finally { lease.abort() }
    }
    @Test fun `引継ぎでは貸出検査だけを行い発行元の更新返却責任を奪わない`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.HANDOFF)
        try {
            lease.tick()
            assertEquals(listOf("lease-check"), fixture.commands.map { it.first })
            assertFailsWith<IllegalArgumentException> { lease.release() }
            assertTrue(fixture.journal.isEmpty())
            assertTrue(lease.responsibility.contains("発行元"))
        } finally { lease.abort() }
    }
    @Test fun `更新結果不明は受付を停止し別ID再送や返却を行わない`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        var held = 0
        lease.watchFailure { held++ }
        fixture.fail = true
        assertFailsWith<SupervisorFailure> { lease.tick() }
        assertEquals(ManagedLease.State.UNKNOWN, lease.state)
        assertEquals(1, held)
        assertFailsWith<IllegalStateException> { lease.ensureActive() }
        assertFailsWith<IllegalStateException> { lease.tick() }
        assertFailsWith<IllegalStateException> { lease.release() }
        assertEquals(1, fixture.commands.size)
        assertEquals(listOf(false), fixture.journal.map { it.second })
    }
    @Test fun `期限切れと異常終了でwriter終了やreleaseを推測しない`() {
        for (expire in listOf(true, false)) {
            val fixture = Fixture()
            val lease = fixture.lease(ManagedLease.Source.MANAGER)
            if (expire) { fixture.now = 500.0; assertFailsWith<IllegalStateException> { lease.ensureActive() } }
            else lease.abort()
            assertEquals(ManagedLease.State.UNKNOWN, lease.state)
            assertTrue(fixture.commands.isEmpty())
            assertTrue(fixture.journal.isEmpty())
        }
    }
    @Test fun `旧epoch世代run nonceとUNKNOWN writerの引継ぎ監視を拒否する`() {
        for ((key, value) in listOf("epoch" to JsonPrimitive(2), "generation" to JsonPrimitive("old"),
            "runId" to JsonPrimitive("new-run"), "nonce" to JsonPrimitive("new-nonce"), "pending" to JsonPrimitive(1),
            "writerSessions" to buildJsonArray { add(buildJsonObject { put("status", "UNKNOWN") }) })) {
            val fixture = Fixture()
            fixture.checked = JsonObject(fixture.checked + (key to value))
            val lease = fixture.lease(ManagedLease.Source.HANDOFF)
            assertFailsWith<IllegalStateException> { lease.tick() }
            assertEquals(ManagedLease.State.UNKNOWN, lease.state)
            assertEquals(listOf("lease-check"), fixture.commands.map { it.first })
        }
    }
    @Test fun `正常切断と返却は別操作で停止拒否を無条件releaseへ変換しない`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        lease.ensureActive()
        assertTrue(fixture.commands.isEmpty())
        fixture.fail = true
        assertFailsWith<SupervisorFailure> { lease.release() }
        assertEquals(ManagedLease.State.UNKNOWN, lease.state)
        assertEquals(listOf("release"), fixture.commands.map { it.first })
        assertEquals(listOf(false), fixture.journal.map { it.second })
    }
    @Test fun `明示返却の成功後は更新と旧token操作を拒否する`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        lease.release()
        assertEquals(ManagedLease.State.RELEASED, lease.state)
        assertFailsWith<IllegalStateException> { lease.tick() }
        assertEquals(listOf("release"), fixture.commands.map { it.first })
    }
    @Test fun `世代準備と起動は明示操作だけで返された世代を固定しrenewも同じ世代を使う`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        try {
            lease.prepareGeneration("reset", buildJsonObject { put("generationId", "generation-2"); put("artifactId", "a".repeat(64)); put("templateId", "smoke"); put("acceptEula", true) })
            assertEquals("generation-2", lease.token["expectedGeneration"]?.jsonPrimitive?.content)
            assertEquals(listOf("reset"), fixture.commands.map { it.first })
            lease.tick()
            assertEquals("generation-2", fixture.commands.last().second["expectedGeneration"]?.jsonPrimitive?.content)
            assertFalse(fixture.commands.any { it.first == "start" || it.first == "stop" })
        } finally { lease.abort() }
    }
    @Test fun `引継ぎの正常writer終了は貸出を残し監視を終え再使用を拒否する`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.HANDOFF)
        lease.writerClosed()
        assertEquals(ManagedLease.State.DETACHED, lease.state)
        assertFailsWith<IllegalStateException> { lease.ensureActive() }
        assertTrue(fixture.commands.isEmpty())
    }

    @Test fun `更新喪失は既存writerの保存を止め終了証明と貸出を残す`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        val storage = kotlin.io.path.createTempDirectory("lease-writer-")
        try {
            val writer = ManagedSessionTest.Fixture(storage)
            val session = ManagedSession.open(writer.profile, storage, writer, admissionGuard = { lease.ensureActive() }, onUnknown = { lease.holdUnknown() })
            lease.watchFailure { session.holdUnknown() }
            session.io(writer.write)
            fixture.fail = true
            assertFailsWith<SupervisorFailure> { lease.tick() }
            assertEquals(ManagedSession.State.UNKNOWN, session.state)
            assertFailsWith<IllegalStateException> { session.io(writer.write) }
            assertFailsWith<IllegalStateException> { session.close {} }
            assertEquals(1, writer.commands.count { it.first == "writer-io" })
            assertFalse(writer.commands.any { it.first == "writer-close" })
        } finally { lease.abort(); storage.toFile().deleteRecursively() }
    }

    @Test fun `返却の別枠別epochとdryRun応答を成功にせず元TOKENを保全する`() {
        for (response in listOf(
            buildJsonObject { put("instanceId", "another"); put("epoch", 1); put("released", true) },
            buildJsonObject { put("instanceId", "persistent-01"); put("epoch", 2); put("released", true) },
            buildJsonObject { put("wouldExecute", "release") }
        )) {
            val token = buildJsonObject {
                put("instanceId", "persistent-01"); put("leaseId", "secret")
                put("epoch", 1); put("expectedGeneration", "generation-1")
            }
            val completed = mutableListOf<JsonObject>()
            val lease = ManagedLease(ManagedLease.Source.MANAGER, "test-owner",
                SupervisorClient { _, payload, _ -> assertEquals(token, payload); response },
                token, 300.0, null, { _, _, _, result -> if (result != null) completed += result }, { 100.0 })
            try {
                assertFailsWith<IllegalStateException> { lease.release() }
                assertEquals(ManagedLease.State.UNKNOWN, lease.state)
                assertEquals(token, lease.token)
                assertTrue(completed.isEmpty())
            } finally { lease.abort() }
        }
    }

    @Test fun `元Edit未解決のwriter終了と再通知では返却権限を戻さない`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        try {
            lease.writerClosed(unresolved = true)
            lease.writerClosed()
            assertFalse(lease.canRelease)
            assertFailsWith<IllegalStateException> { lease.release() }
            assertTrue(fixture.commands.isEmpty())
            assertTrue(fixture.journal.isEmpty())
            assertEquals(ManagedLease.State.ACTIVE, lease.state)
        } finally { lease.abort() }
    }

    @Test fun `NEW_GAME制限はrefreshで消さず正式な別世代準備だけで更新する`() {
        val fixture = Fixture()
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        try {
            lease.prepareGeneration("prepare", buildJsonObject { put("generationId", "generation-1") })
            assertFalse(lease.offlineEditCandidate)
            lease.checkLease()
            lease.tick()
            assertFalse(lease.offlineEditCandidate)
            lease.prepareGeneration("reset", buildJsonObject { put("generationId", "generation-2") })
            assertTrue(lease.offlineEditCandidate)
            assertEquals("generation-2", lease.token["expectedGeneration"]?.jsonPrimitive?.content)
            assertFalse(fixture.commands.any { it.first == "start" || it.first == "stop" || it.first.startsWith("writer-") })
        } finally { lease.abort() }
    }

    @Test fun `返却拒否のcodeと元TOKENを保持し再送もjournal完了もしない`() {
        for (code in listOf("STALE_LEASE", "STALE_GENERATION", "OWNER_MISMATCH", "LEASE_EXPIRED", "RECOVERY_REQUIRED",
            "NOT_STOPPED", "PROOF_REQUIRED", "BUSY", "WRITER_PENDING", "PROCESS_MISMATCH", "PROCESS_UNVERIFIED",
            "OPERATION_CONFLICT", "INVALID_STATE", "DB_FAILURE", "LOCK_BUSY", "RESULT_UNKNOWN")) {
            val fixture = Fixture().apply { failureCode = code }
            val lease = fixture.lease(ManagedLease.Source.MANAGER)
            val original = lease.token
            try {
                assertEquals(code, assertFailsWith<SupervisorFailure> { lease.release() }.code)
                assertEquals(ManagedLease.State.UNKNOWN, lease.state)
                assertEquals(original, lease.token)
                assertFailsWith<IllegalStateException> { lease.release() }
                assertEquals(listOf("release"), fixture.commands.map { it.first })
                assertEquals(listOf(false), fixture.journal.map { it.second })
            } finally { lease.abort() }
        }
    }

    @Test fun `返却応答後のprivate記録失敗でも貸出を解放済みにしない`() {
        val fixture = Fixture().apply { failFinish = true }
        val lease = fixture.lease(ManagedLease.Source.MANAGER)
        assertFailsWith<IllegalStateException> { lease.release() }
        assertEquals(ManagedLease.State.UNKNOWN, lease.state)
        assertEquals(fixture.token, lease.token)
        assertFailsWith<IllegalStateException> { lease.tick() }
    }

    @Test fun `停止中writerのopen結果不明は未生成connectionのcloseで終了済みにしない`() =
        ManagedConnectionServiceTest.withFixture { profile, root ->
            val fixture = Fixture().apply { checked = JsonObject(checked + ("state" to JsonPrimitive("READY"))) }
            val lease = fixture.lease(ManagedLease.Source.MANAGER)
            val fake = root.resolve("unknown-cli.py").toFile().apply {
                writeText("""
                    import json, sys
                    operation = sys.argv[sys.argv.index("--operation-id") + 1]
                    sys.stdin.buffer.read()
                    print(json.dumps(dict(ok=False, operationId=operation, error=dict(code="RESULT_UNKNOWN"))))
                """.trimIndent())
            }
            val selected = lease.connectionProfile(profile, ManagedMode.OFFLINE_PG).copy(
                target = ManagedTarget.Local(profile.root, profile.python, fake.toPath()))
            val connection = ManagedEditorConnection(selected, lease)
            try {
                assertFailsWith<SupervisorFailure> { connection.open() }
                assertFailsWith<IllegalStateException> { connection.close() }
                assertFalse(lease.canRelease)
                assertFalse(fixture.commands.any { it.first == "release" })
            } finally { lease.abort() }
        }

    @Test fun `tickの通信待機中でもensureActiveとcanReleaseとisConnectedがブロックしない`() {
        for (source in listOf(ManagedLease.Source.MANAGER, ManagedLease.Source.HANDOFF)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture = Fixture()
            val storage = kotlin.io.path.createTempDirectory("lease-nonblock-")
            try {
                val expectedCommand = if (source == ManagedLease.Source.MANAGER) "renew" else "lease-check"
                val leaseClient = SupervisorClient { command, payload, id ->
                    if (command == expectedCommand) {
                        entered.countDown()
                        assertTrue(release.await(10, TimeUnit.SECONDS))
                    }
                    fixture.request(command, payload, id)
                }
                val lease = ManagedLease(source, "test-owner", leaseClient, fixture.token, 300.0,
                    if (source == ManagedLease.Source.HANDOFF) fixture.binding else null,
                    { _, _, operation, result -> fixture.journal += operation to (result != null) }, { fixture.now })
                val sessionId = UUID.randomUUID().toString()
                val generationUuid = UUID.randomUUID().toString()
                val offlineProfile = ManagedProfile(
                    ManagedTarget.Local(storage, storage.resolve("python"), storage.resolve("cli.py")),
                    "persistent-01", "lease-secret", 1L,
                    buildJsonObject { put("expectedGeneration", generationUuid); put("sessionId", sessionId) },
                    ManagedMode.OFFLINE_PG
                )
                val offlineClient = offlineOpenClient(sessionId, generationUuid)
                val session = ManagedSession.open(offlineProfile, storage, client = offlineClient,
                    admissionGuard = { lease.ensureActive() }, onUnknown = { lease.holdUnknown() })
                val store = ManagedEditorDataStore(session, ManagerCompatibility.Compatible("0.1.0"))
                val pool = Executors.newFixedThreadPool(2)
                val ticking = CompletableFuture.runAsync({ lease.tick() }, pool)
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    val readResult = CompletableFuture.supplyAsync({
                        lease.ensureActive()
                        Pair(lease.canRelease, store.isConnected)
                    }, pool).get(100, TimeUnit.MILLISECONDS)
                    assertEquals(true, readResult.first)
                    assertEquals(true, readResult.second)
                } finally {
                    release.countDown()
                    ticking.get(5, TimeUnit.SECONDS)
                    pool.shutdownNow()
                    lease.abort()
                }
            } finally { storage.toFile().deleteRecursively() }
        }
    }

    @Test fun `期限切れ後の遅延tick応答を無視しUNKNOWNを保全する`() {
        for (source in listOf(ManagedLease.Source.MANAGER, ManagedLease.Source.HANDOFF)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture = Fixture().apply {
                checked = JsonObject(checked + ("expiresAt" to JsonPrimitive(400.0)))
            }
            val expectedCommand = if (source == ManagedLease.Source.MANAGER) "renew" else "lease-check"
            val leaseClient = SupervisorClient { command, payload, id ->
                if (command == expectedCommand) {
                    entered.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
                fixture.request(command, payload, id)
            }
            val lease = ManagedLease(source, "test-owner", leaseClient, fixture.token, 300.0,
                if (source == ManagedLease.Source.HANDOFF) fixture.binding else null,
                { command, _, operation, result -> fixture.journalEntries += Triple(command, operation, result != null) },
                { fixture.now })
            var failures = 0
            lease.watchFailure { failures++ }
            val pool = Executors.newFixedThreadPool(2)
            val ticking = CompletableFuture.runAsync({ lease.tick() }, pool)
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.now = 350.0
                assertFailsWith<IllegalStateException> { lease.ensureActive() }
                assertEquals(ManagedLease.State.UNKNOWN, lease.state)
                assertEquals(1, failures)
            } finally {
                release.countDown()
            }
            try {
                val failure = ticking.handle { _, error -> error }.get(5, TimeUnit.SECONDS)
                assertIs<IllegalStateException>((failure as? CompletionException)?.cause ?: failure)
                assertEquals(ManagedLease.State.UNKNOWN, lease.state)
                assertEquals(1, failures)
                if (source == ManagedLease.Source.MANAGER) {
                    assertEquals(listOf(false), fixture.journalEntries.map { it.third })
                } else {
                    assertTrue(fixture.journalEntries.isEmpty())
                }
                assertFailsWith<IllegalStateException> { lease.ensureActive() }
            } finally {
                pool.shutdownNow()
                lease.abort()
            }
        }
    }

    @Test fun `tickとreleaseの同時実行は通信を直列化しjournal順序とRELEASEDを保全する`() {
        for (tickFirst in listOf(true, false)) {
            val firstEntered = CountDownLatch(1)
            val firstProceed = CountDownLatch(1)
            val inRpc = AtomicBoolean(false)
            val overlapDetected = AtomicBoolean(false)
            val enteredCommands = java.util.concurrent.CopyOnWriteArrayList<String>()
            val fixture = Fixture()
            val expectedFirst = if (tickFirst) "renew" else "release"
            val leaseClient = SupervisorClient { command, payload, id ->
                if (!inRpc.compareAndSet(false, true)) overlapDetected.set(true)
                enteredCommands += command
                try {
                    if (command == expectedFirst) {
                        firstEntered.countDown()
                        assertTrue(firstProceed.await(10, TimeUnit.SECONDS))
                    }
                    fixture.request(command, payload, id)
                } finally {
                    inRpc.set(false)
                }
            }
            val lease = ManagedLease(ManagedLease.Source.MANAGER, "test-owner", leaseClient, fixture.token, 300.0, null,
                { command, _, operation, result -> fixture.journalEntries += Triple(command, operation, result != null) },
                { fixture.now })
            val pool = Executors.newFixedThreadPool(2)
            val firstFuture = CompletableFuture.runAsync({ if (tickFirst) lease.tick() else lease.release() }, pool)
            try {
                assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
                val secondFuture = CompletableFuture.runAsync({ if (tickFirst) lease.release() else lease.tick() }, pool)
                Thread.sleep(50)
                assertEquals(listOf(expectedFirst), enteredCommands.toList())
                firstProceed.countDown()
                firstFuture.get(5, TimeUnit.SECONDS)
                val secondError = secondFuture.handle { _, error -> error }.get(5, TimeUnit.SECONDS)
                assertFalse(overlapDetected.get())
                assertEquals(ManagedLease.State.RELEASED, lease.state)
                if (tickFirst) {
                    assertNull(secondError)
                    assertEquals(listOf("renew", "release"), fixture.commands.map { it.first })
                    assertEquals(
                        listOf("renew" to false, "renew" to true, "release" to false, "release" to true),
                        fixture.journalEntries.map { it.first to it.third }
                    )
                } else {
                    assertIs<IllegalStateException>((secondError as? CompletionException)?.cause ?: secondError)
                    assertEquals(listOf("release"), fixture.commands.map { it.first })
                    assertEquals(
                        listOf("release" to false, "release" to true),
                        fixture.journalEntries.map { it.first to it.third }
                    )
                }
            } finally {
                firstProceed.countDown()
                pool.shutdownNow()
                lease.abort()
            }
        }
    }

    private fun offlineOpenClient(sessionId: String, generationUuid: String): SupervisorClient {
        val vector = Json.parseToJsonElement(
            requireNotNull(javaClass.getResourceAsStream("/managed/postgres-port-run-saved.json"))
                .use { it.readBytes() }.decodeToString()
        ).jsonObject
        val baseBinding = Json.decodeFromString<PostgresRunBinding>(vector.getValue("binding").toString())
        val bindingJson = Json.encodeToJsonElement(baseBinding.copy(generation = generationUuid))
        val responseBytes = PostgresWriterCodec.encodeResponse(
            PostgresWriterResponse(
                status = PostgresWriterStatus.OPENED,
                sessionUuid = sessionId,
                runSha256 = "a".repeat(64),
                stateRevision = 5L
            )
        )
        val responseSha256 = MessageDigest.getInstance("SHA-256")
            .digest(responseBytes).joinToString("") { "%02x".format(it) }
        return SupervisorClient { command, _, _ ->
            check(command == "writer-open")
            buildJsonObject {
                put("context", buildJsonObject {
                    put("writerMode", "offline-pg")
                    put("storageContractVersion", 2)
                    put("instanceId", "persistent-01")
                    put("epoch", 1)
                    put("generation", generationUuid)
                    put("sessionId", sessionId)
                    put("access", "edit")
                    put("binding", bindingJson)
                    put("artifactId", "a".repeat(64))
                    put("resourceState", "OPEN")
                })
                put("hostResponseJson", responseBytes.decodeToString())
                put("hostResponseSha256", responseSha256)
            }
        }
    }

    private class Fixture {
        var now = 100.0
        var fail = false
        var failureCode: String? = null
        var failFinish = false
        val commands = mutableListOf<Pair<String, JsonObject>>()
        val journal = mutableListOf<Pair<String, Boolean>>()
        val journalEntries = mutableListOf<Triple<String, String, Boolean>>()
        val token = buildJsonObject { put("instanceId", "persistent-01"); put("leaseId", "lease-secret"); put("epoch", 1); put("expectedGeneration", "generation-1") }
        val binding = buildJsonObject { put("runId", "run-1"); put("nonce", "nonce-1"); put("sessionId", "handoff-session") }
        var checked = buildJsonObject {
            put("instanceId", "persistent-01"); put("owner", "test-owner"); put("epoch", 1); put("generation", "generation-1")
            put("runId", "run-1"); put("nonce", "nonce-1"); put("expiresAt", 300.0); put("state", "RUNNING")
            put("generationBound", true); put("pending", 0); putJsonArray("writerSessions") {}
        }
        fun request(command: String, payload: JsonObject, @Suppress("UNUSED_PARAMETER") operationId: String): JsonObject {
            commands += command to payload
            if (fail) throw SupervisorFailure("RESULT_UNKNOWN")
            failureCode?.let { throw SupervisorFailure(it) }
            return if (command in setOf("reset", "prepare")) buildJsonObject { put("instanceId", "persistent-01"); put("generation", payload.getValue("generationId")); put("prepared", true) }
            else if (command == "lease-check") checked else buildJsonObject { put("instanceId", "persistent-01"); put("expiresAt", 400.0); put("epoch", 1); put("released", true) }
        }
        fun lease(source: ManagedLease.Source) = ManagedLease(source, "test-owner", SupervisorClient { command, payload, id ->
            request(command, payload, id)
        }, token, 300.0, if (source == ManagedLease.Source.HANDOFF) binding else null,
            { _, _, operation, result -> check(!failFinish || result == null); journal += operation to (result != null) }, { now })
    }
}
