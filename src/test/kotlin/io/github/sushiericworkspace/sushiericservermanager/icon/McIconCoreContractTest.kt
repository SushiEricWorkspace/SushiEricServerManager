package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.rs0325.mcicon.CancellationToken
import io.github.rs0325.mcicon.MCIconGenerator
import io.github.rs0325.mcicon.ManagedOptions
import io.github.rs0325.mcicon.ProgressListener
import io.github.rs0325.mcicon.RenderRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `mcicon-core:1.1.3` / `mcicon-worker:1.1.3` のクラスパス同梱物と公開 API 契約を、
 * VM/WSL・外部通信を一切起動せずヘッドレスかつ副作用なしで検証するテスト。
 */
class McIconCoreContractTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `クラスパス上にmcicon-coreとmcicon-workerの必須同梱物と1_21_11のverified定義が存在する`() {
        val loader = MCIconGenerator::class.java.classLoader
        assertNotNull(loader.getResource("META-INF/mcicon/runtime/pins.json"))
        assertNotNull(loader.getResource("META-INF/mcicon/worker/agent.jar"))
        assertNotNull(loader.getResource("META-INF/mcicon/worker/version.properties"))

        val releasesStream = assertNotNull(loader.getResourceAsStream("adapters/releases.json"))
        val releasesText = releasesStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = Json.parseToJsonElement(releasesText).jsonObject
        val versions = assertNotNull(root["versions"]?.jsonArray, "adapters/releases.json に versions 配列がありません")

        val entry12111 = versions.firstOrNull { elem ->
            elem.jsonObject["id"]?.jsonPrimitive?.contentOrNull == "1.21.11"
        }?.jsonObject
        assertNotNull(entry12111, "adapters/releases.json に 1.21.11 が含まれていません")
        assertEquals("verified", entry12111["status"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `MCIconGeneratorのminecraftDirectory=null生成とMcIconGeneratorEngineのclose後拒否が契約どおり動作する`() {
        val cacheDir = tempDir.resolve("mc-assets")
        MCIconGenerator(cacheDir, true, ProgressListener.NONE, CancellationToken(), null).use {
            // インスタンス生成と即 close のみ（doctor/render は実行しない）
        }

        val options = IconDiagnosticGuide.createManagedOptions(
            env = HostEnvironment(HostOs.MAC, "aarch64", 8_192L),
            defaults = ManagedOptions.defaults()
        )
        assertTrue(options.heapMemoryMiB() < options.containerMemoryMiB())

        val request = RenderRequest(
            ItemIconService.TARGET_MINECRAFT_VERSION,
            emptyList(),
            true,
            "all",
            ItemIconService.DEFAULT_ICON_SIZE,
            tempDir.resolve("out"),
            false,
            false,
            false
        )
        assertEquals("1.21.11", request.version())
        assertTrue(request.all())
        assertEquals(64, request.size())

        val engine = McIconGeneratorEngine(cacheDir)
        engine.close()
        val failedFuture = engine.doctorManaged("1.21.11", options, ProgressListener.NONE, CancellationToken())
        val ex = assertFailsWith<ExecutionException> { failedFuture.get() }
        assertTrue(ex.cause is IllegalStateException)
    }
}
