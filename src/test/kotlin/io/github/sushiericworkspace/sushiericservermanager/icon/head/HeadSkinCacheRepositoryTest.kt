package io.github.sushiericworkspace.sushiericservermanager.icon.head

import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.HeadSkinData
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.HeadSkinSource
import io.github.sushiericworkspace.sushiericservermanager.editor.main.item.HeadSkinTextureLookup
import io.github.sushiericworkspace.sushiericservermanager.editor.main.item.HeadSkinTextureLookupResult
import javafx.scene.image.Image
import javafx.scene.image.WritableImage
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeadSkinCacheRepositoryTest {

    @TempDir
    lateinit var tempDir: Path

    private fun sampleSkinPng(): ByteArray {
        val img = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 16) {
            for (x in 0 until 24) {
                img.setRGB(x, y, (0xFF shl 24) or (120 shl 16) or (180 shl 8) or 220)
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

    private fun dummyImageLoader(path: Path): Image {
        check(Files.isRegularFile(path))
        return WritableImage(64, 64)
    }

    @Test
    fun `TEXTURE指定で生PNGと合成PNGを保存し2回目以降は通信しない`() {
        val httpCalls = AtomicInteger(0)
        val url = "http://textures.minecraft.net/texture/0123456789abcdef"
        val normalizedUrl = "https://textures.minecraft.net/texture/0123456789abcdef"
        val expectedHash = HeadSkinUrlValidator.sha256Hex(normalizedUrl)
        val pngBytes = sampleSkinPng()

        val repo = HeadSkinCacheRepository(
            headSkinsDir = tempDir.resolve("head-skins"),
            offline = false,
            textureLookup = { _, _ -> HeadSkinTextureLookupResult.Failure("未使用") },
            binaryHttpClient = { requested ->
                httpCalls.incrementAndGet()
                assertEquals(normalizedUrl, requested)
                HeadSkinBinaryResponse(200, pngBytes)
            },
            imageLoader = ::dummyImageLoader
        )

        val headSkin = HeadSkinData(HeadSkinSource.TEXTURE, encodeTexture(url))
        assertNull(repo.resolveCached(headSkin))

        val first = repo.fetchAndRender(headSkin)
        assertNotNull(first)
        assertEquals("head:$expectedHash", first.revision)
        assertEquals(false, first.isFallbackSkin)
        assertEquals(1, httpCalls.get())
        assertTrue(Files.isRegularFile(tempDir.resolve("head-skins/raw/$expectedHash.png")))
        assertTrue(Files.isRegularFile(tempDir.resolve("head-skins/rendered-v1/$expectedHash-64.png")))

        // メモリキャッシュクリア後もディスクキャッシュから通信なしで返る
        repo.clearMemoryCache()
        val second = repo.resolveCached(headSkin)
        assertNotNull(second)
        assertEquals(first.revision, second.revision)
        assertEquals(1, httpCalls.get())
    }

    @Test
    fun `プロファイルTTLキャッシュと期限切れ後の再取得およびオフラインフォールバック`() {
        val lookupCalls = AtomicInteger(0)
        val httpCalls = AtomicInteger(0)
        val texture = encodeTexture("https://textures.minecraft.net/texture/fedcba9876543210")
        val pngBytes = sampleSkinPng()
        var now = Instant.parse("2026-12-12T00:00:00Z")
        val mutableClock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant(): Instant = now
        }

        val lookup = HeadSkinTextureLookup { source, value ->
            lookupCalls.incrementAndGet()
            assertEquals(HeadSkinSource.PLAYER_NAME, source)
            assertEquals("Steve", value)
            HeadSkinTextureLookupResult.Success(texture)
        }

        val headSkinsDir = tempDir.resolve("head-skins")
        val onlineRepo = HeadSkinCacheRepository(
            headSkinsDir = headSkinsDir,
            offline = false,
            textureLookup = lookup,
            binaryHttpClient = {
                httpCalls.incrementAndGet()
                HeadSkinBinaryResponse(200, pngBytes)
            },
            clock = mutableClock,
            imageLoader = ::dummyImageLoader
        )

        val nameHead = HeadSkinData(HeadSkinSource.PLAYER_NAME, "Steve")
        assertNotNull(onlineRepo.fetchAndRender(nameHead))
        assertEquals(1, lookupCalls.get())
        assertEquals(1, httpCalls.get())

        // TTL 内（1時間後）は再問い合わせしない
        now = now.plusSeconds(3600)
        assertNotNull(onlineRepo.fetchAndRender(nameHead))
        assertEquals(1, lookupCalls.get())

        // TTL 超過（25時間後）は再問い合わせする
        now = now.plusSeconds(24 * 3600)
        assertNotNull(onlineRepo.fetchAndRender(nameHead))
        assertEquals(2, lookupCalls.get())

        // オフライン時は期限切れキャッシュがあっても外部通信ゼロでキャッシュ画像を返す
        now = now.plusSeconds(48 * 3600)
        val offlineCalls = AtomicInteger(0)
        val offlineRepo = HeadSkinCacheRepository(
            headSkinsDir = headSkinsDir,
            offline = true,
            textureLookup = { _, _ ->
                offlineCalls.incrementAndGet()
                HeadSkinTextureLookupResult.Failure("呼ばれない")
            },
            binaryHttpClient = {
                offlineCalls.incrementAndGet()
                HeadSkinBinaryResponse(500, ByteArray(0))
            },
            clock = mutableClock,
            imageLoader = ::dummyImageLoader
        )

        assertNotNull(offlineRepo.fetchAndRender(nameHead))
        assertNull(offlineRepo.fetchAndRender(HeadSkinData(HeadSkinSource.PLAYER_NAME, "UnknownPlayer")))
        assertEquals(0, offlineCalls.get())
    }
}
