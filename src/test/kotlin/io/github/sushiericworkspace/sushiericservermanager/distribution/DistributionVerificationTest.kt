package io.github.sushiericworkspace.sushiericservermanager.distribution

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertFailsWith

class DistributionVerificationTest {
    @TempDir
    lateinit var tempDir: Path

    private fun writeJar(relativePath: String, entries: Map<String, ByteArray>): File {
        val file = tempDir.resolve(relativePath).toFile()
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun writeFile(relativePath: String, content: String = "dummy"): File {
        val file = tempDir.resolve(relativePath).toFile()
        file.parentFile.mkdirs()
        file.writeText(content)
        return file
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun validMainJarEntries(): LinkedHashMap<String, ByteArray> {
        val previewBytes = "preview".toByteArray()
        val previewHash = sha256(previewBytes)
        val manifest = Properties().apply {
            setProperty("images/preview/item.png", previewHash)
        }
        val manifestBytes = java.io.ByteArrayOutputStream().apply {
            manifest.store(this, null)
        }.toByteArray()
        val entries = linkedMapOf(
            "preview-assets.properties" to manifestBytes,
            "images/preview/item.png" to previewBytes,
            "icon/app.ico" to resourceBytes("icon/app.ico"),
            "icon/app.icns" to resourceBytes("icon/app.icns")
        )
        DistributionVerification.requiredThirdPartyLicenses.forEach { licensePath ->
            entries[licensePath] = "license".toByteArray()
        }
        return entries
    }

    private fun resourceBytes(path: String): ByteArray =
        requireNotNull(DistributionVerificationTest::class.java.classLoader.getResourceAsStream(path)) {
            "テストリソースが見つかりません: $path"
        }.use { it.readBytes() }

    @Test
    fun `mciconメタデータとIkonliアイコンフォントを含む正常な配布物は通過する`() {
        val mainJar = writeJar("lib/app.jar", validMainJarEntries())
        val mciconJar = writeJar(
            "lib/mcicon-core-1.1.3.jar",
            mapOf(
                "adapters/releases.json" to "{}".toByteArray(),
                "META-INF/mcicon/runtime/inventories/mcicon-helper-1.1.3-windows-x86_64.json" to "{}".toByteArray()
            )
        )
        val ikonliJar = writeJar(
            "lib/ikonli-materialdesign2-pack-12.4.0.jar",
            mapOf(
                "META-INF/resources/materialdesign2/7.4.47/fonts/materialdesignicons-webfont.ttf" to "font".toByteArray()
            )
        )

        DistributionVerification.verifyDistributionFiles(listOf(mainJar, mciconJar, ikonliJar))
        DistributionVerification.verifyMainJarContents(mainJar)
    }

    @Test
    fun `禁止ファイル名や禁止パスを含む配布物は失敗する`() {
        val cleanJar = writeJar("lib/app.jar", mapOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".toByteArray()))
        val forbiddenPaths = listOf(
            "cache/client.jar",
            ".mcicon-cache/index.json",
            "runtime/mcicon-guest-1.1.1-windows-x86_64.zip",
            "runtime/mcicon-renderer-1.1.0-linux-amd64.zip",
            "runtime/mcicon-helper-1.1.3-windows-x86_64.zip",
            "runtime/mcicon-bootstrap-1.1.3.zip",
            "icons/manifest.json",
            "raw/manifest.json",
            "assets/minecraft/textures/item/stone.png"
        )
        forbiddenPaths.forEach { forbidden ->
            val badFile = writeFile(forbidden)
            assertFailsWith<IllegalStateException>("禁止パスが検出されるべき: $forbidden") {
                DistributionVerification.verifyDistributionFiles(listOf(cleanJar, badFile))
            }
        }
    }

    @Test
    fun `runtime依存JARに禁止エントリが含まれると失敗する`() {
        val forbiddenEntries = listOf(
            "assets/minecraft/textures/item/diamond.png",
            "net/minecraft/client/Minecraft.class",
            "com/mojang/blaze3d/systems/RenderSystem.class",
            "fonts/Minecraft-Regular.otf",
            "colorfont/sample.png"
        )
        forbiddenEntries.forEachIndexed { index, entry ->
            val badJar = writeJar("bad-$index/dep.jar", mapOf(entry to "bad".toByteArray()))
            assertFailsWith<IllegalStateException>("禁止JARエントリが検出されるべき: $entry") {
                DistributionVerification.verifyDistributionFiles(listOf(badJar))
            }
        }
    }

    @Test
    fun `製品JARに未登録pngやhash不一致素材やライセンス欠落があると失敗する`() {
        val unregisteredEntries = validMainJarEntries().apply {
            put("images/unregistered.png", "unregistered".toByteArray())
        }
        val unregisteredJar = writeJar("unregistered.jar", unregisteredEntries)
        assertFailsWith<IllegalStateException> {
            DistributionVerification.verifyMainJarContents(unregisteredJar)
        }

        val tamperedEntries = validMainJarEntries().apply {
            put("icon/app.ico", "tampered".toByteArray())
        }
        val tamperedJar = writeJar("tampered.jar", tamperedEntries)
        assertFailsWith<IllegalStateException> {
            DistributionVerification.verifyMainJarContents(tamperedJar)
        }

        val missingLicenseEntries = validMainJarEntries().apply {
            remove(DistributionVerification.requiredThirdPartyLicenses.first())
        }
        val missingLicenseJar = writeJar("missing-license.jar", missingLicenseEntries)
        assertFailsWith<IllegalStateException> {
            DistributionVerification.verifyMainJarContents(missingLicenseJar)
        }
    }
}
