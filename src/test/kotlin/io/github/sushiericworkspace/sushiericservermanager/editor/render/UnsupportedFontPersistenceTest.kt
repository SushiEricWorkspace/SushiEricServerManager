package io.github.sushiericworkspace.sushiericservermanager.editor.render

import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.mutable.MutableCustomComponentLoreSection
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.mutable.MutableItemBaseData
import io.github.sushiericworkspace.sushiericservermanager.app.AppMode
import io.github.sushiericworkspace.sushiericservermanager.app.StartupCoordinator
import io.github.sushiericworkspace.sushiericservermanager.app.StartupPreparationResult
import io.github.sushiericworkspace.sushiericservermanager.editor.main.item.PreviewCanvas
import io.github.sushiericworkspace.sushiericservermanager.editor.service.EditorDataService
import io.github.sushiericworkspace.sushiericservermanager.editor.service.EditorDocumentSource
import io.github.sushiericworkspace.sushiericservermanager.editor.service.LocalDocumentRecord
import io.github.sushiericworkspace.sushiericservermanager.editor.store.*
import io.github.sushiericworkspace.sushiericservermanager.editor.upload.*
import io.github.sushiericworkspace.sushiericservermanager.update.ReleaseSource
import io.github.sushiericworkspace.sushiericservermanager.update.UpdateChecker
import javafx.application.Platform
import javafx.scene.image.ImageView
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.minimessage.MiniMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Manager #337 項目2（通信断フォールバック）および項目4（未対応フォント・文字の保存不変）の自動受入テスト。 */
@EnabledOnOs(OS.WINDOWS, OS.MAC)
class UnsupportedFontPersistenceTest {
    @TempDir lateinit var root: File

    @Test
    fun `未対応フォント3種と未対応文字を持つItemがプレビュー表示とローカル保存と差分確認とアップロード前後でComponentとfontIDを変えない`() {
        startFx()
        val expectedFonts = listOf("minecraft:alt", "minecraft:illageralt", "custom:unknown_font")
        val source = Component.empty()
            .append(
                Component.text("銀河文字")
                    .font(Key.key("minecraft:alt"))
                    .decorate(TextDecoration.BOLD, TextDecoration.OBFUSCATED)
            )
            .append(
                Component.text("邪悪な村人")
                    .font(Key.key("minecraft:illageralt"))
                    .decorate(TextDecoration.ITALIC, TextDecoration.UNDERLINED)
            )
            .append(
                Component.text("独自書体\uD83D\uDE00")
                    .font(Key.key("custom:unknown_font"))
                    .decorate(TextDecoration.STRIKETHROUGH)
            )
        val expectedSerialized = MiniMessage.miniMessage().serialize(source)
        val expectedSha256 = sha256(expectedSerialized)

        fun assertComponentUnchanged(actual: Component) {
            val serialized = MiniMessage.miniMessage().serialize(actual)
            assertEquals(expectedSerialized, serialized)
            assertEquals(expectedSha256, sha256(serialized))
            assertEquals(expectedFonts, actual.children().map { it.font()?.asString() })
        }

        val item = MutableItemBaseData(id = "font.acceptance").apply {
            display.displayName = "未対応フォント検証アイテム"
            display.mutableLore.add(mutableListOf(MutableCustomComponentLoreSection(source)))
        }

        // 1. PreviewRenderer / PreviewCanvas 描画で未対応フォント3種と cmap 外文字 U+1F600 が警告表示されること
        val imageView = fx { ImageView() }
        fx { PreviewCanvas(item, imageView).refreshPreview() }
        val rendered = fx { PreviewRenderer().render(listOf(source), 1.0, 1.0) }
        assertTrue(rendered.image.width > 0 && rendered.image.height > 0)
        for (fontId in expectedFonts) {
            assertTrue(rendered.description.contains("未対応フォント: $fontId"), rendered.description)
            assertTrue(imageView.accessibleText.contains("未対応フォント: $fontId"), imageView.accessibleText)
        }
        assertTrue(rendered.description.contains("未対応文字: U+1F600"), rendered.description)
        assertTrue(imageView.accessibleText.contains("未対応文字: U+1F600"), imageView.accessibleText)
        assertComponentUnchanged(item.display.mutableLore.single().single().toComponent())

        // 2. ローカル保存 -> 3. 差分・レビュー生成 -> 4. サーバー送信 -> 5. サーバー再読込
        val remoteBacking = LocalEditorDataStore(root.resolve("remote"))
        val remote = object : EditorDataStore by remoteBacking {
            override val kind = EditorDataStoreKind.REMOTE
            override val documentSource = EditorDocumentSource.Server("font-test", "host/root")
        }
        val service = EditorDataService(remote, root.resolve("app"))
        try {
            assertIs<StoreResult.Success<*>>(service.localService.items.saveLocalDocument(item.id, item, emptyMap()))
            val localRecord = assertIs<StoreResult.Success<List<LocalDocumentRecord>>>(
                service.localService.items.localDocuments()
            ).value.single { it.key.id == item.id }
            val localDecoded = service.localService.items.decodeDocument(item.id, assertNotNull(localRecord.saved))
            assertComponentUnchanged(localDecoded.display.mutableLore.single().single().toComponent())

            val planner = SavedUploadPlanner(service.localService, service)
            val preview = assertIs<StoreResult.Success<SavedUploadPreview>>(
                planner.preview(listOf(SavedUploadSelection(localRecord.key, item.id)))
            ).value
            val candidate = preview.candidates.single()
            assertTrue(candidate.merge.conflicts.isEmpty())
            assertEquals(ItemPreviewContent.item(localDecoded), itemPreviewReviews("保存済み", localDecoded, emptyMap()).single().content)
            assertComponentUnchanged(localDecoded.display.mutableLore.single().single().toComponent())

            val operation = assertIs<StoreResult.Success<SavedUploadOperation>>(
                planner.build(preview, emptyMap(), true)
            ).value
            val executed = assertIs<StoreResult.Success<SavedUploadOperation>>(
                SavedUploadExecutor(service.localService, service).execute(operation)
            ).value
            assertTrue(executed.complete)

            val reloaded = assertIs<StoreResult.Success<MutableItemBaseData>>(
                remote.load(service.items.descriptor, item.id)
            ).value
            assertComponentUnchanged(reloaded.display.mutableLore.single().single().toComponent())
        } finally {
            service.closeIo()
        }
    }

    @Test
    fun `オンライン更新確認が通信失敗しても起動を継続し同梱素材だけでプレビューを描画できる`() {
        startFx()
        val checker = UpdateChecker(ReleaseSource { throw SocketTimeoutException("network unreachable") })
        val result = StartupCoordinator { checker.check() }.prepare(AppMode.ONLINE)
        val failure = assertIs<StartupPreparationResult.Failure>(result)
        assertIs<SocketTimeoutException>(failure.cause)

        PreviewResources.ensureVerified()
        val rendered = fx {
            PreviewRenderer().render(listOf(Component.text("オフライン同梱フォント確認")), 1.0, 1.0)
        }
        assertTrue(rendered.image.width > 0 && rendered.image.height > 0)
        assertTrue(rendered.description.contains("Manager標準書体"))
    }

    companion object {
        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private fun startFx() {
            val ready = CountDownLatch(1)
            try { Platform.startup { Platform.setImplicitExit(false); ready.countDown() } }
            catch (_: IllegalStateException) { Platform.runLater { Platform.setImplicitExit(false); ready.countDown() } }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
        }

        private fun <T> fx(action: () -> T): T {
            val task = FutureTask(action)
            Platform.runLater(task)
            return task.get(15, TimeUnit.SECONDS)
        }
    }
}
