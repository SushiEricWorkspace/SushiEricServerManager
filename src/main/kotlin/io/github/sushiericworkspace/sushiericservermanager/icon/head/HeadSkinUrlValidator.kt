package io.github.sushiericworkspace.sushiericservermanager.icon.head

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/**
 * `HeadSkinSource.TEXTURE` の Base64 文字列からスキン画像 URL を安全に抽出し、
 * SSRF 防止のため `textures.minecraft.net` 限定で検証・正規化する。
 */
object HeadSkinUrlValidator {
    /** 許可する唯一のスキン画像配信ホスト名。 */
    const val ALLOWED_HOST: String = "textures.minecraft.net"

    private const val MAX_BASE64_LENGTH: Int = 16 * 1024
    private const val MAX_URL_LENGTH: Int = 2048
    private val ALLOWED_SCHEMES = setOf("http", "https")
    private val ENCODED_TRAVERSAL_PATTERN = Regex("%2e|%2f|%5c|%00", RegexOption.IGNORE_CASE)
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Base64 エンコードされた Minecraft `textures` プロパティ値から `textures.SKIN.url` を抽出し、
     * 検証・HTTPS 正規化済みの URL 文字列を返す。不正な形式や許可外ホストは `null` を返す。
     */
    fun extractValidatedSkinUrl(base64Texture: String): String? {
        val compact = base64Texture.replace("\r", "").replace("\n", "").trim()
        if (compact.isEmpty() || compact.length > MAX_BASE64_LENGTH) return null

        val decodedBytes = runCatching { Base64.getDecoder().decode(compact) }.getOrNull() ?: return null
        val jsonText = decodedBytes.toString(Charsets.UTF_8)
        val root = runCatching { json.parseToJsonElement(jsonText) }.getOrNull() as? JsonObject ?: return null
        val textures = root["textures"] as? JsonObject ?: return null
        val skin = textures["SKIN"] as? JsonObject ?: return null
        val urlPrimitive = skin["url"] as? JsonPrimitive ?: return null
        if (!urlPrimitive.isString) return null
        val rawUrl = urlPrimitive.contentOrNull ?: return null
        return validateAndNormalizeUrl(rawUrl)
    }

    /**
     * スキン画像 URL を検証し、HTTPS へ正規化した URL 文字列を返す。
     *
     * 以下の条件をすべて満たさない URL は `null` を返す。
     * - スキームが `http` または `https`
     * - ユーザー情報および明示ポート番号を含まない
     * - ホスト名（小文字正規化後）が `textures.minecraft.net` と完全一致
     * - パスが `/` 始まりで、パストラバーサル（`..`・`\`・`%2e`・`%2f`・`%5c`・`%00`）を含まない
     */
    fun validateAndNormalizeUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null

        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.isAbsolute || uri.isOpaque) return null

        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme !in ALLOWED_SCHEMES) return null

        if (uri.rawUserInfo != null || uri.port != -1) return null

        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host != ALLOWED_HOST) return null

        val rawPath = uri.rawPath ?: return null
        if (!rawPath.startsWith("/") || rawPath.length <= 1) return null
        if (rawPath.contains('\\') || ENCODED_TRAVERSAL_PATTERN.containsMatchIn(rawPath)) return null

        val path = uri.path ?: return null
        if (path.contains('\\')) return null
        val segments = path.split('/')
        if (segments.any { it == "." || it == ".." }) return null

        return runCatching {
            URI("https", null, ALLOWED_HOST, -1, path, uri.query, null).toASCIIString()
        }.getOrNull()
    }

    /**
     * 文字列の SHA-256 ダイジェストを小文字 16 進文字列（64 文字）で返す。
     */
    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val v = byte.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
