package io.github.sushiericworkspace.sushiericservermanager.app

import io.github.sushiericworkspace.sushiericservermanager.communication.managed.*
import javafx.application.Platform
import javafx.scene.Scene
import javafx.scene.control.*
import javafx.scene.layout.VBox
import javafx.stage.Stage
import javafx.stage.Window
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** 画面から正本の引継ぎ・SSH仲介を使います。通信先だけを合成し、実SSHやPは起動しません。 */
class ManagedConnectionLifecycleTest {
    @Test fun `引継ぎ接続を正常切断した後は候補なしでも同じ有効貸出へ再開始できる`() = withFixture { fixture ->
        val service = fixture.load("one")
        fixture.offer("one")
        val first = dialog(fixture, service) { stage, finished ->
            onFx {
                (stage.scene.lookup("#managed-purpose") as ComboBox<*>).selectionModel.select(ManagedConnectionPurpose.RUNNING.ordinal)
                assertFalse((stage.scene.lookup("#managed-begin") as Button).isDisabled)
                Platform.runLater { confirm() }
                (stage.scene.lookup("#managed-begin") as Button).fire()
            }
            finished.get(20, TimeUnit.SECONDS)!!
        }
        assertEquals(ManagedLease.Source.HANDOFF, first.lease!!.source)
        fixture.normalDisconnect(first.lease)
        assertEquals(ManagedLease.State.DETACHED, first.lease.state)
        assertTrue(service.handoffs().isEmpty())
        val second = dialog(fixture, service) { stage, finished ->
            onFx {
                (stage.scene.lookup("#managed-purpose") as ComboBox<*>).selectionModel.select(ManagedConnectionPurpose.RUNNING.ordinal)
                assertFalse((stage.scene.lookup("#managed-begin") as Button).isDisabled)
                Platform.runLater { confirm() }
                (stage.scene.lookup("#managed-begin") as Button).fire()
            }
            finished.get(20, TimeUnit.SECONDS)!!
        }
        assertNotEquals(first.profile.fixedBinding!!["sessionId"], second.profile.fixedBinding!!["sessionId"])
        assertEquals(first.lease.token, second.lease!!.token)
        fixture.normalDisconnect(second.lease)
        val original = fixture.state()
        for ((key, changed) in listOf("owner" to JsonPrimitive("other"), "epoch" to JsonPrimitive(2),
            "generation" to JsonPrimitive("other"), "leaseExpired" to JsonPrimitive(true))) {
            fixture.writeState(JsonObject(original + (key to changed)))
            dialog(fixture, service) { stage, _ ->
                onFx {
                    (stage.scene.lookup("#managed-purpose") as ComboBox<*>).selectionModel.select(ManagedConnectionPurpose.RUNNING.ordinal)
                    assertTrue((stage.scene.lookup("#managed-begin") as Button).isDisabled, key)
                }
            }
        }
        fixture.writeState(original)
        val records = fixture.profiles.getValue("one").file.parent.parent.resolve("handoffs").toFile().listFiles()!!
        assertEquals(2, records.size)
        assertTrue(records.all { Json.parseToJsonElement(it.readText()).jsonObject["state"] == JsonPrimitive("CLAIMED") })
        assertFalse(fixture.events().any { it["command"]?.jsonPrimitive?.content in setOf("acquire", "renew", "start") })
    }

    @Test fun `画面の接続先変更と同じ接続先の再読込は旧SSH仲介の終了を確認する`() = withFixture { fixture ->
        val service = fixture.load("one")
        dialog(fixture, service) { stage, _ ->
            var previous = service
            for (target in listOf("two", "one", "one")) {
                val oldClient = previous.profile.client() as SshSupervisorClient
                val oldProcess = fixture.process(previous.profile)
                onFx { selectProfile(stage, fixture.file(target)) }
                waitFor { activeService() !== previous && activeService()?.profile?.id == target && !(stage.scene.lookup("#managed-refresh") as Button).isDisabled }
                val current = activeService()!!
                fixture.track(current.profile)
                assertFalse(oldClient.isAvailable)
                assertTrue(oldProcess.waitFor(5, TimeUnit.SECONDS))
                assertEquals(0, oldProcess.exitValue())
                previous = current
            }
        }
        assertEquals(3, fixture.events().count { it["command"] == JsonPrimitive("close") })
    }

    @Test fun `旧SSH仲介の終了失敗では接続先を差し替えず所有を保持する`() = withFixture { fixture ->
        val service = fixture.load("one")
        dialog(fixture, service) { stage, _ ->
            Files.writeString(fixture.root.resolve("fail-close"), "one")
            onFx { selectProfile(stage, fixture.file("two")) }
            waitFor { (stage.scene.lookup("#managed-status") as Label).text.startsWith("ファイルまたは接続先を確認できませんでした") &&
                !(stage.scene.lookup("#managed-refresh") as Button).isDisabled }
            assertSame(service, activeService())
            assertSame(fixture.profiles.getValue("one"), service.profile)
            assertFalse(fixture.events().any { it["profileId"] == JsonPrimitive("two") })
            assertTrue(fixture.events().any { it["command"] == JsonPrimitive("close") })
        }
    }

    private fun <T> dialog(fixture: Fixture, service: ManagedConnectionService, action: (Stage, CompletableFuture<ManagedConnectionDialog.Selection?>) -> T): T {
        val field = ManagedConnectionDialog::class.java.getDeclaredField("service").apply { isAccessible = true }
        val previous = field.get(null)
        val settings = ManagedConnectionDialog::class.java.getDeclaredField("settings").apply { isAccessible = true }.get(null) as Properties
        val previousSettings = Properties().apply { putAll(settings) }
        val loaded = ManagedConnectionDialog::class.java.getDeclaredField("settingsLoaded").apply { isAccessible = true }
        val wasLoaded = loaded.getBoolean(null)
        loaded.setBoolean(null, true)
        for (id in listOf("one", "two")) {
            settings.setProperty("registered-environment.${fixture.file(id)}", fixture.file(id).toString())
            settings.setProperty("environment-name.${fixture.file(id)}", id)
        }
        settings.setProperty("clientPython", fixture.tools.python.toString())
        settings.setProperty("clientCli", fixture.tools.cli.toString())
        settings.setProperty("knownHosts", fixture.tools.knownHosts.toString())
        val owner = onFx {
            field.set(null, service)
            Stage().apply { scene = Scene(VBox(), 600.0, 400.0); show() }
        }
        val finished = CompletableFuture<ManagedConnectionDialog.Selection?>()
        Platform.runLater {
            try { finished.complete(ManagedConnectionDialog.show(owner)) }
            catch (error: Throwable) { finished.completeExceptionally(error) }
        }
        var stage: Stage? = null
        try {
            waitFor {
                stage = Window.getWindows().filterIsInstance<Stage>().find { it.title == "開発用サーバーに接続" }
                stage?.scene?.lookup("#managed-refresh")?.let { !(it as Button).isDisabled } == true
            }
            return action(stage!!, finished)
        } finally {
            onFx { activeService()?.profile?.let(fixture::track); stage?.close(); owner.close(); field.set(null, previous) }
            finished.get(20, TimeUnit.SECONDS)
            settings.clear(); settings.putAll(previousSettings)
            loaded.setBoolean(null, wasLoaded)
        }
    }

    private fun selectProfile(stage: Stage, file: Path) {
        val choices = stage.scene.lookup("#managed-environment") as ComboBox<*>
        val index = choices.items.indexOf(file)
        assertTrue(index >= 0)
        if (choices.value == file) choices.value = null
        choices.selectionModel.select(index)
    }

    private fun activeService(): ManagedConnectionService? =
        ManagedConnectionDialog::class.java.getDeclaredField("service").apply { isAccessible = true }.get(null) as ManagedConnectionService?

    private fun confirm() {
        val pane = Window.getWindows().mapNotNull { it.scene?.root as? DialogPane }.single()
        (pane.lookupButton(ButtonType.OK) as Button).fire()
    }

    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!onFx(condition)) {
            check(System.nanoTime() < end) { "画面の処理が期限内に完了しませんでした。" }
            Thread.sleep(25)
        }
    }

    private fun <T> onFx(action: () -> T): T {
        val started = CountDownLatch(1)
        try { Platform.startup { Platform.setImplicitExit(false); started.countDown() } }
        catch (_: IllegalStateException) { started.countDown() }
        assertTrue(started.await(20, TimeUnit.SECONDS))
        val task = FutureTask(action)
        Platform.runLater(task)
        return task.get(30, TimeUnit.SECONDS)
    }

    private fun withFixture(action: (Fixture) -> Unit) {
        assumeTrue(System.getProperty("glass.platform") == "headless")
        ManagedConnectionServiceTest.withFixture { _, root ->
            val fixture = Fixture(root)
            try { action(fixture) } finally { fixture.close() }
        }
    }

    private class Fixture(val root: Path) {
        val profiles = linkedMapOf<String, ConnectionProfile>()
        private val tracked = mutableListOf<ConnectionProfile>()
        private val python = requireNotNull(System.getenv("MANAGED_PYTHON"))
        private val contract = Path.of(requireNotNull(System.getenv("MANAGED_CONTRACT_DIRECTORY")))
        private val scripts = root.resolve("fake-scripts")
        val tools = ManagedClientTools(Path.of(python), scripts.resolve("dev-server.py"), root.resolve("known_hosts"))
        init {
            Files.createDirectories(scripts.resolve("dev_server"))
            Files.walk(contract.resolve("scripts/dev_server")).use { paths ->
                paths.filter { Files.isRegularFile(it) && (it.toString().endsWith(".py") || it.fileName.toString() == "contracts-v1.json") }.forEach { source ->
                    val target = scripts.resolve("dev_server").resolve(contract.resolve("scripts/dev_server").relativize(source))
                    Files.createDirectories(target.parent); Files.copy(source, target)
                }
            }
            Files.writeString(scripts.resolve("dev-server.py"), "")
            Files.writeString(scripts.resolve("dev_server/ssh_connection.py"), """
                import json
                from pathlib import Path
                class SshConnection:
                    def __init__(self, profile, instance, client, **options):
                        self.profile=profile; self.instance=instance; self.closed=False
                    def request(self, command, payload, *, operation_id, timeout):
                        root=Path(__file__).parents[2]
                        with (root/'events.jsonl').open('a',encoding='utf-8') as f:
                            f.write(json.dumps(dict(profileId=self.profile['profileId'],command=command))+'\n')
                        if command=='close':
                            self.closed=True
                            if (root/'fail-close').exists():
                                return dict(ok=False,operationId=operation_id,error=dict(code='CLOSE_FAILED'))
                            result=dict(closed=True)
                        else:
                            state=json.loads((root/'state.json').read_text())
                            if command=='status': result=dict(instances=[state])
                            elif command=='lease-check': result=state
                            else: raise AssertionError(command)
                        return dict(ok=True,operationId=operation_id,result=result)
                    def _unknown(self): self.closed=True
            """.trimIndent())
            writeState(buildJsonObject {
                put("instanceId", "persistent-01"); put("state", "RUNNING"); put("owner", "test-owner")
                put("epoch", 1); put("generation", "saved-generation"); put("generationBound", true)
                put("leaseExpired", false); put("expiresAt", System.currentTimeMillis() / 1000.0 + 3600)
                put("pending", 0); put("runId", "run-01"); put("nonce", "nonce-01"); putJsonArray("writerSessions") {}
            })
            runPython("""
                import sys
                from pathlib import Path
                sys.path.insert(0,str(Path(sys.argv[2])/'fake-scripts'))
                from dev_server.connection_profiles import ConnectionStore
                store=ConnectionStore(Path(sys.argv[2])/'private')
                for name in ('one','two'):
                    store.save_profile(dict(version=1,profileId=name,displayName=name,transport='ssh',targetOs='macos',host=name,
                        sshUser='test-user',managementRoot='/test/root',python='/test/python',cli='/test/scripts/dev-server.py',
                        instances=[dict(instanceId='persistent-01',displayName='試験用サーバー')],
                        approval=dict(operator='test-owner',reference='合成SSHのみ')))
            """.trimIndent())
        }
        fun file(id: String): Path = root.resolve("private/profiles/$id.json")
        fun track(profile: ConnectionProfile) { if (tracked.none { it === profile }) tracked += profile }
        fun load(id: String): ManagedConnectionService {
            val profile = ConnectionProfile.load(file(id), tools)
            profiles[id] = profile; track(profile)
            return ManagedConnectionService(profile)
        }
        fun state(): JsonObject = Json.parseToJsonElement(Files.readString(root.resolve("state.json"))).jsonObject
        fun writeState(value: JsonObject) { Files.writeString(root.resolve("state.json"), value.toString()) }
        fun events(): List<JsonObject> = root.resolve("events.jsonl").toFile().takeIf { it.exists() }?.readLines().orEmpty()
            .map { Json.parseToJsonElement(it).jsonObject }
        fun normalDisconnect(lease: ManagedLease) {
            writeState(JsonObject(state() + ("writerSessions" to buildJsonArray { add(buildJsonObject { put("status", "CLOSED") }) })))
            lease.writerClosed()
        }
        fun offer(id: String) {
            runPython("""
                import json,sys
                from pathlib import Path
                sys.path.insert(0,str(Path(sys.argv[1])/'scripts'))
                from dev_server.connection_profiles import ConnectionStore
                root=Path(sys.argv[2]); store=ConnectionStore(root/'private')
                checked=json.loads((root/'state.json').read_text())
                store.offer(store.profile('$id'),dict(instanceId='persistent-01',leaseId='private-lease',epoch=1,expectedGeneration='saved-generation'),
                    checked,owner='test-owner',source_client='human',target_client='manager')
            """.trimIndent())
        }
        fun process(profile: ConnectionProfile): Process =
            SshSupervisorClient::class.java.getDeclaredField("process").apply { isAccessible = true }.get(profile.client()) as Process
        private fun runPython(script: String) {
            val process = ProcessBuilder(python, "-B", "-c", script, contract.toString(), root.toString()).inheritIO().start()
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        }
        fun close() {
            for (profile in tracked) {
                runCatching { profile.closeUnused() }
                val process = process(profile)
                try { assertTrue(process.waitFor(5, TimeUnit.SECONDS), "合成仲介の終了未確認") }
                finally { if (process.isAlive) process.destroyForcibly().waitFor() }
            }
        }
    }
}
