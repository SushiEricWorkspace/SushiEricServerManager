package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** 正本のprivateストアと合成監督を接続し、画面の借用経路を検査します。 */
class ManagedConnectionServiceTest {
    @Test fun `候補だけ表示し他ownerと復旧待ちは借りず停止枠を暗黙起動しない`() = withFixture { profile, root ->
        var state = "RUNNING"
        var owner: JsonElement = JsonPrimitive("other-owner")
        val commands = mutableListOf<String>()
        val service = ManagedConnectionService(profile, SupervisorClient { command, _, _ ->
            commands += command
            when (command) {
                "list" -> buildJsonObject { putJsonArray("instances") {
                    add(buildJsonObject { put("instanceId", "persistent-01"); put("state", state); put("owner", owner); put("leaseExpired", false) })
                    add(buildJsonObject { put("instanceId", "not-approved"); put("state", "AVAILABLE") })
                } }
                "acquire" -> buildJsonObject {
                    put("instanceId", "persistent-01"); put("leaseId", "secret-test"); put("epoch", 1); put("generation", JsonNull)
                    put("expiresAt", System.currentTimeMillis() / 1000.0 + 3600); put("generationBound", false)
                }
                else -> error("暗黙操作：$command")
            }
        })
        assertEquals(1, service.instances().size)
        assertFailsWith<IllegalStateException> { service.borrow("persistent-01", "test-owner") }
        state = "RECOVERY_REQUIRED"; owner = JsonNull
        assertFailsWith<IllegalStateException> { service.borrow("persistent-01", "test-owner") }
        state = "AVAILABLE"
        val lease = service.borrow("persistent-01", "test-owner")
        try {
            assertEquals(ManagedLease.Source.MANAGER, lease.source)
            assertEquals(listOf("acquire"), commands.filter { it != "list" })
            assertEquals(JsonNull, lease.token["expectedGeneration"])
            assertFailsWith<IllegalStateException> { service.borrow("persistent-01", "test-owner") }
            assertTrue(ConnectionProfile.load(profile.file).pendingManagerOperation)
            assertFalse(root.resolve("fake-root").toFile().exists())
        } finally { lease.abort() }
    }
    @Test fun `acquire応答喪失はprivate UNKNOWNを保全して同じアプリも再起動も二重取得しない`() = withFixture { profile, _ ->
        val commands = mutableListOf<String>()
        val service = ManagedConnectionService(profile, SupervisorClient { command, _, _ ->
            commands += command
            if (command == "acquire") throw SupervisorFailure("RESULT_UNKNOWN")
            buildJsonObject { putJsonArray("instances") { add(buildJsonObject { put("instanceId", "persistent-01"); put("state", "AVAILABLE"); put("owner", JsonNull) }) } }
        })
        assertFailsWith<SupervisorFailure> { service.borrow("persistent-01", "test-owner") }
        assertFailsWith<IllegalStateException> { service.borrow("persistent-01", "test-owner") }
        assertEquals(1, commands.count { it == "acquire" })
        val reloaded = ConnectionProfile.load(profile.file)
        assertTrue(reloaded.pendingManagerOperation)
        val restarted = ManagedConnectionService(reloaded, SupervisorClient { _, _, _ -> error("再送禁止") })
        assertFailsWith<IllegalStateException> { restarted.borrow("persistent-01", "test-owner") }
    }
    @Test fun `キャンセル後のacquire成功応答を保持貸出へ変換せずprivate結果不明を残す`() = withFixture { profile, _ ->
        lateinit var service: ManagedConnectionService
        var acquired = 0
        service = ManagedConnectionService(profile, SupervisorClient { command, _, _ ->
            when (command) {
                "list" -> buildJsonObject { putJsonArray("instances") { add(buildJsonObject {
                    put("instanceId", "persistent-01"); put("state", "AVAILABLE"); put("owner", JsonNull)
                }) } }
                "acquire" -> {
                    acquired++
                    service.abort()
                    buildJsonObject {
                        put("instanceId", "persistent-01"); put("leaseId", "late-lease"); put("epoch", 1)
                        put("generation", JsonNull); put("expiresAt", System.currentTimeMillis() / 1000.0 + 3600)
                    }
                }
                else -> error("キャンセル後に自動操作しません")
            }
        })
        assertFailsWith<IllegalStateException> { service.borrow("persistent-01", "test-owner") }
        assertTrue(service.uncertain)
        assertNull(service.lease)
        assertTrue(ConnectionProfile.load(profile.file).pendingManagerOperation)
        assertFailsWith<IllegalStateException> { service.borrow("persistent-01", "test-owner") }
        assertEquals(1, acquired)
    }

    @Test fun `引継ぎの形式不正は送信前に拒否し入力訂正まで貸出と結果不明を残さない`() = withFixture { profile, _ ->
        val service = ManagedConnectionService(profile, SupervisorClient { _, _, _ -> error("入力拒否で監督へ送信しません") })
        val invalid = listOf(
            Triple("invalid id", "test-owner", "manager"),
            Triple("test-handoff", "invalid owner", "manager"),
            Triple("test-handoff", "test-owner", "client manager")
        )
        invalid.forEach { (handoff, owner, client) ->
            assertFailsWith<IllegalArgumentException> { service.claim(handoff, owner, client) }
            assertFalse(service.uncertain)
            assertNull(service.lease)
            assertFalse(ConnectionProfile.load(profile.file).pendingManagerOperation)
        }
        // 形式を訂正した明示要求はbridgeへ進み、存在しない引継ぎの失敗を保全します。
        assertFailsWith<SupervisorFailure> { service.claim("test-handoff", "test-owner", "manager") }
        assertTrue(service.uncertain)
        assertNull(service.lease)
    }

    @Test fun `設定済みボタン起動は借用準備起動を一度ずつ行い停止後は同じ貸出で再起動する`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile)
        val preset = ManagedServerPreset("test-owner", "a".repeat(64), 123L, "trial")
        try {
            val progress = mutableListOf<Int>()
            fixture.service.start("persistent-01", preset) { completed, total, _ ->
                assertEquals(4, total); progress += completed
            }
            assertEquals(listOf(0, 1, 2, 3, 4), progress)
            val first = fixture.generation
            assertEquals(listOf("acquire", "prepare", "start"), fixture.mutations())
            assertEquals(123L, fixture.commands.single { it.first == "prepare" }.second["seed"]?.jsonPrimitive?.long)
            assertEquals(first, fixture.service.lease!!.token["expectedGeneration"])
            fixture.service.lease!!.runtime("stop")
            fixture.service.start("persistent-01", preset)
            assertEquals(first, fixture.generation)
            assertEquals(listOf("acquire", "prepare", "start", "stop", "start"), fixture.mutations())
            assertSame(fixture.service.lease, fixture.service.connect("persistent-01", null))
            fixture.service.lease!!.runtime("stop")
            progress.clear()
            fixture.service.reset("persistent-01", preset) { completed, total, _ ->
                assertEquals(3, total); progress += completed
            }
            assertEquals(listOf(0, 1, 2, 3), progress)
            assertNotEquals(first, fixture.generation)
            assertEquals("trial", fixture.commands.single { it.first == "reset" }.second["templateId"]?.jsonPrimitive?.content)
            assertEquals("reset", fixture.mutations().last())
            assertEquals("READY", fixture.state)
            val resetGeneration = fixture.generation
            fixture.service.start("persistent-01", preset)
            assertEquals(resetGeneration, fixture.generation)
            assertEquals(listOf("reset", "start"), fixture.mutations().takeLast(2))
            assertEquals(1, fixture.mutations().count { it == "acquire" })
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `既存枠の起動はtemplate未設定なら借用前に拒否し設定済みtemplateだけを使う`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile).apply { generation = JsonPrimitive("old-generation") }
        assertFailsWith<IllegalArgumentException> { fixture.service.start("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 1, "")) }
        assertNull(fixture.service.lease)
        assertTrue(fixture.mutations().isEmpty())
        assertFalse(fixture.service.uncertain)
        try {
            fixture.service.start("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 1, "trial"))
            assertEquals(listOf("acquire", "reset", "start"), fixture.mutations())
            assertEquals("old-generation", fixture.commands.single { it.first == "reset" }.second["expectedGeneration"]?.jsonPrimitive?.content)
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `他ownerと復旧待ちの起動は貸出を取得せず世代準備の応答喪失では取り直さない`() = withFixture { profile, _ ->
        val preset = ManagedServerPreset("test-owner", "a".repeat(64), 1, "trial")
        for (state in listOf("RUNNING", "RECOVERY_REQUIRED")) {
            val fixture = ButtonFixture(profile).apply { this.state = state }
            assertFailsWith<IllegalStateException> { fixture.service.start("persistent-01", preset) }
            assertTrue(fixture.mutations().isEmpty())
        }
        val fixture = ButtonFixture(profile).apply { failPrepare = true }
        val progress = mutableListOf<Int>()
        assertFailsWith<SupervisorFailure> { fixture.service.start("persistent-01", preset) { completed, _, _ -> progress += completed } }
        assertEquals(listOf(0, 1, 2), progress)
        assertEquals(ManagedLease.State.UNKNOWN, fixture.service.lease!!.state)
        assertTrue(ConnectionProfile.load(profile.file).pendingManagerOperation)
        assertFailsWith<IllegalStateException> { fixture.service.start("persistent-01", preset) }
        assertEquals(listOf("acquire", "prepare"), fixture.mutations())
    }

    @Test fun `停止中準備は既存PG世代を別世代へ固定し起動せず返却する`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile).apply { generation = JsonPrimitive("saved-generation") }
        try {
            val preset = ManagedServerPreset("test-owner", "a".repeat(64), 1, "trial")
            fixture.service.prepareStopped("persistent-01", preset, approved(profile))
            assertEquals(listOf("acquire", "reset"), fixture.mutations())
            val lease = fixture.service.lease!!
            val generation = lease.token.getValue("expectedGeneration")
            assertEquals(fixture.generation, generation)
            fixture.service.prepareStopped("persistent-01", preset, approved(profile))
            assertEquals(listOf("acquire", "reset"), fixture.mutations())
            assertSame(lease, fixture.service.connect("persistent-01", null, ManagedMode.OFFLINE_PG))
            fixture.service.releaseStopped("persistent-01")
            assertEquals(ManagedLease.State.RELEASED, lease.state)
            assertEquals(listOf("acquire", "reset", "release"), fixture.mutations())
            val release = fixture.commands.single { it.first == "release" }.second
            assertEquals(setOf("instanceId", "leaseId", "epoch", "expectedGeneration"), release.keys)
            assertEquals(generation, release["expectedGeneration"])
            assertEquals("test-owner", fixture.commands.last { it.first == "lease-check" }.second["owner"]?.jsonPrimitive?.content)
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `未準備取消は同じ貸出だけを返しRUNNINGと未解決writerは送信前に止める`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile).apply { generation = JsonPrimitive("saved-generation") }
        val lease = fixture.service.borrow("persistent-01", "test-owner")
        try {
            fixture.state = "RUNNING"
            assertFailsWith<IllegalStateException> { fixture.service.releaseStopped("persistent-01") }
            assertFalse(fixture.mutations().contains("release"))
            fixture.state = "LEASED_STOPPED"
            fixture.service.releaseStopped("persistent-01")
            assertEquals(listOf("acquire", "release"), fixture.mutations())
            assertFalse(fixture.bound)
        } finally { lease.abort() }
    }

    @Test fun `停止中準備の入力不備と別ownerは借用前拒否し準備応答喪失は取り直さない`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile).apply { generation = JsonPrimitive("saved-generation") }
        assertFailsWith<IllegalArgumentException> {
            fixture.service.prepareStopped("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 1, ""), approved(profile))
        }
        assertTrue(fixture.mutations().isEmpty())
        fixture.failPrepare = true
        try {
            assertFailsWith<SupervisorFailure> {
                fixture.service.prepareStopped("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 1, "trial"), approved(profile))
            }
            assertEquals(ManagedLease.State.UNKNOWN, fixture.service.lease!!.state)
            assertFailsWith<IllegalStateException> { fixture.service.releaseStopped("persistent-01") }
            assertEquals(listOf("acquire", "reset"), fixture.mutations())
            assertTrue(ConnectionProfile.load(profile.file).pendingManagerOperation)
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `停止中PGは承認済み固定generationと割当IDを渡しNEW_GAMEからH編集を開始しない`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile)
        val selected = ManagedPreparation.load(profile, profile.file.parent.parent.resolve("new-request.json"), "persistent-01")
        try {
            fixture.service.borrow("persistent-01", "test-owner")
            fixture.service.prepareStopped("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 7, ""), selected)
            val request = fixture.commands.single { it.first == "prepare" }.second
            assertEquals("11111111-1111-4111-8111-111111111111", request["generationId"]?.jsonPrimitive?.content)
            assertEquals("22222222-2222-4222-8222-222222222222", request["allocationOperationId"]?.jsonPrimitive?.content)
            assertEquals(7, request["seed"]?.jsonPrimitive?.int)
            assertFalse(fixture.service.lease!!.offlineEditCandidate)
            fixture.service.instances()
            assertFailsWith<IllegalStateException> { fixture.service.connect("persistent-01", null, ManagedMode.OFFLINE_PG) }
            fixture.service.releaseStopped("persistent-01")
            assertEquals(listOf("acquire", "prepare", "release"), fixture.mutations())
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `正式snapshot復元は固定世代を送り入力改変とartifact不一致は借用前に止める`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile)
        val selected = approved(profile)
        assertFailsWith<IllegalArgumentException> {
            fixture.service.prepareStopped("persistent-01", ManagedServerPreset("test-owner", "b".repeat(64), 1, ""), selected, "saved-source")
        }
        assertTrue(fixture.mutations().isEmpty())
        val path = profile.file.parent.parent.resolve("restore-request.json").toFile()
        val raw = path.readText()
        path.writeText(raw.replace("\"purpose\": \"RESTORE_EMPTY\"", "\"purpose\": \"NEW_GAME\"").replace("\"snapshotSha256\": \"" + "f".repeat(64) + "\"", "\"snapshotSha256\": null"))
        assertFails { fixture.service.prepareStopped("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 1, ""), selected, "saved-source") }
        assertTrue(fixture.mutations().isEmpty())
        path.writeText(raw)
        try {
            fixture.service.prepareStopped("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 1, ""), selected, "saved-source")
            val request = fixture.commands.single { it.first == "restore" }.second
            assertEquals("saved-source", request["snapshotId"]?.jsonPrimitive?.content)
            assertEquals(selected.generation, request["generationId"]?.jsonPrimitive?.content)
            assertFalse(request.containsKey("allocationOperationId"))
            assertFalse(request.containsKey("templateId"))
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `NEW_GAMEの初回操作は正式割当を待つ借用だけとし未準備のまま取消できる`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile)
        val selected = ManagedPreparation.load(profile, profile.file.parent.parent.resolve("new-request.json"), "persistent-01")
        try {
            fixture.service.prepareStopped("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 7, ""), selected)
            assertEquals(listOf("acquire"), fixture.mutations())
            assertFailsWith<IllegalStateException> {
                fixture.service.start("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 7, "trial"))
            }
            assertFailsWith<IllegalStateException> {
                fixture.service.reset("persistent-01", ManagedServerPreset("test-owner", "a".repeat(64), 7, "trial"))
            }
            assertEquals(listOf("acquire"), fixture.mutations())
            assertFalse(fixture.bound)
            assertEquals(JsonNull, fixture.service.lease!!.token["expectedGeneration"])
            fixture.service.releaseStopped("persistent-01")
            assertEquals(listOf("acquire", "release"), fixture.mutations())
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `一括開始は担当者待ちで止まり明示続行だけが同じ貸出を準備し新規データへ暗黙接続しない`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile)
        val selected = ManagedPreparation.load(profile, profile.file.parent.parent.resolve("new-request.json"), "persistent-01")
        val preset = ManagedServerPreset(profile.operator, selected.artifactId, 17, "")
        val stages = mutableListOf<String>()
        try {
            fun begin(continuing: Boolean = false) = fixture.service.begin("persistent-01", ManagedMode.OFFLINE_PG,
                preset, selected, "", null, continuing) { _, _, message -> stages += message }
            assertEquals(ManagedConnectionService.BeginResult.WAITING_FOR_PERMISSION, begin())
            assertEquals(listOf("acquire"), fixture.mutations())
            val lease = fixture.service.lease!!
            assertEquals(ManagedConnectionService.BeginResult.WAITING_FOR_PERMISSION, begin())
            assertEquals(listOf("acquire"), fixture.mutations())
            assertEquals(ManagedConnectionService.BeginResult.DATA_READY, begin(true))
            assertSame(lease, fixture.service.lease)
            assertEquals(listOf("acquire", "prepare"), fixture.mutations())
            assertEquals(selected.artifactId, fixture.commands.single { it.first == "prepare" }.second["artifactId"]?.jsonPrimitive?.content)
            assertEquals(17, fixture.commands.single { it.first == "prepare" }.second["seed"]?.jsonPrimitive?.int)
            assertTrue(stages.any { it.contains("運用担当者の作業を待っています") })
            assertTrue(stages.any { it.contains("準備したデータを確認") })
            assertFailsWith<IllegalStateException> { fixture.service.connect("persistent-01", null, ManagedMode.OFFLINE_PG) }
            assertFalse(fixture.mutations().any { it.startsWith("writer-") || it == "start" })
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `起動中を編集する一括開始は準備後の起動と接続を一度だけ続ける`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile)
        val selected = ManagedPreparation.load(profile, profile.file.parent.parent.resolve("new-request.json"), "persistent-01")
        val preset = ManagedServerPreset(profile.operator, selected.artifactId, 0, "")
        try {
            assertEquals(ManagedConnectionService.BeginResult.WAITING_FOR_PERMISSION,
                fixture.service.begin("persistent-01", ManagedMode.RUNNING, preset, selected, "", null))
            assertEquals(ManagedConnectionService.BeginResult.CONNECT,
                fixture.service.begin("persistent-01", ManagedMode.RUNNING, preset, selected, "", null, true))
            assertEquals(listOf("acquire", "prepare", "start"), fixture.mutations())
            val lease = fixture.service.lease!!
            assertEquals(ManagedMode.RUNNING, lease.connectionProfile(profile).mode)
            lease.writerClosed()
            assertEquals(ManagedConnectionService.BeginResult.CONNECT,
                fixture.service.begin("persistent-01", ManagedMode.RUNNING, null, null, "", null))
            assertEquals(listOf("acquire", "prepare", "start"), fixture.mutations())
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `保存済みデータからの一括開始は復元照合して起動せず編集接続へ進む`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile).apply { generation = JsonPrimitive("saved-generation") }
        val selected = approved(profile)
        try {
            assertEquals(ManagedConnectionService.BeginResult.CONNECT,
                fixture.service.begin("persistent-01", ManagedMode.OFFLINE_PG,
                    ManagedServerPreset(profile.operator, selected.artifactId, 0, "trial"), selected, "", null))
            assertEquals(listOf("acquire", "reset"), fixture.mutations())
            assertEquals(selected.generation, fixture.generation.jsonPrimitive.content)
            assertEquals(ManagedMode.OFFLINE_PG, fixture.service.lease!!.connectionProfile(profile, ManagedMode.OFFLINE_PG).mode)
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `待機後に準備ファイルが変わると続行を拒否し別の要求を作らない`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile)
        val file = profile.file.parent.parent.resolve("new-request.json")
        val selected = ManagedPreparation.load(profile, file, "persistent-01")
        val preset = ManagedServerPreset(profile.operator, selected.artifactId, 0, "")
        try {
            fixture.service.begin("persistent-01", ManagedMode.OFFLINE_PG, preset, selected, "", null)
            val original = file.toFile().readText()
            file.toFile().writeText(original.replace("a".repeat(64), "b".repeat(64)))
            assertFailsWith<IllegalArgumentException> {
                fixture.service.begin("persistent-01", ManagedMode.OFFLINE_PG, preset, selected, "", null, true)
            }
            assertEquals(listOf("acquire"), fixture.mutations())
            assertFalse(fixture.service.uncertain)
        } finally { fixture.service.lease?.abort() }
    }

    @Test fun `一括開始の準備応答喪失をUNKNOWNとして保全し起動も再取得もしない`() = withFixture { profile, _ ->
        val fixture = ButtonFixture(profile).apply { failPrepare = true }
        val selected = approved(profile)
        val preset = ManagedServerPreset(profile.operator, selected.artifactId, 0, "trial")
        try {
            assertFailsWith<SupervisorFailure> {
                fixture.service.begin("persistent-01", ManagedMode.RUNNING, preset, selected, "", null)
            }
            assertFailsWith<IllegalStateException> {
                fixture.service.begin("persistent-01", ManagedMode.RUNNING, preset, selected, "", null)
            }
            assertEquals(listOf("acquire", "reset"), fixture.mutations())
            assertEquals(ManagedLease.State.UNKNOWN, fixture.service.lease!!.state)
            assertTrue(ConnectionProfile.load(profile.file).pendingManagerOperation)
        } finally { fixture.service.lease?.abort() }
    }

    /** Managerの送信順と応答処理だけを検査します。PGの採用証明は実P受入で別に確認します。 */
    internal class ButtonFixture(profile: ConnectionProfile) {
        var state = "AVAILABLE"
        var generation: JsonElement = JsonNull
        var bound = false
        var failPrepare = false
        val commands = mutableListOf<Pair<String, JsonObject>>()
        fun mutations() = commands.map { it.first }.filter { it != "list" && it != "lease-check" }
        val service = ManagedConnectionService(profile, SupervisorClient { command, payload, _ ->
            commands += command to payload
            val expires = System.currentTimeMillis() / 1000.0 + 3600
            when (command) {
                "list" -> buildJsonObject { putJsonArray("instances") { add(buildJsonObject {
                    put("instanceId", "persistent-01"); put("state", state); put("generation", generation)
                    put("generationBound", bound)
                    put("owner", if (state == "AVAILABLE") JsonNull else JsonPrimitive("test-owner")); put("leaseExpired", false)
                }) } }
                "acquire" -> { state = "LEASED_STOPPED"; buildJsonObject {
                    put("instanceId", "persistent-01"); put("leaseId", "test-private-lease"); put("epoch", 1)
                    put("generation", generation); put("expiresAt", expires); put("generationBound", false)
                } }
                "prepare", "reset", "restore" -> {
                    if (failPrepare) throw SupervisorFailure("RESULT_UNKNOWN")
                    generation = payload.getValue("generationId"); bound = true; state = "READY"
                    buildJsonObject { put("instanceId", "persistent-01"); put("generation", generation); put("prepared", true) }
                }
                "lease-check" -> buildJsonObject {
                    put("instanceId", "persistent-01"); put("owner", "test-owner"); put("epoch", 1)
                    put("generation", generation); put("generationBound", bound); put("expiresAt", expires); put("state", state)
                    put("runId", "test-run"); put("nonce", "test-nonce"); putJsonArray("writerSessions") {}
                }
                "release" -> { check(state in setOf("READY", "LEASED_STOPPED")); state = "AVAILABLE"; buildJsonObject { put("instanceId", "persistent-01"); put("epoch", 1); put("released", true) } }
                "start" -> { state = "RUNNING"; buildJsonObject {
                    put("instanceId", "persistent-01"); put("generation", generation); put("running", true)
                } }
                "stop" -> { state = "LEASED_STOPPED"; buildJsonObject {
                    put("instanceId", "persistent-01"); put("generation", generation); put("runtimeStopped", true)
                    put("modSaveCompleted", true); put("jvmAndChildrenExited", true); put("exitCode", 0)
                } }
                else -> error("暗黙操作：$command")
            }
        })
    }

    private fun approved(profile: ConnectionProfile) = ManagedPreparation.load(profile,
        profile.file.parent.parent.resolve("restore-request.json"), "persistent-01")

    companion object {
        internal fun withFixture(test: (ConnectionProfile, Path) -> Unit) {
            val python = System.getenv("MANAGED_PYTHON")
            val contract = System.getenv("MANAGED_CONTRACT_DIRECTORY")
            assumeTrue(python != null && contract != null, "正本Python 3.12の検証環境を指定してください")
            val root = createTempDirectory("manager-profile-").toRealPath()
            try {
                val script = """
                    import json, socket, sys
                    from pathlib import Path
                    sys.path.insert(0, str(Path(sys.argv[1]) / "scripts"))
                    from dev_server.connection_profiles import ConnectionStore
                    root = Path(sys.argv[2])
                    profile = {"version":1,"profileId":"test","displayName":"試験","transport":"local",
                      "targetOs":"windows" if sys.platform == "win32" else "macos","host":socket.gethostname(),
                      "managementRoot":str(root / "fake-root"),"python":sys.executable,"cli":str(Path(sys.argv[1]) / "scripts/dev-server.py"),
                      "instances":[{"instanceId":"persistent-01","displayName":"試験1"}],"approval":{"operator":"test-owner","reference":"合成監督のみ"}}
                    ConnectionStore(root / "private").save_profile(profile)
                    from dev_server import storage
                    generation = "11111111-1111-4111-8111-111111111111"
                    request = dict(format=1, purpose="RESTORE_EMPTY", operationId="22222222-2222-4222-8222-222222222222",
                        target=dict(deploymentUuid="33333333-3333-4333-8333-333333333333",
                            databaseUuid="44444444-4444-4444-8444-444444444444", worldUuid="55555555-5555-4555-8555-555555555555",
                            generation=generation), snapshotSha256="f"*64, databaseName="test_db", ownerRole="test_owner",
                        maintenanceRole="test_maintenance", runtimeRole="test_game",
                        worldRoot=str(root / "fake-root/instances/persistent-01/generations" / generation / "world"),
                        ownershipDirectory=str(root / "ownership"), artifactId="a"*64)
                    storage.write(root / "private/restore-request.json", json.dumps(request).encode())
                    request.update(purpose="NEW_GAME", snapshotSha256=None)
                    storage.write(root / "private/new-request.json", json.dumps(request).encode())
                """.trimIndent()
                val scriptFile = root.resolve("fixture.py").toFile().apply { writeText(script, Charsets.UTF_8) }
                val process = ProcessBuilder(python!!, "-B", scriptFile.absolutePath, contract!!, root.toString()).inheritIO().start()
                assertEquals(0, process.waitFor())
                test(ConnectionProfile.load(root.resolve("private/profiles/test.json")), root)
            } finally { root.toFile().deleteRecursively() }
        }
    }
}
