package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.rs0325.mcicon.CancellationToken
import io.github.rs0325.mcicon.DiagnosticReport
import io.github.rs0325.mcicon.ExportResult
import io.github.rs0325.mcicon.ManagedOptions
import io.github.rs0325.mcicon.McIconException
import io.github.rs0325.mcicon.ProgressListener
import io.github.rs0325.mcicon.RenderRequest
import io.github.sushiericworkspace.sushiericdatamodel.data.core.identity.VanillaBlockId
import io.github.sushiericworkspace.sushiericdatamodel.data.core.identity.VanillaItemId
import io.github.sushiericworkspace.sushiericservermanager.app.MainApp
import io.github.sushiericworkspace.sushiericservermanager.editor.render.PreviewResources
import javafx.scene.image.Image
import javafx.scene.image.WritableImage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ItemIconServiceTest {

    @TempDir
    lateinit var tempDir: Path

    private val placeholderImg: Image = WritableImage(16, 16)
    private val missingImg: Image = WritableImage(16, 16)

    @Test
    fun `生成済みキャッシュはstatus=successのみReady解決しLRU追い出しとMissingフォールバックが動作する`() {
        val paths = createPaths()
        writeGenerationFixture(
            paths = paths,
            generationId = "gen-initial",
            complete = true,
            entries = listOf(
                FixtureEntry("minecraft:diamond_sword", "item", "success", "assets/minecraft/textures/item/diamond_sword.png", "sha-sword"),
                FixtureEntry("minecraft:deepslate_diamond_ore", "block", "success", "assets/minecraft/textures/block/deepslate_diamond_ore.png", "sha-ore"),
                FixtureEntry("minecraft:iron_ingot", "item", "success", "assets/minecraft/textures/item/iron_ingot.png", "sha-iron"),
                // mcicon-core 1.1.3 契約外（"succeeded"）は成功扱いしない
                FixtureEntry("minecraft:legacy_status", "item", "succeeded", "assets/minecraft/textures/item/legacy_status.png", "sha-legacy"),
                FixtureEntry("minecraft:broken_item", "item", "failed", null, null, code = "MISSING_MODEL", message = "モデルがありません")
            ),
            markActive = true
        )

        val engine = StubMcIconEngine()
        val diskLoads = AtomicInteger(0)
        // maxCacheEntries = 2 で LRU 追い出しを検証
        val service = createService(paths, engine, offline = true, maxCacheEntries = 2) { path ->
            diskLoads.incrementAndGet()
            Files.newInputStream(path).use { Image(it) }
        }

        try {
            assertTrue(service.loadCachedGeneration())
            assertEquals(0, engine.doctorCalls.get())
            assertEquals(0, engine.renderCalls.get())
            assertEquals(IconServicePhase.READY, service.state.phase)

            val sword = assertIs<ItemIconResolution.Ready>(service.resolveItem(VanillaItemId("diamond_sword")))
            assertEquals("mcicon:sha-sword", sword.revision)
            assertFalse(sword.isFallbackSkin)

            // キャッシュヒットで再読込なし
            val swordCached = assertIs<ItemIconResolution.Ready>(service.resolve("minecraft:diamond_sword"))
            assertSame(sword.image, swordCached.image)
            assertEquals(1, diskLoads.get())

            // 2件目・3件目を読むと最古の diamond_sword が LRU 追い出しされる
            assertIs<ItemIconResolution.Ready>(service.resolveBlock(VanillaBlockId("deepslate_diamond_ore")))
            assertIs<ItemIconResolution.Ready>(service.resolveItem(VanillaItemId("iron_ingot")))
            assertEquals(3, diskLoads.get())

            assertIs<ItemIconResolution.Ready>(service.resolveItem(VanillaItemId("diamond_sword")))
            assertEquals(4, diskLoads.get())

            // 契約外 status="succeeded" は Missing になる
            assertIs<ItemIconResolution.Missing>(service.resolve("legacy_status"))

            val broken = assertIs<ItemIconResolution.Missing>(service.resolve("broken_item"))
            assertSame(missingImg, broken.image)
            assertTrue(broken.detail.contains("MISSING_MODEL"))

            val nonexistent = assertIs<ItemIconResolution.Missing>(service.resolve("does_not_exist"))
            assertSame(missingImg, nonexistent.image)

            val invalid = assertIs<ItemIconResolution.Missing>(service.resolve("   "))
            assertSame(missingImg, invalid.image)
        } finally {
            service.close()
        }
    }

    @Test
    fun `doctorManagedのIO_FAILED例外にWSL2ゲストメモリ不足が含まれる場合もPrerequisiteNotMetを返す`() {
        val paths = createPaths()
        val engine = StubMcIconEngine(
            doctorHandler = { _, _, _, _ ->
                CompletableFuture.failedFuture(
                    McIconException(
                        "IO_FAILED",
                        "Input/output operation failed",
                        1,
                        IOException("guest実容量が自jobとoverheadの予算を満たしません\n対象file: lease.json")
                    )
                )
            }
        )
        val service = createService(paths, engine)
        try {
            val outcome = assertIs<GenerationOutcome.PrerequisiteNotMet>(
                service.generateOrResume().get(5, TimeUnit.SECONDS)
            )
            assertEquals(DiagnosticCause.WINDOWS_WSL_MEMORY_INSUFFICIENT, outcome.analysis.issues.single().cause)
            assertEquals(0, engine.renderCalls.get())
            assertEquals(IconServicePhase.PREREQUISITE_NOT_MET, service.state.phase)

            val placeholder = assertIs<ItemIconResolution.Placeholder>(
                service.resolveItem(VanillaItemId("diamond_sword"))
            )
            assertSame(placeholderImg, placeholder.image)
            assertEquals(PlaceholderReason.PREREQUISITE_NOT_MET, placeholder.reason)
        } finally {
            service.close()
        }
    }

    @Test
    fun `未完了世代は同一ディレクトリへoverwrite=falseで最大1回自動Resumeし跨ぎ再開やOUTPUT_MISMATCH回復も動作する`() {
        val paths = createPaths()
        val renderOutputs = mutableListOf<Path>()
        val renderOverwrites = mutableListOf<Boolean>()
        val mode = AtomicInteger(0)

        val engine = StubMcIconEngine(
            renderHandler = { request, _, progress, _ ->
                val step = mode.incrementAndGet()
                renderOutputs.add(request.output())
                renderOverwrites.add(request.overwrite())
                progress.onProgress(ProgressListener.ProgressEvent("render", "minecraft:diamond_sword", step, 2))
                when (step) {
                    1 -> {
                        writeManifestIntoDir(
                            generationDir = request.output(),
                            complete = false,
                            entries = listOf(
                                FixtureEntry("minecraft:diamond_sword", "item", "success", "assets/minecraft/textures/item/diamond_sword.png", "sha-sword")
                            )
                        )
                        CompletableFuture.completedFuture(
                            ExportResult("1.21.11", "icons", "manifest.json", false, 1, 1, emptyList())
                        )
                    }
                    2 -> {
                        // 自動 Resume 1 回目も未完了ならそこで停止（無限ループしない）
                        CompletableFuture.completedFuture(
                            ExportResult("1.21.11", "icons", "manifest.json", false, 1, 1, emptyList())
                        )
                    }
                    3 -> {
                        // 次回の手動 Resume で OUTPUT_MISMATCH が起きた場合、古いステージングが破棄される
                        CompletableFuture.failedFuture(
                            McIconException("OUTPUT_MISMATCH", "Output uses another settings", 1)
                        )
                    }
                    else -> {
                        writeManifestIntoDir(
                            generationDir = request.output(),
                            complete = true,
                            entries = listOf(
                                FixtureEntry("minecraft:diamond_sword", "item", "success", "assets/minecraft/textures/item/diamond_sword.png", "sha-sword"),
                                FixtureEntry("minecraft:stone", "block", "success", "assets/minecraft/textures/block/stone.png", "sha-stone")
                            )
                        )
                        CompletableFuture.completedFuture(
                            ExportResult("1.21.11", "icons", "manifest.json", true, 2, 0, emptyList())
                        )
                    }
                }
            }
        )

        val genIds = ArrayDeque(listOf("gen-a", "gen-b"))
        val service = createService(paths, engine, generationIdSupplier = { genIds.removeFirst() })
        try {
            // 1回目: 自動 Resume を最大 1 回のみ実行し失敗終了、ステージング gen-a を保持
            assertIs<GenerationOutcome.Failed>(service.generateOrResume().get(5, TimeUnit.SECONDS))
            assertEquals(2, renderOutputs.size)
            assertEquals(renderOutputs[0], renderOutputs[1])
            assertEquals(listOf(false, false), renderOverwrites)
            assertTrue(service.state.hasIncompleteGeneration)

            // 2回目: 跨ぎ Resume で gen-a を再利用 -> OUTPUT_MISMATCH で古いステージングが破棄される
            val mismatch = assertIs<GenerationOutcome.Failed>(service.generateOrResume(regenerate = false).get(5, TimeUnit.SECONDS))
            assertEquals("OUTPUT_MISMATCH", mismatch.code)
            assertEquals(renderOutputs[0], renderOutputs[2])
            assertFalse(paths.stagingGenerationFile.exists())

            // 3回目: ステージング破棄済みのため新世代 gen-b で正常完了できる
            val succeeded = assertIs<GenerationOutcome.Succeeded>(service.generateOrResume(regenerate = false).get(5, TimeUnit.SECONDS))
            assertEquals("gen-b", succeeded.generationId)
            assertFalse(succeeded.resumed)
            assertIs<ItemIconResolution.Ready>(service.resolveBlock(VanillaBlockId("stone")))
        } finally {
            service.close()
        }
    }

    @Test
    fun `cause連鎖内の容量不足やmcicon-core実在非再試行コードでは自動Resumeせず実原因メッセージを保持する`() {
        val nonRetryableErrors = listOf(
            McIconException("MANAGED_SETUP_REQUIRED", "setup required", 2) to "setup required",
            McIconException("MANAGED_RUNTIME_INVALID", "管理agentのhashが一致しません", 1) to "管理agentのhashが一致しません",
            McIconException("MANAGED_BUSY", "別の処理が実行中です", 1) to "別の処理が実行中です",
            McIconException("IO_FAILED", "Input/output operation failed", 1, IOException("管理環境の準備に必要な空き容量がありません")) to "管理環境の準備に必要な空き容量がありません"
        )

        for ((index, pair) in nonRetryableErrors.withIndex()) {
            val (error, expectedMessage) = pair
            val paths = createPaths("non-retry-$index")
            val engine = StubMcIconEngine(
                renderHandler = { _, _, _, _ -> CompletableFuture.failedFuture(error) }
            )
            val service = createService(paths, engine)
            try {
                val failed = assertIs<GenerationOutcome.Failed>(service.generateOrResume().get(5, TimeUnit.SECONDS))
                assertEquals(1, engine.renderCalls.get(), "再試行してはいけないエラー: ${error.code()}")
                assertTrue(failed.message.contains(expectedMessage), "実原因が失われている: ${failed.message}")
            } finally {
                service.close()
            }
        }
    }

    @Test
    fun `原子的再生成は途中失敗時に旧世代を保持し成功時に旧世代と失敗孤児世代を掃除する`() {
        val paths = createPaths()
        writeGenerationFixture(
            paths = paths,
            generationId = "gen-old",
            complete = true,
            entries = listOf(
                FixtureEntry("minecraft:diamond_sword", "item", "success", "assets/minecraft/textures/item/diamond_sword.png", "sha-old")
            ),
            markActive = true
        )

        val shouldSucceed = AtomicBoolean(false)
        val engine = StubMcIconEngine(
            renderHandler = { request, _, _, _ ->
                if (!shouldSucceed.get()) {
                    CompletableFuture.failedFuture(McIconException("MANAGED_SETUP_REQUIRED", "simulated failure", 2))
                } else {
                    writeManifestIntoDir(
                        generationDir = request.output(),
                        complete = true,
                        entries = listOf(
                            FixtureEntry("minecraft:diamond_sword", "item", "success", "assets/minecraft/textures/item/diamond_sword.png", "sha-new")
                        )
                    )
                    CompletableFuture.completedFuture(
                        ExportResult("1.21.11", "icons", "manifest.json", true, 1, 0, emptyList())
                    )
                }
            }
        )

        val genIds = ArrayDeque(listOf("gen-fail", "gen-new"))
        val service = createService(paths, engine, generationIdSupplier = { genIds.removeFirst() })
        try {
            assertTrue(service.loadCachedGeneration())
            assertEquals("mcicon:sha-old", assertIs<ItemIconResolution.Ready>(service.resolve("diamond_sword")).revision)

            // 1回目: 再生成失敗でも旧世代維持
            assertIs<GenerationOutcome.Failed>(service.generateOrResume(regenerate = true).get(5, TimeUnit.SECONDS))
            assertTrue(paths.generationDir("gen-old").exists())
            assertTrue(paths.generationDir("gen-fail").exists())
            assertEquals("gen-old", service.state.activeGenerationId)

            // 2回目: 再生成成功で新世代へ切替、旧世代 gen-old と失敗孤児 gen-fail の双方を掃除
            shouldSucceed.set(true)
            val outcome = assertIs<GenerationOutcome.Succeeded>(
                service.generateOrResume(regenerate = true).get(5, TimeUnit.SECONDS)
            )
            assertEquals("gen-new", outcome.generationId)
            assertEquals("mcicon:sha-new", assertIs<ItemIconResolution.Ready>(service.resolve("diamond_sword")).revision)
            assertFalse(paths.generationDir("gen-old").exists())
            assertFalse(paths.generationDir("gen-fail").exists())
            assertTrue(paths.generationDir("gen-new").exists())
        } finally {
            service.close()
        }
    }

    @Test
    fun `リスナー配信・例外耐性・解除と稼働中削除拒否およびruntimeRoot保護が動作する`() {
        val paths = createPaths()
        val runtimeMarker = paths.runtimeRoot.resolve("windows/ext4.vhdx").also {
            it.parent.createDirectories()
            it.writeText("protected")
        }
        val mcAssetMarker = paths.mcAssetsDir.resolve("1.21.11/client.jar").also {
            it.parent.createDirectories()
            it.writeText("asset")
        }
        writeGenerationFixture(
            paths = paths,
            generationId = "gen-1",
            complete = true,
            entries = listOf(
                FixtureEntry("minecraft:diamond_sword", "item", "success", "assets/minecraft/textures/item/diamond_sword.png", "sha-1")
            ),
            markActive = true
        )

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = StubMcIconEngine(
            renderHandler = { request, _, _, _ ->
                CompletableFuture.supplyAsync {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    writeManifestIntoDir(
                        generationDir = request.output(),
                        complete = true,
                        entries = listOf(
                            FixtureEntry("minecraft:diamond_sword", "item", "success", "assets/minecraft/textures/item/diamond_sword.png", "sha-2")
                        )
                    )
                    ExportResult("1.21.11", "icons", "manifest.json", true, 1, 0, emptyList())
                }
            }
        )

        val service = createService(paths, engine)
        val observedPhases = CopyOnWriteArrayList<IconServicePhase>()
        val throwingHandle = service.addListener { throw RuntimeException("listener error") }
        val handle = service.addListener { state ->
            observedPhases.add(state.phase)
            // リスナー内から参照系を呼んでもデッドロックしないこと
            service.resolve("diamond_sword")
        }
        try {
            assertTrue(service.loadCachedGeneration())
            assertTrue(IconServicePhase.READY in observedPhases)

            val job = service.generateOrResume(regenerate = true)
            assertTrue(started.await(5, TimeUnit.SECONDS))

            assertEquals(CacheDeleteResult.BUSY_GENERATING, service.deleteCache(includeMcAssets = true))
            assertTrue(paths.outputsDir.exists())
            assertTrue(runtimeMarker.exists())

            release.countDown()
            assertIs<GenerationOutcome.Succeeded>(job.get(5, TimeUnit.SECONDS))

            assertEquals(CacheDeleteResult.DELETED, service.deleteCache(includeMcAssets = false))
            assertFalse(paths.outputsDir.exists())
            assertTrue(mcAssetMarker.exists())
            assertTrue(runtimeMarker.exists())

            handle.close()
            throwingHandle.close()
            val countBeforeSecondDelete = observedPhases.size
            assertEquals(CacheDeleteResult.DELETED, service.deleteCache(includeMcAssets = true))
            assertEquals(countBeforeSecondDelete, observedPhases.size)
            assertFalse(mcAssetMarker.exists())
            assertTrue(runtimeMarker.exists())
        } finally {
            service.close()
        }
    }

    @Test
    fun `MainAppのstopから共有ItemIconServiceのcloseが呼ばれ解放完了を待ってからengineを閉じCLOSEDを維持する`() {
        val paths = createPaths()
        val started = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val engine = StubMcIconEngine(
            renderHandler = { _, _, _, cancellation ->
                CompletableFuture.supplyAsync {
                    started.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!cancellation.isCancelled && System.nanoTime() < deadline) {
                        Thread.sleep(10)
                    }
                    // ManagedRuntime.close() 相当の解放完了を模擬
                    Thread.sleep(50)
                    events.add("worker-released")
                    throw McIconException("CANCELLED", "Operation cancelled", 130)
                }
            },
            onClose = { events.add("engine-closed") }
        )

        val service = createService(paths, engine)
        val previous = ItemIconService.replaceSharedForTest(service)
        try {
            val future = service.generateOrResume()
            assertTrue(started.await(5, TimeUnit.SECONDS))

            val app = MainApp()
            app.stop()

            assertTrue(engine.closed.get())
            // 先に worker-released が完了してから engine-closed が呼ばれる順序を保証
            assertEquals(listOf("worker-released", "engine-closed"), events)
            assertEquals(IconServicePhase.CLOSED, service.state.phase)
            assertEquals(CacheDeleteResult.FAILED, service.deleteCache())
            assertIs<GenerationOutcome.Cancelled>(future.get(5, TimeUnit.SECONDS))
        } finally {
            ItemIconService.replaceSharedForTest(previous)
            service.close()
        }
    }

    private fun createPaths(subDir: String = "case"): IconCachePaths {
        val base = tempDir.resolve(subDir)
        return IconCachePaths(
            rootDir = base.resolve("icon-cache"),
            runtimeRoot = base.resolve("mcicon-runtime")
        )
    }

    private fun createService(
        paths: IconCachePaths,
        engine: McIconEngine,
        hostEnvironment: HostEnvironment = HostEnvironment(HostOs.WINDOWS, "amd64", 16_384L),
        offline: Boolean = false,
        maxCacheEntries: Int = 512,
        generationIdSupplier: () -> String = { "gen-${System.nanoTime()}" },
        imageLoader: (Path) -> Image = { path -> Files.newInputStream(path).use { Image(it) } }
    ): ItemIconService = ItemIconService(
        paths = paths,
        engine = engine,
        hostEnvironment = hostEnvironment,
        managedOptionsProvider = { env ->
            IconDiagnosticGuide.createManagedOptions(env)
        },
        offline = offline,
        minecraftVersion = ItemIconService.TARGET_MINECRAFT_VERSION,
        iconSize = ItemIconService.DEFAULT_ICON_SIZE,
        maxCacheEntries = maxCacheEntries,
        maxCacheBytes = 32L * 1024L * 1024L,
        imageLoader = imageLoader,
        bundledImageLoader = { resourcePath ->
            if (resourcePath == PreviewResources.ITEM) placeholderImg else missingImg
        },
        generationIdSupplier = generationIdSupplier,
        progressThrottleMillis = 0L
    )

    private data class FixtureEntry(
        val id: String,
        val kind: String,
        val status: String,
        val path: String?,
        val sha256: String?,
        val code: String? = null,
        val message: String? = null
    )

    private fun writeGenerationFixture(
        paths: IconCachePaths,
        generationId: String,
        complete: Boolean,
        entries: List<FixtureEntry>,
        markActive: Boolean
    ): Path {
        val genDir = paths.generationDir(generationId)
        writeManifestIntoDir(genDir, complete, entries)
        if (markActive) {
            paths.activeGenerationFile.parent.createDirectories()
            paths.activeGenerationFile.writeText(
                """{"generationId":"$generationId","minecraftVersion":"1.21.11","updatedAt":"2026-12-12T00:00:00Z"}"""
            )
        }
        return genDir
    }

    private fun writeManifestIntoDir(
        generationDir: Path,
        complete: Boolean,
        entries: List<FixtureEntry>
    ) {
        val iconsDir = generationDir.resolve("java/1.21.11/icons")
        iconsDir.createDirectories()

        val entryJson = entries.joinToString(",") { entry ->
            if (entry.path != null) {
                val pngFile = iconsDir.resolve(entry.path)
                pngFile.parent.createDirectories()
                pngFile.writeBytes(SAMPLE_PNG_BYTES)
            }
            buildString {
                append("""{"id":"${entry.id}","kind":"${entry.kind}","status":"${entry.status}"""")
                if (entry.path != null) append(""","path":"${entry.path}"""")
                if (entry.sha256 != null) append(""","sha256":"${entry.sha256}"""")
                if (entry.code != null) append(""","code":"${entry.code}"""")
                if (entry.message != null) append(""","message":"${entry.message}"""")
                append("}")
            }
        }

        iconsDir.resolve("manifest.json").writeText(
            """{"version":"1.21.11","mode":"icons","complete":$complete,"entries":[$entryJson]}"""
        )
    }

    private class StubMcIconEngine(
        private val doctorHandler: (String, ManagedOptions, ProgressListener, CancellationToken) -> CompletableFuture<DiagnosticReport> = { version, _, _, _ ->
            CompletableFuture.completedFuture(DiagnosticReport(version, true, emptyList()))
        },
        private val renderHandler: (RenderRequest, ManagedOptions, ProgressListener, CancellationToken) -> CompletableFuture<ExportResult> = { request, _, _, _ ->
            CompletableFuture.completedFuture(
                ExportResult(request.version(), "icons", "manifest.json", true, 0, 0, emptyList())
            )
        },
        private val onClose: () -> Unit = {}
    ) : McIconEngine {
        val doctorCalls = AtomicInteger(0)
        val renderCalls = AtomicInteger(0)
        val closed = AtomicBoolean(false)

        override fun doctorManaged(
            minecraftVersion: String,
            options: ManagedOptions,
            progress: ProgressListener,
            cancellation: CancellationToken
        ): CompletableFuture<DiagnosticReport> {
            doctorCalls.incrementAndGet()
            return doctorHandler(minecraftVersion, options, progress, cancellation)
        }

        override fun renderManaged(
            request: RenderRequest,
            options: ManagedOptions,
            progress: ProgressListener,
            cancellation: CancellationToken
        ): CompletableFuture<ExportResult> {
            renderCalls.incrementAndGet()
            return renderHandler(request, options, progress, cancellation)
        }

        override fun close() {
            closed.set(true)
            onClose()
        }
    }

    companion object {
        // 1x1 透過 PNG バイナリ
        private val SAMPLE_PNG_BYTES: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII="
        )
    }
}
