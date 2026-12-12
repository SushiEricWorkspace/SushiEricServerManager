package io.github.sushiericworkspace.sushiericservermanager.icon.head

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HeadSkinUrlValidatorTest {

    private fun encodeTexture(url: String): String =
        Base64.getEncoder().encodeToString(
            """{"textures":{"SKIN":{"url":"$url"}}}""".toByteArray(Charsets.UTF_8)
        )

    @Test
    fun `textures_minecraft_netのhttpとhttpsをhttpsへ正規化する`() {
        val http = encodeTexture("http://textures.minecraft.net/texture/abcdef123456")
        assertEquals(
            "https://textures.minecraft.net/texture/abcdef123456",
            HeadSkinUrlValidator.extractValidatedSkinUrl(http)
        )

        val upper = encodeTexture("HTTPS://TEXTURES.MINECRAFT.NET/texture/ABCDEF")
        assertEquals(
            "https://textures.minecraft.net/texture/ABCDEF",
            HeadSkinUrlValidator.extractValidatedSkinUrl(upper)
        )
    }

    @Test
    fun `許可外ホストとローカルIPとポート指定とユーザー情報を拒否する`() {
        val rejectedUrls = listOf(
            "https://evil.example/texture/abc",
            "https://evil.textures.minecraft.net/texture/abc",
            "https://textures.minecraft.net.evil.com/texture/abc",
            "https://textures.minecraft.net:443/texture/abc",
            "https://textures.minecraft.net:8080/texture/abc",
            "https://user:pass@textures.minecraft.net/texture/abc",
            "https://127.0.0.1/texture/abc",
            "https://169.254.169.254/latest/meta-data",
            "https://[::1]/texture/abc",
            "https://localhost/texture/abc",
            "file:///etc/passwd",
            "ftp://textures.minecraft.net/texture/abc",
            "javascript:alert(1)",
            "https://textures.minecraft.net/texture/../../secret",
            "https://textures.minecraft.net/texture/%2e%2e/secret",
            "https://textures.minecraft.net/texture/abc%5cdef",
            "https://textures.minecraft.net/"
        )

        for (url in rejectedUrls) {
            assertNull(
                HeadSkinUrlValidator.validateAndNormalizeUrl(url),
                "拒否されるべきURLが許可されました: $url"
            )
            assertNull(
                HeadSkinUrlValidator.extractValidatedSkinUrl(encodeTexture(url)),
                "拒否されるべきテクスチャURLが許可されました: $url"
            )
        }
    }

    @Test
    fun `壊れたBase64や不正JSONやSKIN欠落を拒否する`() {
        assertNull(HeadSkinUrlValidator.extractValidatedSkinUrl(""))
        assertNull(HeadSkinUrlValidator.extractValidatedSkinUrl("%%%not-base64%%%"))

        val invalidJson = Base64.getEncoder().encodeToString("{not-json".toByteArray(Charsets.UTF_8))
        assertNull(HeadSkinUrlValidator.extractValidatedSkinUrl(invalidJson))

        val missingSkin = Base64.getEncoder().encodeToString("""{"textures":{}}""".toByteArray(Charsets.UTF_8))
        assertNull(HeadSkinUrlValidator.extractValidatedSkinUrl(missingSkin))

        val nonStringUrl = Base64.getEncoder().encodeToString(
            """{"textures":{"SKIN":{"url":123}}}""".toByteArray(Charsets.UTF_8)
        )
        assertNull(HeadSkinUrlValidator.extractValidatedSkinUrl(nonStringUrl))

        assertNotNull(HeadSkinUrlValidator.sha256Hex("https://textures.minecraft.net/texture/abc"))
        assertEquals(64, HeadSkinUrlValidator.sha256Hex("test").length)
    }
}
