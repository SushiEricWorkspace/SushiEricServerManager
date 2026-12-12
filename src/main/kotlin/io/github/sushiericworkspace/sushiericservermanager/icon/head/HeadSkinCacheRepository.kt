package io.github.sushiericworkspace.sushiericservermanager.icon.head

import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.HeadSkinData
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.HeadSkinSource
import io.github.sushiericworkspace.sushiericservermanager.editor.main.item.HeadSkinTextureLookup
import io.github.sushiericworkspace.sushiericservermanager.editor.main.item.HeadSkinTextureLookupResult
import io.github.sushiericworkspace.sushiericservermanager.editor.main.item.MojangHeadSkinTextureLookup
import io.github.sushiericworkspace.sushiericservermanager.icon.ItemIconResolution
import javafx.scene.image.Image
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.util.Locale

/**
 * スキン PNG バイナリの HTTP 取得結果。
 */
data class HeadSkinBinaryResponse(
    val statusCode: Int,
    val bytes: ByteArray
)

/**
 * スキン PNG 取得用の HTTP GET 契約。テストではモックに差し替える。
 */
fun interface HeadSkinBinaryHttpClient {
    /**
     * 検証済みの HTTPS URL からバイト配列を取得する。
     */
    fun getBytes(url: String): HeadSkinBinaryResponse
}

/**
 * リダイレクトを追従せず、タイムアウト付きでスキン PNG を取得する既定 HTTP クライアント。
 */
class DefaultHeadSkinBinaryHttpClient(
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    private val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES
) : HeadSkinBinaryHttpClient {

    override fun getBytes(url: String): HeadSkinBinaryResponse {
        val validatedUrl = HeadSkinUrlValidator.validateAndNormalizeUrl(url)
            ?: throw IllegalArgumentException("許可されていないスキン画像 URL です: $url")

        val connection = URI(validatedUrl).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = timeoutMillis
        connection.readTimeout = timeoutMillis
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"

        return try {
            val statusCode = connection.responseCode
            if (statusCode !in 200..299) {
                return HeadSkinBinaryResponse(statusCode, ByteArray(0))
            }
            val bytes = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxResponseBytes) {
                        throw IOException("スキン PNG のサイズが上限（$maxResponseBytes バイト）を超えました")
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            HeadSkinBinaryResponse(statusCode, bytes)
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 5000
        const val DEFAULT_MAX_RESPONSE_BYTES = 1024 * 1024
    }
}

/**
 * プレイヤーヘッドのメモリ LRU キャッシュキー。
 */
data class HeadSkinRenderCacheKey(
    val format: String,
    val textureHash: String,
    val size: Int
)

/**
 * カスタムプレイヤーヘッド画像のプロファイル解決・生 PNG 保存・等角 3 面合成 PNG キャッシュを管理する。
 *
 * 保存先構成:
 * - `<headSkinsDir>/profiles/<source>-<keyHash>.json`（TTL: 24 時間）
 * - `<headSkinsDir>/raw/<textureHash>.png`
 * - `<headSkinsDir>/rendered-v1/<textureHash>-64.png`
 */
class HeadSkinCacheRepository internal constructor(
    private val headSkinsDir: Path,
    private val offline: Boolean,
    private val textureLookup: HeadSkinTextureLookup = MojangHeadSkinTextureLookup(),
    private val binaryHttpClient: HeadSkinBinaryHttpClient = DefaultHeadSkinBinaryHttpClient(),
    private val clock: Clock = Clock.systemUTC(),
    private val profileTtlMillis: Long = DEFAULT_PROFILE_TTL_MILLIS,
    private val size: Int = HeadSkinIconRenderer.DEFAULT_SIZE,
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val imageLoader: (Path) -> Image = { path -> Files.newInputStream(path).use { Image(it) } }
) {
    private val profilesDir: Path = headSkinsDir.resolve("profiles").normalize()
    private val rawDir: Path = headSkinsDir.resolve("raw").normalize()
    private val renderedDir: Path = headSkinsDir.resolve("rendered-v1").normalize()

    private val cacheLock = Any()
    private val memoryCache = LinkedHashMap<HeadSkinRenderCacheKey, Image>(64, 0.75f, true)

    /**
     * 外部通信を行わず、メモリまたはディスクキャッシュ済みの合成ヘッド画像を即座に返す。
     * 未キャッシュの場合は `null` を返す。
     */
    fun resolveCached(headSkin: HeadSkinData): ItemIconResolution.Ready? {
        val textureBase64 = resolveTextureFromCacheOnly(headSkin) ?: return null
        val normalizedUrl = HeadSkinUrlValidator.extractValidatedSkinUrl(textureBase64) ?: return null
        val textureHash = HeadSkinUrlValidator.sha256Hex(normalizedUrl)
        val cacheKey = HeadSkinRenderCacheKey(HeadSkinIconRenderer.FORMAT_ID, textureHash, size)

        synchronized(cacheLock) {
            memoryCache[cacheKey]?.let {
                return ItemIconResolution.Ready(
                    image = it,
                    revision = "head:$textureHash",
                    isFallbackSkin = false
                )
            }
        }

        val renderedFile = renderedFileFor(textureHash)
        if (!Files.isRegularFile(renderedFile)) return null

        val image = loadAndCacheRendered(cacheKey, renderedFile) ?: return null
        return ItemIconResolution.Ready(
            image = image,
            revision = "head:$textureHash",
            isFallbackSkin = false
        )
    }

    /**
     * キャッシュまたは外部取得（オンライン時のみ）によってヘッド画像を解決・合成・保存する。
     * バックグラウンドスレッドから呼び出すこと。
     *
     * @return 解決済みの画像結果。取得・検証・合成に失敗した場合やオフライン未キャッシュ時は `null`。
     */
    fun fetchAndRender(headSkin: HeadSkinData): ItemIconResolution.Ready? {
        val textureBase64 = resolveTexture(headSkin) ?: return null
        val normalizedUrl = HeadSkinUrlValidator.extractValidatedSkinUrl(textureBase64) ?: return null
        val textureHash = HeadSkinUrlValidator.sha256Hex(normalizedUrl)
        val cacheKey = HeadSkinRenderCacheKey(HeadSkinIconRenderer.FORMAT_ID, textureHash, size)

        synchronized(cacheLock) {
            memoryCache[cacheKey]?.let {
                return ItemIconResolution.Ready(
                    image = it,
                    revision = "head:$textureHash",
                    isFallbackSkin = false
                )
            }
        }

        val renderedFile = renderedFileFor(textureHash)
        if (Files.isRegularFile(renderedFile)) {
            loadAndCacheRendered(cacheKey, renderedFile)?.let {
                return ItemIconResolution.Ready(
                    image = it,
                    revision = "head:$textureHash",
                    isFallbackSkin = false
                )
            }
        }

        val renderedBytes = loadOrDownloadAndRender(textureHash, normalizedUrl) ?: return null

        runCatching { writeBytesAtomically(renderedFile, renderedBytes) }
            .onFailure { logger.warn("合成済みヘッド画像の保存に失敗しました: {}", renderedFile, it) }

        if (!Files.isRegularFile(renderedFile)) return null
        val image = loadAndCacheRendered(cacheKey, renderedFile) ?: return null
        return ItemIconResolution.Ready(
            image = image,
            revision = "head:$textureHash",
            isFallbackSkin = false
        )
    }

    /**
     * 取得の重複抑止・デバウンスに使用する正規化キーを返す。
     */
    fun canonicalRequestKey(headSkin: HeadSkinData): String? {
        val value = headSkin.value.trim()
        if (value.isEmpty()) return null
        return when (headSkin.source) {
            HeadSkinSource.TEXTURE -> {
                val url = HeadSkinUrlValidator.extractValidatedSkinUrl(value) ?: return null
                "texture:${HeadSkinUrlValidator.sha256Hex(url)}"
            }
            HeadSkinSource.PLAYER_UUID -> "uuid:${value.replace("-", "").lowercase(Locale.ROOT)}"
            HeadSkinSource.PLAYER_NAME -> "name:${value.lowercase(Locale.ROOT)}"
        }
    }

    /**
     * メモリ LRU キャッシュを破棄する。
     */
    fun clearMemoryCache() {
        synchronized(cacheLock) {
            memoryCache.clear()
        }
    }

    private fun resolveTextureFromCacheOnly(headSkin: HeadSkinData): String? {
        val value = headSkin.value.trim()
        if (value.isEmpty()) return null
        return when (headSkin.source) {
            HeadSkinSource.TEXTURE -> value
            HeadSkinSource.PLAYER_UUID, HeadSkinSource.PLAYER_NAME ->
                readProfileCache(headSkin.source, value)?.texture
        }
    }

    private fun resolveTexture(headSkin: HeadSkinData): String? {
        val value = headSkin.value.trim()
        if (value.isEmpty()) return null
        if (headSkin.source == HeadSkinSource.TEXTURE) return value

        val cached = readProfileCache(headSkin.source, value)
        val now = clock.millis()
        if (cached != null && now - cached.cachedAtEpochMillis < profileTtlMillis) {
            return cached.texture
        }

        if (offline) {
            return cached?.texture
        }

        return when (val result = textureLookup.lookup(headSkin.source, value)) {
            is HeadSkinTextureLookupResult.Success -> {
                writeProfileCache(headSkin.source, value, result.texture, now)
                result.texture
            }
            is HeadSkinTextureLookupResult.Failure -> {
                logger.debug("ヘッドスキンプロファイル取得に失敗しました: {} ({})", headSkin.source, result.message)
                cached?.texture
            }
        }
    }

    private fun loadOrDownloadAndRender(textureHash: String, normalizedUrl: String): ByteArray? {
        val rawFile = rawDir.resolve("$textureHash.png").normalize()
        if (Files.isRegularFile(rawFile)) {
            val existingRaw = runCatching { Files.readAllBytes(rawFile) }.getOrNull()?.takeIf { it.isNotEmpty() }
            if (existingRaw != null) {
                HeadSkinIconRenderer.renderPng(existingRaw, size)?.let { return it }
            }
        }

        if (offline) return null

        val response = runCatching { binaryHttpClient.getBytes(normalizedUrl) }
            .onFailure { logger.debug("スキン PNG 取得に失敗しました: {}", normalizedUrl, it) }
            .getOrNull()
            ?: return null

        if (response.statusCode !in 200..299 || response.bytes.isEmpty()) return null

        val renderedBytes = HeadSkinIconRenderer.renderPng(response.bytes, size) ?: return null

        runCatching { writeBytesAtomically(rawFile, response.bytes) }
            .onFailure { logger.warn("生スキン PNG の保存に失敗しました: {}", rawFile, it) }

        return renderedBytes
    }

    private fun loadAndCacheRendered(cacheKey: HeadSkinRenderCacheKey, renderedFile: Path): Image? {
        val image = runCatching { imageLoader(renderedFile) }
            .onFailure { logger.warn("合成済みヘッド画像の読込に失敗しました: {}", renderedFile, it) }
            .getOrNull()
            ?.takeIf { !it.isError }
            ?: return null

        synchronized(cacheLock) {
            memoryCache[cacheKey] = image
            while (memoryCache.size > maxCacheEntries) {
                val oldest = memoryCache.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
        return image
    }

    private fun renderedFileFor(textureHash: String): Path =
        renderedDir.resolve("$textureHash-$size.png").normalize()

    private fun profileFileFor(source: HeadSkinSource, value: String): Path {
        val normalized = when (source) {
            HeadSkinSource.PLAYER_UUID -> value.replace("-", "").lowercase(Locale.ROOT)
            HeadSkinSource.PLAYER_NAME -> value.lowercase(Locale.ROOT)
            HeadSkinSource.TEXTURE -> value
        }
        val keyHash = HeadSkinUrlValidator.sha256Hex("${source.name}:$normalized")
        return profilesDir.resolve("${source.name.lowercase(Locale.ROOT)}-$keyHash.json").normalize()
    }

    private fun readProfileCache(source: HeadSkinSource, value: String): ProfileCacheEntry? {
        val file = profileFileFor(source, value)
        if (!Files.isRegularFile(file)) return null
        return runCatching {
            json.decodeFromString<ProfileCacheEntry>(Files.readString(file, Charsets.UTF_8))
        }.onFailure { error ->
            logger.warn("ヘッドスキンプロファイルキャッシュの読込に失敗しました: {}", file, error)
        }.getOrNull()
    }

    private fun writeProfileCache(
        source: HeadSkinSource,
        value: String,
        texture: String,
        cachedAtEpochMillis: Long
    ) {
        val file = profileFileFor(source, value)
        val entry = ProfileCacheEntry(texture = texture, cachedAtEpochMillis = cachedAtEpochMillis)
        runCatching {
            writeBytesAtomically(file, json.encodeToString(entry).toByteArray(Charsets.UTF_8))
        }.onFailure { error ->
            logger.warn("ヘッドスキンプロファイルキャッシュの保存に失敗しました: {}", file, error)
        }
    }

    private fun writeBytesAtomically(target: Path, bytes: ByteArray) {
        val parent = target.parent ?: throw IOException("親ディレクトリを解決できません: $target")
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, target.fileName.toString(), ".tmp")
        try {
            Files.write(tmp, bytes)
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    @Serializable
    private data class ProfileCacheEntry(
        val texture: String,
        val cachedAtEpochMillis: Long
    )

    companion object {
        /** プロファイル解決キャッシュの有効期間（24 時間）。 */
        const val DEFAULT_PROFILE_TTL_MILLIS: Long = 24L * 60L * 60L * 1000L

        private const val DEFAULT_MAX_CACHE_ENTRIES: Int = 256
        private val logger = LoggerFactory.getLogger(HeadSkinCacheRepository::class.java)
        private val json = Json { ignoreUnknownKeys = true }
    }
}
