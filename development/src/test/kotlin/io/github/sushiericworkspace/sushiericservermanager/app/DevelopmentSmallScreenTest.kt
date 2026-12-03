package io.github.sushiericworkspace.sushiericservermanager.app

import javafx.application.Platform
import javafx.fxml.FXMLLoader
import javafx.scene.Parent
import javafx.scene.Scene
import javafx.scene.control.*
import javafx.stage.Window
import java.util.concurrent.CompletableFuture
import io.github.sushiericworkspace.sushiericservermanager.communication.managed.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import javafx.stage.Stage
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

@EnabledOnOs(OS.WINDOWS, OS.MAC)
class DevelopmentSmallScreenTest {
    @Test fun `管理入口の選択操作へ縮小後もスクロールで到達する`() {
        val stage = onFx {
            val root = FXMLLoader(javaClass.getResource("/fxml/development/mode-select.fxml")).load<Parent>()
            Stage().apply {
                title = "development 小画面 #293"
                scene = Scene(root, 600.0, 400.0).apply {
                    stylesheets.add(javaClass.getResource("/css/startup/mode-select.css")!!.toExternalForm())
                }
                width = 600.0
                height = 400.0
                WindowSizing.install(this)
                show()
            }
        }
        try {
            Thread.sleep(250)
            onFx {
                println("#293 development stage=${stage.width}x${stage.height} scene=${stage.scene.width}x${stage.scene.height}")
                val root = stage.scene.root as ScrollPane
                root.applyCss(); root.layout()
                assertTrue(root.content.layoutBounds.height > root.viewportBounds.height)
                root.vvalue = 1.0
                root.layout()
                val managed = root.lookup("#managedButton") as Button
                val bounds = managed.localToScene(managed.boundsInLocal)
                assertTrue(bounds.minY >= 0 && bounds.maxY <= stage.scene.height)
                managed.requestFocus()
                assertTrue(stage.scene.focusOwner == managed)
                assertTrue(root.lookup("#onlineButton") != null && root.lookup("#offlineButton") != null)
            }
        } finally { onFx { stage.close() } }
    }

    @Test fun `停止中準備は明示記録を要求し確認取消と二重押下で追加取得しない`() =
        ManagedConnectionServiceTest.withFixture { profile, _ ->
            assumeTrue(System.getProperty("glass.platform") == "headless", "実画面を使わないHeadless実装だけで検証します")
            val fixture = ManagedConnectionServiceTest.ButtonFixture(profile).apply { generation = JsonPrimitive("saved-generation") }
            val field = ManagedConnectionDialog::class.java.getDeclaredField("service").apply { isAccessible = true }
            val previous = field.get(null)
            val owner = onFx {
                val application = Class.forName("com.sun.glass.ui.Application").getMethod("GetApplication").invoke(null)
                assertEquals("com.sun.glass.ui.headless.HeadlessApplication", application.javaClass.name)
                field.set(null, fixture.service)
                Stage().apply { scene = Scene(javafx.scene.layout.VBox(), 600.0, 400.0); show() }
            }
            val finished = CompletableFuture<ManagedConnectionDialog.Selection?>()
            Platform.runLater {
                try { finished.complete(ManagedConnectionDialog.show(owner)) }
                catch (error: Throwable) { finished.completeExceptionally(error) }
            }
            var dialog: Stage? = null
            try {
                waitFor {
                    dialog = Window.getWindows().filterIsInstance<Stage>().find { it.title == "開発環境" }
                    dialog?.scene?.lookup("#managed-instance")?.let { (it as ComboBox<*>).value != null } == true
                }
                val stage = dialog!!
                fun button(id: String) = stage.scene.lookup("#$id") as Button
                onFx {
                    (stage.scene.lookup("#managed-mode") as ComboBox<*>).selectionModel.select(ManagedMode.OFFLINE_PG.ordinal)
                    assertTrue(button("managed-prepare-stopped").isDisabled)
                    assertTrue((stage.scene.lookup("#managed-preparation-reason") as Label).text.isNotBlank())
                    stage.scene.root.lookupAll(".titled-pane").filterIsInstance<TitledPane>().forEach { it.isExpanded = true }
                    stage.scene.root.applyCss(); stage.scene.root.layout()
                    (stage.scene.lookup("#managed-preset-owner") as TextField).text = "test-owner"
                    (stage.scene.lookup("#managed-preset-artifact") as TextField).text = "a".repeat(64)
                    (stage.scene.lookup("#managed-preset-seed") as TextField).text = "7"
                    (stage.scene.lookup("#managed-preset-template") as TextField).text = "trial"
                    (stage.scene.lookup("#managed-preset-eula") as CheckBox).isSelected = true
                    button("managed-preset-save").fire()
                    (stage.scene.lookup("#managed-preparation-path") as TextField).text =
                        profile.file.parent.parent.resolve("restore-request.json").toString()
                    button("managed-preparation-record").fire()
                }
                waitFor { !button("managed-prepare-stopped").isDisabled }
                onFx {
                    Platform.runLater { confirmation(ButtonType.CANCEL) }
                    button("managed-prepare-stopped").fire()
                    assertTrue(fixture.mutations().isEmpty())
                    Platform.runLater { confirmation(ButtonType.OK) }
                    button("managed-prepare-stopped").fire()
                    assertTrue(button("managed-prepare-stopped").isDisabled)
                    button("managed-prepare-stopped").fire()
                }
                waitFor { (stage.scene.lookup("#managed-status") as Label).text.startsWith("準備が完了") && !button("managed-connect").isDisabled }
                onFx {
                    assertEquals(listOf("acquire", "reset"), fixture.mutations())
                    assertEquals("11111111-1111-4111-8111-111111111111",
                        fixture.commands.single { it.first == "reset" }.second["generationId"]?.jsonPrimitive?.content)
                    assertFalse(button("managed-connect").isDisabled)
                    assertFalse(button("managed-release").isDisabled)
                    Platform.runLater { confirmation(ButtonType.CANCEL) }
                    button("managed-release").fire()
                    assertEquals(listOf("acquire", "reset"), fixture.mutations())
                    stage.width = 600.0; stage.height = 400.0
                    val scroll = stage.scene.root as ScrollPane
                    scroll.applyCss(); scroll.layout(); scroll.vvalue = 1.0; scroll.layout()
                    button("managed-preparation-record").requestFocus()
                    assertEquals(button("managed-preparation-record"), stage.scene.focusOwner)
                }
            } finally {
                fixture.service.lease?.abort()
                onFx { dialog?.close(); owner.close(); field.set(null, previous) }
                finished.get(20, TimeUnit.SECONDS)
            }
        }

    @Test fun `NEW_GAMEの割当待ち案内と準備後の接続禁止は再表示しても維持する`() =
        ManagedConnectionServiceTest.withFixture { profile, _ ->
            assumeTrue(System.getProperty("glass.platform") == "headless")
            val fixture = ManagedConnectionServiceTest.ButtonFixture(profile)
            val selected = ManagedPreparation.load(profile, profile.file.parent.parent.resolve("new-request.json"), "persistent-01")
            val preset = ManagedServerPreset("test-owner", "a".repeat(64), 7, "")
            assertEquals(ManagedConnectionService.PreparationState.ALLOCATION_REQUIRED,
                fixture.service.prepareStopped("persistent-01", preset, selected))
            val field = ManagedConnectionDialog::class.java.getDeclaredField("service").apply { isAccessible = true }
            val previous = field.get(null)
            fun inspect(expected: String) {
                val owner = onFx {
                    val application = Class.forName("com.sun.glass.ui.Application").getMethod("GetApplication").invoke(null)
                    assertEquals("com.sun.glass.ui.headless.HeadlessApplication", application.javaClass.name)
                    field.set(null, fixture.service)
                    Stage().apply { scene = Scene(javafx.scene.layout.VBox(), 600.0, 400.0); show() }
                }
                val finished = CompletableFuture<ManagedConnectionDialog.Selection?>()
                Platform.runLater {
                    try { finished.complete(ManagedConnectionDialog.show(owner)) }
                    catch (error: Throwable) { finished.completeExceptionally(error) }
                }
                var dialog: Stage? = null
                try {
                    waitFor {
                        dialog = Window.getWindows().filterIsInstance<Stage>().find { it.title == "開発環境" }
                        dialog?.scene?.lookup("#managed-responsibility")?.let { (it as Label).text.contains(expected) } == true
                    }
                    onFx {
                        val stage = dialog!!
                        (stage.scene.lookup("#managed-mode") as ComboBox<*>).selectionModel.select(ManagedMode.OFFLINE_PG.ordinal)
                        assertTrue((stage.scene.lookup("#managed-connect") as Button).isDisabled)
                        assertTrue((stage.scene.lookup("#managed-responsibility") as Label).text.contains(expected))
                    }
                } finally {
                    onFx { dialog?.close(); owner.close(); field.set(null, previous) }
                    finished.get(20, TimeUnit.SECONDS)
                }
            }
            try {
                inspect("同じ貸出で正式PG割当")
                assertEquals(ManagedConnectionService.PreparationState.PREPARED,
                    fixture.service.prepareStopped("persistent-01", preset, selected))
                inspect("正式な保存済み世代")
                assertFalse(fixture.commands.any { it.first.startsWith("writer-") || it.first == "start" || it.first == "stop" })
            } finally { fixture.service.lease?.abort() }
        }

    private fun confirmation(type: ButtonType) {
        val pane = Window.getWindows().mapNotNull { it.scene?.root as? DialogPane }.single()
        (pane.lookupButton(type) as Button).fire()
    }

    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!onFx(condition)) {
            check(System.nanoTime() < end) { "画面の非同期処理が期限内に完了しませんでした。" }
            Thread.sleep(25)
        }
    }

    private fun <T> onFx(action: () -> T): T {
        val started = CountDownLatch(1)
        try { Platform.startup { Platform.setImplicitExit(false); started.countDown() } }
        catch (_: IllegalStateException) { started.countDown() }
        assertTrue(started.await(20, TimeUnit.SECONDS))
        val task = FutureTask(action)
        Platform.runLater(task)
        return task.get(30, TimeUnit.SECONDS)
    }
}
