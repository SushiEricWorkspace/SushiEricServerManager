package io.github.sushiericworkspace.sushiericservermanager.icon.head

import io.github.rs0325.mcicon.CancellationToken
import io.github.rs0325.mcicon.DiagnosticReport
import io.github.rs0325.mcicon.ExportResult
import io.github.rs0325.mcicon.ManagedOptions
import io.github.rs0325.mcicon.ProgressListener
import io.github.rs0325.mcicon.RenderRequest
import io.github.sushiericworkspace.sushiericdatamodel.data.core.identity.VanillaItemId
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.HeadSkinSource
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.ItemBaseData
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.ItemInternalId
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.mutable.MutableHeadSkinData
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.mutable.MutableItemBaseData
import io.github.sushiericworkspace.sushiericservermanager.icon.CacheDeleteResult
import io.github.sushiericworkspace.sushiericservermanager.icon.HostEnvironment
import io.github.sushiericworkspace.sushiericservermanager.icon.HostOs
import io.github.sushiericworkspace.sushiericservermanager.icon.IconCachePaths
import io.github.sushiericworkspace.sushiericservermanager.icon.ItemIconResolution
import io.github.sushiericworkspace.sushiericservermanager.icon.ItemIconService
import io.github.sushiericworkspace.sushiericservermanager.icon.McIconEngine
import javafx.scene.image.WritableImage
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ItemIconServiceHeadSkinTest {

    @TempDir
    lateinit var tempDir: Path

    private val unusedEngine = object : McIconEngine {
        override fun doctorManaged(
            minecraftVersion: String,
            options: ManagedOptions,
            listener: ProgressListener,
            cancellation: CancellationToken
        ): CompletableFuture<DiagnosticReport> = error("unused")

        override fun renderManaged(
            request: RenderRequest,
            options: ManagedOptions,
            listener: ProgressListener,
            cancellation: CancellationToken
        ): CompletableFuture<ExportResult> = error("unused")

        override fun close() = Unit
    }

    private fun sampleSkinPng(): ByteArray {
        val img = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 16) {
            for (x in 0 until 24) {
                img.setRGB(x, y, (0xFF shl 24) or (90 shl 16) or (140 shl 8) or 210)
            }
        }
        val out = ByteArrayOutputStream()
        check(ImageIO.write(img, "PNG", out))
        return out.toByteArray()
    }

    private fun encodeTexture(url: String): String =
        Base64.getEncoder().encodeToString(
            """{"textures":{"SKIN":{"url":"$url"}}}""".toByteArray(Charsets.UTF_8)
        )

    private fun headItem(internalId: String, source: HeadSkinSource, value: String): ItemBaseData =
        MutableItemBaseData(internalId = ItemInternalId(internalId)).apply {
            this.id = "test.$internalId"
            this.itemDetail.vanillaId = VanillaItemId("player_head")
            this.itemDetail.mutableHeadSkin = MutableHeadSkinData(source, value)
        }.freeze()

    private fun createService(
        offline: Boolean,
        headSkinRepo: HeadSkinCacheRepository,
        debounceMillis: Long = 50L
    ): ItemIconService {
        val paths = IconCachePaths(
            rootDir = tempDir.resolve("icon-cache"),
            runtimeRoot = tempDir.resolve("runtime-root")
        )
        return ItemIconService(
            paths = paths,
            engine = unusedEngine,
            hostEnvironment = HostEnvironment(HostOs.WINDOWS, "amd64", 16_384L),
            managedOptionsProvider = { ManagedOptions.defaults() },
            offline = offline,
            minecraftVersion = ItemIconService.TARGET_MINECRAFT_VERSION,
            iconSize = 64,
            maxCacheEntries = 64,
            maxCacheBytes = 4L * 1024L * 1024L,
            imageLoader = { WritableImage(64, 64) },
            bundledImageLoader = { WritableImage(16, 16) },
            generationIdSupplier = { "gen-1" },
            progressThrottleMillis = 0L,
            headSkinRepository = headSkinRepo,
            headSkinDebounceMillis = debounceMillis
        )
    }

    @Test
    fun `未キャッシュのhead取得はデバウンスと重複抑止付きで非同期実行され完了通知後にReadyを返す`() {
        val httpCalls = AtomicInteger(0)
        val url = "https://textures.minecraft.net/texture/1122334455667788"
        val pngBytes = sampleSkinPng()
        val headSkinsDir = tempDir.resolve("icon-cache/head-skins")

        val repo = HeadSkinCacheRepository(
            headSkinsDir = headSkinsDir,
            offline = false,
            binaryHttpClient = {
                httpCalls.incrementAndGet()
                Thread.sleep(20)
                HeadSkinBinaryResponse(200, pngBytes)
            },
            imageLoader = { WritableImage(64, 64) }
        )

        createService(offline = false, headSkinRepo = repo, debounceMillis = 50L).use { service ->
            val notified = CountDownLatch(1)
            service.addListener { notified.countDown() }

            val itemA = headItem("head-a", HeadSkinSource.TEXTURE, encodeTexture(url))
            val itemB = headItem("head-b", HeadSkinSource.TEXTURE, encodeTexture(url))

            // 同一 URL を複数アイテムから同時要求しても即座に Placeholder を返す
            val initialA = service.resolveItem(itemA)
            val initialB = service.resolveItem(itemB)
            assertIs<ItemIconResolution.Placeholder>(initialA)
            assertIs<ItemIconResolution.Placeholder>(initialB)

            assertTrue(notified.await(5, TimeUnit.SECONDS), "ヘッド画像合成完了のリスナー通知が届きませんでした")

            val resolved = service.resolveItem(itemA)
            assertIs<ItemIconResolution.Ready>(resolved)
            assertFalse(resolved.isFallbackSkin)
            assertEquals("head:${HeadSkinUrlValidator.sha256Hex(url)}", resolved.revision)
            assertEquals(1, httpCalls.get(), "同一テクスチャ取得が重複実行されました")

            // deleteCache で head-skins/ も一括削除される
            assertEquals(CacheDeleteResult.DELETED, service.deleteCache())
            assertFalse(Files.exists(headSkinsDir))
        }
    }

    @Test
    fun `オフラインでは外部通信せずフォールバックを返す`() {
        val httpCalls = AtomicInteger(0)
        val url = "https://textures.minecraft.net/texture/99aabbccddeeff00"
        val repo = HeadSkinCacheRepository(
            headSkinsDir = tempDir.resolve("icon-cache/head-skins"),
            offline = true,
            binaryHttpClient = {
                httpCalls.incrementAndGet()
                HeadSkinBinaryResponse(500, ByteArray(0))
            },
            imageLoader = { WritableImage(64, 64) }
        )

        createService(offline = true, headSkinRepo = repo, debounceMillis = 10L).use { service ->
            val item = headItem("head-offline", HeadSkinSource.TEXTURE, encodeTexture(url))
            val result = service.resolveItem(item)
            assertIs<ItemIconResolution.Placeholder>(result)
            Thread.sleep(60)
            assertEquals(0, httpCalls.get())
        }
    }
}
