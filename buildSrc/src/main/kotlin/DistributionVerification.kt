package io.github.sushiericworkspace.sushiericservermanager.distribution

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipFile

/** 配布ファイルおよび配布 JAR に対する非同梱・ホワイトリスト検査ロジック。 */
object DistributionVerification {
    val developmentMarkers = listOf(
        "io/github/sushiericworkspace/sushiericservermanager/communication/managed/",
        "io/github/sushiericworkspace/sushiericservermanager/editor/store/ManagedEditorDataStore",
        "io/github/sushiericworkspace/sushiericservermanager/app/ManagedConnectionDialog",
        "io/github/sushiericworkspace/sushiericservermanager/app/ManagedApplicationFlow",
        "io/github/sushiericworkspace/sushiericservermanager/app/Development",
        "fxml/development/",
        "managed/connection-bridge.py",
        "managed/ssh-bridge.py",
        "DevelopmentLauncher",
        "ManagedConnectionDialog",
        "ManagedEditorDataStore"
    )

    val forbiddenDistributionPathMarkers = listOf(
        "client.jar",
        ".mcicon-cache",
        "mcicon-guest-",
        "mcicon-renderer-",
        "mcicon-helper-",
        "mcicon-bootstrap-",
        "icons/manifest.json",
        "raw/manifest.json",
        "assets/minecraft/"
    )

    val forbiddenJarEntryMarkers = listOf(
        "assets/minecraft/",
        "net/minecraft/",
        "com/mojang/blaze3d/",
        "fonts/Minecraft-",
        "colorfont/"
    )

    val whitelistedAssetExtensions = setOf("png", "svg", "ico", "icns", "otf", "ttf")

    val approvedAppIconHashes = mapOf(
        "icon/app.ico" to "d4793c0b6f96f9e37be41ed45d697f3a5f12298331e2c0747849fdad506b8c5a",
        "icon/app.icns" to "816a283a318b079a5e60962a5fab06a2ea8b6a8a5abc0eb855ed39cf81c22c26"
    )

    val requiredThirdPartyLicenses = listOf(
        "licenses/third-party/atlantafx-LICENSE.txt",
        "licenses/third-party/mcicongenerator-LICENSE.txt",
        "licenses/third-party/ikonli-LICENSE.txt",
        "licenses/third-party/materialdesign2-LICENSE.txt"
    )

    /** 配布ファイル一覧、`.cfg`、および全配布 JAR エントリに禁止物が混入していないことを検査する。 */
    fun verifyDistributionFiles(files: Collection<File>) {
        val jars = files.filter { it.extension.equals("jar", ignoreCase = true) }
        check(jars.isNotEmpty()) { "検査対象にJARがありません。" }
        files.forEach { file ->
            check(!file.name.contains("Development", ignoreCase = true) && file.name != "development.jar") {
                "配布対象へ開発成果物が混入しています: $file"
            }
            val normalizedPath = file.invariantSeparatorsPath
            forbiddenDistributionPathMarkers.firstOrNull { normalizedPath.contains(it) }?.let { marker ->
                error("配布対象へ禁止ファイルが混入しています ($marker): $file")
            }
        }
        files.filter { it.extension.equals("cfg", ignoreCase = true) }.forEach { config ->
            check(!config.readText().contains("DevelopmentLauncher")) { "開発入口を含む設定です: $config" }
        }
        jars.forEach { file ->
            ZipFile(file).use { zip ->
                zip.entries().asSequence().forEach { entry ->
                    check(developmentMarkers.none { entry.name.contains(it) }) {
                        "配布JARへ開発機能が混入しています: $file!${entry.name}"
                    }
                    forbiddenJarEntryMarkers.firstOrNull { entry.name.contains(it) }?.let { marker ->
                        error("配布JARへMinecraft素材または禁止エントリが混入しています ($marker): $file!${entry.name}")
                    }
                    if (entry.name.endsWith(".class")) {
                        val body = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.ISO_8859_1) }
                        check(developmentMarkers.none { body.contains(it) }) {
                            "配布クラスに開発型への参照があります: $file!${entry.name}"
                        }
                    }
                }
            }
        }
    }

    /** 本体 JAR 内の禁止エントリ、画像・フォント SHA-256 ホワイトリスト、第三者ライセンス同梱を検査する。 */
    fun verifyMainJarContents(mainJar: File) {
        ZipFile(mainJar).use { jar ->
            val entries = jar.entries().asSequence().filterNot { it.isDirectory }.toList()
            entries.forEach { entry ->
                forbiddenJarEntryMarkers.firstOrNull { entry.name.contains(it) }?.let { marker ->
                    error("製品JARにMinecraft抽出素材または開発fixtureが含まれています ($marker): ${entry.name}")
                }
            }
            val manifest = Properties().apply {
                load(jar.getInputStream(jar.getEntry("preview-assets.properties")
                    ?: error("プレビュー素材一覧が製品JARにありません")))
            }
            val allowedAssets = mutableMapOf<String, String>()
            manifest.stringPropertyNames().forEach { path ->
                val expectedHash = manifest.getProperty(path)
                allowedAssets[path] = expectedHash
                val entry = jar.getEntry(path) ?: error("プレビュー素材が製品JARにありません: $path")
                val actualHash = jar.getInputStream(entry).use(::sha256Hex)
                check(actualHash == expectedHash) { "配布用プレビュー素材のhashが不一致です: $path" }
            }
            allowedAssets.putAll(approvedAppIconHashes)

            entries.forEach { entry ->
                val extension = entry.name.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
                if (extension in whitelistedAssetExtensions) {
                    val expectedHash = allowedAssets[entry.name]
                        ?: error("未登録の画像またはフォントが製品JARに含まれています: ${entry.name}")
                    val actualHash = jar.getInputStream(entry).use(::sha256Hex)
                    check(actualHash == expectedHash) {
                        "製品JARの画像またはフォントのhashが不一致です: ${entry.name}"
                    }
                }
            }

            requiredThirdPartyLicenses.forEach { licensePath ->
                check(jar.getEntry(licensePath) != null) {
                    "必須の第三者OSSライセンス通知が製品JARにありません: $licensePath"
                }
            }
        }
    }

    fun sha256Hex(stream: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
