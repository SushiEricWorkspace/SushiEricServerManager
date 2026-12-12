package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.rs0325.mcicon.ResourceId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * `manifest.json` 内の生成成功エントリ。
 *
 * @property canonicalId 正規化済みリソース ID（例: `minecraft:diamond_sword`）
 * @property kind エントリ種別（例: `item`, `block`）
 * @property relativePath `icons/` からの相対 PNG パス（例: `assets/minecraft/textures/item/diamond_sword.png`）
 * @property sha256 PNG ファイルの SHA-256 ハッシュ
 */
data class ManifestIconEntry(
    val canonicalId: String,
    val kind: String,
    val relativePath: String,
    val sha256: String
)

/**
 * `manifest.json` 内の失敗またはモデル欠損エントリ。
 *
 * @property canonicalId 正規化済みリソース ID
 * @property kind エントリ種別
 * @property status 状態文字列（例: `failed`）
 * @property code 失敗コード（存在する場合）
 * @property message 失敗詳細（存在する場合）
 */
data class ManifestFailedEntry(
    val canonicalId: String,
    val kind: String,
    val status: String,
    val code: String?,
    val message: String?
)

/**
 * `icons/manifest.json` を読み込み、`VanillaItemId` / `VanillaBlockId` 双方の PNG パスを
 * メモリ上で高速に解決する索引クラス。
 *
 * `item/<id>.png` と `block/<id>.png` のパス文字列を決め打ちせず、
 * `manifest.json` の `entries` に記録された相対 `path` を直接参照する。
 *
 * @property minecraftVersion マニフェストの Minecraft バージョン（例: `"1.21.11"`）
 * @property complete 全件生成が完了したマニフェストであれば `true`
 * @property settingsDigest 描画設定ダイジェスト（存在しない場合は `null`）
 * @property generationId 対応するキャッシュ世代 ID
 * @property iconsDir `manifest.json` が存在する `icons/` ディレクトリ
 * @property succeededEntries `status == "success"` の正規化 ID → エントリ索引
 * @property failedEntries 失敗・欠損エントリの正規化 ID → 失敗情報索引
 */
class IconManifestIndex(
    val minecraftVersion: String,
    val complete: Boolean,
    val settingsDigest: String?,
    val generationId: String,
    val iconsDir: Path,
    val succeededEntries: Map<String, ManifestIconEntry>,
    val failedEntries: Map<String, ManifestFailedEntry>
) {
    private val normalizedIconsDir: Path = iconsDir.toAbsolutePath().normalize()

    /**
     * 正規化済み ID（または `minecraft:` 省略形 ID）に対応する生成成功エントリを返す。
     */
    fun findEntry(id: String): ManifestIconEntry? {
        val canonical = canonicalize(id) ?: return null
        return succeededEntries[canonical]
    }

    /**
     * 正規化済み ID（または `minecraft:` 省略形 ID）に対応する失敗・欠損エントリを返す。
     */
    fun findFailure(id: String): ManifestFailedEntry? {
        val canonical = canonicalize(id) ?: return null
        return failedEntries[canonical]
    }

    /**
     * 成功エントリの相対パスを [iconsDir] 配下の安全な実在 PNG ファイルパスへ解決する。
     * ディレクトリ外へのトラバーサル、シンボリックリンク、存在しないファイルは `null` を返す。
     */
    fun resolvePngPath(entry: ManifestIconEntry): Path? {
        val resolved = runCatching {
            normalizedIconsDir.resolve(entry.relativePath).normalize()
        }.getOrNull() ?: return null
        if (!resolved.startsWith(normalizedIconsDir) || resolved == normalizedIconsDir) {
            return null
        }
        if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
            return null
        }
        val realRoot = runCatching { normalizedIconsDir.toRealPath() }.getOrNull() ?: return null
        val realResolved = runCatching { resolved.toRealPath() }.getOrNull() ?: return null
        if (!realResolved.startsWith(realRoot) || realResolved == realRoot) {
            return null
        }
        return realResolved
    }

    companion object {
        private val logger = LoggerFactory.getLogger(IconManifestIndex::class.java)
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * 生の ID 文字列を `minecraft:<path>` 形式へ正規化する。
         * 無効な形式または空白のみの場合は `null` を返す。
         */
        fun canonicalize(rawId: String): String? {
            val trimmed = rawId.trim()
            if (trimmed.isEmpty()) return null
            return runCatching { ResourceId.parse(trimmed).toString() }.getOrNull()
        }

        /**
         * `manifest.json` を読み込んで [IconManifestIndex] を構築する。
         * ファイル不在・JSON 破損・バージョン不一致の場合は `null` を返す。
         *
         * `mcicon-core:1.1.3` の `manifest-v1` 契約に従い、`status == "success"` のみを成功エントリとして受理する。
         */
        fun load(
            manifestFile: Path,
            generationId: String,
            expectedVersion: String? = null
        ): IconManifestIndex? {
            if (!Files.isRegularFile(manifestFile)) return null
            val root = runCatching {
                json.parseToJsonElement(Files.readString(manifestFile)).jsonObject
            }.onFailure { error ->
                logger.warn("manifest.json の読込に失敗しました: {}", manifestFile, error)
            }.getOrNull() ?: return null

            val version = root["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return null
            if (expectedVersion != null && version != expectedVersion) {
                return null
            }

            val complete = root["complete"]?.jsonPrimitive?.booleanOrNull ?: false
            val settingsDigest = root["settingsDigest"]?.jsonPrimitive?.contentOrNull
            val iconsDir = manifestFile.toAbsolutePath().normalize().parent ?: return null

            val succeeded = linkedMapOf<String, ManifestIconEntry>()
            val failed = linkedMapOf<String, ManifestFailedEntry>()

            val entriesArray = runCatching { root["entries"]?.jsonArray }.getOrNull()
            entriesArray?.forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                val rawId = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val canonicalId = canonicalize(rawId) ?: return@forEach
                val kind = obj["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty()

                if (status == "success") {
                    val relativePath = obj["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    val sha256 = obj["sha256"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    if (relativePath != null && sha256 != null) {
                        succeeded[canonicalId] = ManifestIconEntry(
                            canonicalId = canonicalId,
                            kind = kind,
                            relativePath = relativePath,
                            sha256 = sha256
                        )
                    } else {
                        failed[canonicalId] = ManifestFailedEntry(
                            canonicalId = canonicalId,
                            kind = kind,
                            status = status,
                            code = "INVALID_MANIFEST_ENTRY",
                            message = "manifest.json のパスまたはハッシュが欠落しています"
                        )
                    }
                } else {
                    failed[canonicalId] = ManifestFailedEntry(
                        canonicalId = canonicalId,
                        kind = kind,
                        status = status,
                        code = obj["code"]?.jsonPrimitive?.contentOrNull,
                        message = obj["message"]?.jsonPrimitive?.contentOrNull
                    )
                }
            }

            return IconManifestIndex(
                minecraftVersion = version,
                complete = complete,
                settingsDigest = settingsDigest,
                generationId = generationId,
                iconsDir = iconsDir,
                succeededEntries = succeeded,
                failedEntries = failed
            )
        }
    }
}
