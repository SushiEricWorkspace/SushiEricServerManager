package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.rs0325.mcicon.ManagedOptions
import io.github.sushiericworkspace.sushiericservermanager.config.FilePath
import io.github.sushiericworkspace.sushiericservermanager.config.OS
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

/**
 * アイテムアイコンキャッシュの保存先と、管理ランタイム領域の削除保護境界を管理するクラス。
 *
 * `<dataDirectory>/icon-cache/` 配下に生成世代・有効世代記録・Minecraft 公式入力キャッシュを配置し、
 * [runtimeRoot]（専用 WSL2 ディストリビューションの登録先等を含む）は論理パスおよび実パスの双方で
 * 削除処理の対象外として厳格に保護する。
 *
 * @property rootDir Manager が管理するアイコンキャッシュのルートディレクトリ
 * @property runtimeRoot `MCIconGenerator` の管理ランタイムルート（削除禁止境界）
 */
class IconCachePaths(
    rootDir: Path = defaultRootDir(),
    runtimeRoot: Path = ManagedOptions.defaults().runtimeRoot()
) {
    val rootDir: Path = rootDir.toAbsolutePath().normalize()
    val runtimeRoot: Path = runtimeRoot.toAbsolutePath().normalize()

    /** 世代別生成出力ディレクトリ（`outputs/`）。 */
    val outputsDir: Path = this.rootDir.resolve("outputs").normalize()

    /** Minecraft 公式入力キャッシュディレクトリ（`mc-assets/`）。 */
    val mcAssetsDir: Path = this.rootDir.resolve("mc-assets").normalize()

    /** カスタムプレイヤーヘッド画像のキャッシュディレクトリ（`head-skins/`）。 */
    val headSkinsDir: Path = this.rootDir.resolve("head-skins").normalize()

    /** 現在有効な世代を記録するメタデータファイル（`active-generation.json`）。 */
    val activeGenerationFile: Path = this.rootDir.resolve("active-generation.json").normalize()

    /** 生成中または未完了の世代を記録するメタデータファイル（`staging-generation.json`）。 */
    val stagingGenerationFile: Path = this.rootDir.resolve("staging-generation.json").normalize()

    /**
     * 指定した世代 ID の出力ディレクトリを返す。
     *
     * @param generationId 英数字・ドット・ハイフン・アンダースコアから成る世代識別子
     * @throws IllegalArgumentException 世代 ID が空または不正文字を含む場合
     */
    fun generationDir(generationId: String): Path {
        require(SAFE_SEGMENT_PATTERN.matches(generationId) && generationId != "." && generationId != "..") {
            "不正な世代IDです: $generationId"
        }
        return outputsDir.resolve("gen-$generationId").normalize()
    }

    /**
     * 指定世代・Minecraft バージョンのアイコン出力ディレクトリ（`java/<version>/icons`）を返す。
     *
     * @param generationDir 世代出力ディレクトリ
     * @param minecraftVersion Minecraft バージョン文字列（パストラバーサル不可）
     * @throws IllegalArgumentException バージョン文字列が不正な場合
     */
    fun iconsDir(generationDir: Path, minecraftVersion: String): Path {
        require(SAFE_SEGMENT_PATTERN.matches(minecraftVersion) && minecraftVersion != "." && minecraftVersion != "..") {
            "不正なMinecraftバージョン指定です: $minecraftVersion"
        }
        return generationDir.resolve("java").resolve(minecraftVersion).resolve("icons").normalize()
    }

    /**
     * 指定世代・Minecraft バージョンの `manifest.json` パスを返す。
     */
    fun manifestFile(generationDir: Path, minecraftVersion: String): Path =
        iconsDir(generationDir, minecraftVersion).resolve("manifest.json").normalize()

    /**
     * 対象パスが [runtimeRoot] と重複または親子関係にあり、削除保護境界に抵触するかを返す。
     *
     * 論理パスに加えて、存在する最長祖先を `toRealPath()` で解決した実パスでも比較するため、
     * macOS APFS の大文字小文字違い・`/tmp`↔`/private/tmp`・Windows 8.3 短縮パス・
     * 親ディレクトリのシンボリックリンク経由のすり抜けを防止する。
     */
    fun isProtectedRuntimePath(target: Path): Boolean {
        val logicalTarget = target.toAbsolutePath().normalize()
        if (pathsOverlap(logicalTarget, runtimeRoot)) return true

        val realTarget = resolveCanonicalPath(logicalTarget)
        val realRuntime = resolveCanonicalPath(runtimeRoot)
        return pathsOverlap(realTarget, realRuntime)
    }

    /**
     * 対象パスが [rootDir] 配下の安全に削除可能なパスであり、[runtimeRoot] を侵害しないことを検証する。
     *
     * @throws IllegalArgumentException [rootDir] 外、祖先シンボリックリンク/ジャンクション経由、
     *   または [runtimeRoot] と重複するパスの場合
     */
    fun requireSafeDeletable(target: Path) {
        val normalized = target.toAbsolutePath().normalize()
        require(!isProtectedRuntimePath(normalized)) {
            "管理ランタイム領域（runtimeRoot）は削除できません: $normalized"
        }
        require(normalized != rootDir && isStrictChild(normalized, rootDir)) {
            "アイコンキャッシュ領域外のパスは削除できません: $normalized"
        }

        val realRoot = resolveCanonicalPath(rootDir)
        val realTarget = resolveCanonicalPath(normalized)
        require(!pathsOverlap(realTarget, resolveCanonicalPath(runtimeRoot))) {
            "管理ランタイム領域（runtimeRoot）の実パスは削除できません: $realTarget"
        }
        require(realTarget != realRoot && isStrictChild(realTarget, realRoot)) {
            "アイコンキャッシュ領域外の実パスは削除できません: $realTarget"
        }

        ensureNoReparseAncestor(normalized)
    }

    /**
     * 削除保護境界を検証した上でファイルまたはディレクトリツリーを安全に削除する。
     * シンボリックリンクおよび Windows NTFS ジャンクション等のリパースポイントは辿らず、
     * リンク自体のみを削除する。
     *
     * @param target 削除対象のパス
     * @throws IllegalArgumentException 保護境界に違反するパスの場合
     * @throws IOException ファイル削除に失敗した場合
     */
    fun deleteSafely(target: Path) {
        requireSafeDeletable(target)
        val normalized = target.toAbsolutePath().normalize()
        val rootAttrs = readNoFollowAttributes(normalized) ?: return

        if (isReparseOrLink(rootAttrs) || !rootAttrs.isDirectory) {
            Files.deleteIfExists(normalized)
            return
        }

        Files.walkFileTree(normalized, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                requireSafeDeletable(dir)
                if (isReparseOrLink(attrs)) {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                requireSafeDeletable(file)
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                requireSafeDeletable(dir)
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun ensureNoReparseAncestor(target: Path) {
        var current = target.parent
        while (current != null && current != rootDir && isStrictChild(current, rootDir)) {
            val attrs = readNoFollowAttributes(current)
            if (attrs != null && isReparseOrLink(attrs)) {
                throw IllegalArgumentException("リンク経由の親ディレクトリ配下は削除できません: $current")
            }
            current = current.parent
        }
    }

    private fun readNoFollowAttributes(path: Path): BasicFileAttributes? =
        runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()

    private fun isReparseOrLink(attrs: BasicFileAttributes): Boolean =
        attrs.isSymbolicLink || attrs.isOther

    private fun pathsOverlap(a: Path, b: Path): Boolean {
        if (a == b || a.startsWith(b) || b.startsWith(a)) return true
        if (CASE_INSENSITIVE_FS) {
            val aKey = caseNormalizedPath(a)
            val bKey = caseNormalizedPath(b)
            if (aKey == bKey || aKey.startsWith("$bKey/") || bKey.startsWith("$aKey/")) {
                return true
            }
        }
        return false
    }

    private fun isStrictChild(child: Path, parent: Path): Boolean {
        if (child != parent && child.startsWith(parent)) return true
        if (CASE_INSENSITIVE_FS) {
            val childKey = caseNormalizedPath(child)
            val parentKey = caseNormalizedPath(parent)
            return childKey != parentKey && childKey.startsWith("$parentKey/")
        }
        return false
    }

    private fun caseNormalizedPath(path: Path): String =
        path.toAbsolutePath().normalize().toString()
            .replace('\\', '/')
            .trimEnd('/')
            .lowercase(Locale.ROOT)

    companion object {
        private val SAFE_SEGMENT_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        private val CASE_INSENSITIVE_FS: Boolean = OS.isWindows || OS.isMac

        /** 既定のアイコンキャッシュルートディレクトリを返す。 */
        fun defaultRootDir(): Path =
            FilePath.dataDirectory().toPath().resolve("icon-cache").toAbsolutePath().normalize()

        /**
         * 存在する最長祖先まで遡って `toRealPath()` を解決し、未存在の末尾セグメントを再結合する。
         */
        internal fun resolveCanonicalPath(path: Path): Path {
            val normalized = path.toAbsolutePath().normalize()
            val tail = ArrayDeque<Path>()
            var current: Path? = normalized
            while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                current.fileName?.let { tail.addFirst(it) }
                current = current.parent
            }
            var resolved = if (current != null) {
                runCatching { current.toRealPath() }.getOrElse { current }
            } else {
                normalized
            }
            for (segment in tail) {
                resolved = resolved.resolve(segment).normalize()
            }
            return resolved
        }
    }
}
