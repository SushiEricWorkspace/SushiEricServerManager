package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.sushiericworkspace.sushiericservermanager.config.OS
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IconCachePathsTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `runtimeRoot とその配下・親ディレクトリ・大文字小文字違いは削除保護境界で拒否される`() {
        val cacheRoot = tempDir.resolve("manager-data/icon-cache")
        val runtimeRoot = tempDir.resolve("MCIconGenerator")
        val runtimeMarker = runtimeRoot.resolve("windows/distro/ext4.vhdx").also {
            it.parent.createDirectories()
            it.writeText("vhdx")
        }
        val paths = IconCachePaths(rootDir = cacheRoot, runtimeRoot = runtimeRoot)

        assertTrue(paths.isProtectedRuntimePath(runtimeRoot))
        assertTrue(paths.isProtectedRuntimePath(runtimeMarker))
        assertTrue(paths.isProtectedRuntimePath(tempDir))
        assertFalse(paths.isProtectedRuntimePath(paths.outputsDir))

        if (OS.isWindows || OS.isMac) {
            val differentCaseRuntime = tempDir.resolve("mcicongenerator")
            assertTrue(paths.isProtectedRuntimePath(differentCaseRuntime))
            assertFailsWith<IllegalArgumentException> { paths.deleteSafely(differentCaseRuntime) }
        }

        assertFailsWith<IllegalArgumentException> { paths.deleteSafely(runtimeRoot) }
        assertFailsWith<IllegalArgumentException> { paths.deleteSafely(runtimeMarker) }
        assertFailsWith<IllegalArgumentException> { paths.deleteSafely(tempDir) }
        assertFailsWith<IllegalArgumentException> { paths.deleteSafely(cacheRoot) }
        assertTrue(runtimeMarker.exists())
    }

    @Test
    fun `runtimeRoot がキャッシュ配下に誤指定されても保護境界により削除できない`() {
        val cacheRoot = tempDir.resolve("icon-cache")
        val nestedRuntime = cacheRoot.resolve("outputs/embedded-runtime")
        val marker = nestedRuntime.resolve("lease.json").also {
            it.parent.createDirectories()
            it.writeText("{}")
        }
        val paths = IconCachePaths(rootDir = cacheRoot, runtimeRoot = nestedRuntime)

        assertFailsWith<IllegalArgumentException> { paths.deleteSafely(paths.outputsDir) }
        assertFailsWith<IllegalArgumentException> { paths.deleteSafely(nestedRuntime) }
        assertTrue(marker.exists())
    }

    @Test
    fun `親ディレクトリがruntimeRootへのシンボリックリンクでも中身を削除しない`() {
        val cacheRoot = tempDir.resolve("icon-cache").also { it.createDirectories() }
        val runtimeRoot = tempDir.resolve("mcicon-runtime")
        val targetFile = runtimeRoot.resolve("windows/ext4.vhdx").also {
            it.parent.createDirectories()
            it.writeText("protected")
        }
        val paths = IconCachePaths(rootDir = cacheRoot, runtimeRoot = runtimeRoot)

        val linkOutputs = paths.outputsDir
        val linkCreated = runCatching {
            Files.createSymbolicLink(linkOutputs, runtimeRoot)
            true
        }.getOrDefault(false)

        if (linkCreated) {
            assertTrue(paths.isProtectedRuntimePath(linkOutputs.resolve("windows")))
            assertFailsWith<IllegalArgumentException> {
                paths.deleteSafely(linkOutputs.resolve("windows"))
            }
            assertTrue(targetFile.exists())
        }
    }

    @Test
    fun `不正な世代ID・バージョン指定・manifestパストラバーサルを拒否する`() {
        val cacheRoot = tempDir.resolve("icon-cache")
        val runtimeRoot = tempDir.resolve("mcicon-runtime")
        val paths = IconCachePaths(rootDir = cacheRoot, runtimeRoot = runtimeRoot)

        assertFailsWith<IllegalArgumentException> { paths.generationDir("") }
        assertFailsWith<IllegalArgumentException> { paths.generationDir("../escape") }
        assertFailsWith<IllegalArgumentException> { paths.generationDir("a/b") }

        val genDir = paths.generationDir("gen1")
        assertFailsWith<IllegalArgumentException> { paths.iconsDir(genDir, "../1.21.11") }
        assertFailsWith<IllegalArgumentException> { paths.iconsDir(genDir, "") }

        val iconsDir = paths.iconsDir(genDir, "1.21.11").also { it.createDirectories() }
        val outsideFile = cacheRoot.resolve("secret.png").also { it.writeText("secret") }
        val index = IconManifestIndex(
            minecraftVersion = "1.21.11",
            complete = true,
            settingsDigest = null,
            generationId = "gen1",
            iconsDir = iconsDir,
            succeededEntries = mapOf(
                "minecraft:escape" to ManifestIconEntry(
                    canonicalId = "minecraft:escape",
                    kind = "item",
                    relativePath = "../../../../../secret.png",
                    sha256 = "sha-escape"
                )
            ),
            failedEntries = emptyMap()
        )
        assertNull(index.resolvePngPath(index.findEntry("escape")!!))
        assertTrue(outsideFile.exists())

        val png = iconsDir.resolve("assets/minecraft/textures/item/stone.png")
        png.parent.createDirectories()
        Files.write(png, byteArrayOf(1, 2, 3))

        assertEquals(paths.outputsDir.resolve("gen-gen1"), genDir)
        paths.deleteSafely(genDir)
        assertFalse(genDir.exists())
    }
}
