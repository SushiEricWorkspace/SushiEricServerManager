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
            val fixture = ManagedConnectionServiceTest.ButtonFixture(profile)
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
                    dialog = Window.getWindows().filterIsInstance<Stage>().find { it.title == "開発用サーバーに接続" }
                    dialog?.scene?.lookup("#managed-instance")?.let { (it as ComboBox<*>).value != null } == true
                }
                val stage = dialog!!
                fun button(id: String) = stage.scene.lookup("#$id") as Button
                onFx {
                    assertTrue(button("managed-begin").isDisabled)
                    val purposes = stage.scene.lookup("#managed-purpose") as ComboBox<*>
                    assertTrue(stage.scene.root.lookupAll(".label").filterIsInstance<Label>().any { it.labelFor === purposes })
                    assertTrue(stage.scene.root.lookupAll(".label").filterIsInstance<Label>().any { it.labelFor === stage.scene.lookup("#managed-environment") })
                    purposes.selectionModel.select(ManagedConnectionPurpose.LOOKUP.ordinal)
                    assertFalse(stage.scene.lookup("#managed-instance-input").isVisible)
                    assertFalse(stage.scene.lookup("#managed-preparation-input").isVisible)
                    assertFalse(button("managed-begin").isDisabled)
                    purposes.selectionModel.select(ManagedConnectionPurpose.OFFLINE.ordinal)
                    assertTrue(stage.scene.lookup("#managed-instance-input").isVisible)
                    assertTrue((stage.scene.lookup("#managed-begin-reason") as Label).text.isNotBlank())
                    stage.scene.root.lookupAll(".titled-pane").filterIsInstance<TitledPane>().forEach { it.isExpanded = true }
                    stage.scene.root.applyCss(); stage.scene.root.layout()
                    (stage.scene.lookup("#managed-preset-owner") as TextField).text = "test-owner"
                    (stage.scene.lookup("#managed-preset-seed") as TextField).text = "7"
                    (stage.scene.lookup("#managed-preset-template") as TextField).text = "trial"
                    button("managed-preset-save").fire()
                    (stage.scene.lookup("#managed-preparation-path") as TextField).text =
                        profile.file.parent.parent.resolve("new-request.json").toString()
                    button("managed-preparation-record").fire()
                }
                waitFor { !button("managed-begin").isDisabled }
                onFx {
                    Platform.runLater { confirmation(ButtonType.CANCEL) }
                    button("managed-begin").fire()
                    assertTrue(fixture.mutations().isEmpty())
                    Platform.runLater { confirmation(ButtonType.OK) }
                    button("managed-begin").fire()
                    assertTrue(button("managed-begin").isDisabled)
                    button("managed-begin").fire()
                }
                waitFor { !button("managed-continue").isDisabled && button("managed-continue").isVisible }
                onFx {
                    assertEquals(listOf("acquire"), fixture.mutations())
                    assertTrue((stage.scene.lookup("#managed-purpose") as ComboBox<*>).isDisabled)
                    assertTrue(button("managed-preparation-record").isDisabled)
                    assertTrue((stage.scene.lookup("#managed-progress-percent") as Label).text.contains("2/4"))
                    button("managed-continue").fire()
                }
                waitFor { (stage.scene.lookup("#managed-status") as Label).text.startsWith("データの準備が完了") && !button("managed-release").isDisabled }
                val completion = onFx {
                    val message = (stage.scene.lookup("#managed-status") as Label).text
                    button("managed-refresh").fire()
                    message
                }
                waitFor { !button("managed-refresh").isDisabled }
                onFx {
                    assertEquals(completion, (stage.scene.lookup("#managed-status") as Label).text)
                    assertEquals(listOf("acquire", "prepare"), fixture.mutations())
                    assertEquals("11111111-1111-4111-8111-111111111111",
                        fixture.commands.single { it.first == "prepare" }.second["generationId"]?.jsonPrimitive?.content)
                    assertFalse(button("managed-release").isDisabled)
                    assertTrue((stage.scene.lookup("#managed-begin-reason") as Label).text.contains("初回"))
                    Platform.runLater { confirmation(ButtonType.CANCEL) }
                    button("managed-release").fire()
                    assertEquals(listOf("acquire", "prepare"), fixture.mutations())
                    stage.width = 600.0; stage.height = 400.0
                    val scroll = stage.scene.root as ScrollPane
                    scroll.applyCss(); scroll.layout(); scroll.vvalue = 1.0; scroll.layout()
                    button("managed-release").requestFocus()
                    assertEquals(button("managed-release"), stage.scene.focusOwner)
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
                        dialog = Window.getWindows().filterIsInstance<Stage>().find { it.title == "開発用サーバーに接続" }
                        dialog?.scene?.lookup("#managed-responsibility")?.let { (it as Label).text.contains(expected) } == true
                    }
                    onFx {
                        val stage = dialog!!
                        assertTrue((stage.scene.lookup("#managed-begin") as Button).isDisabled)
                        assertTrue((stage.scene.lookup("#managed-responsibility") as Label).text.contains(expected))
                        if (fixture.service.preparationState == ManagedConnectionService.PreparationState.PREPARED) {
                            stage.scene.root.lookupAll(".titled-pane").filterIsInstance<TitledPane>().forEach { it.isExpanded = true }
                            stage.scene.root.applyCss(); stage.scene.root.layout()
                            assertTrue((stage.scene.lookup("#managed-reset-file") as Button).isVisible)
                            assertFalse((stage.scene.lookup("#managed-reset-file") as Button).isDisabled)
                            assertTrue((stage.scene.lookup("#managed-reset") as Button).isDisabled)
                            assertFalse((stage.scene.lookup("#managed-preset-template") as TextField).isDisabled)
                        }
                    }
                } finally {
                    onFx { dialog?.close(); owner.close(); field.set(null, previous) }
                    finished.get(20, TimeUnit.SECONDS)
                }
            }
            try {
                inspect("運用担当者の作業を待っています")
                assertEquals(ManagedConnectionService.PreparationState.PREPARED,
                    fixture.service.prepareStopped("persistent-01", preset, selected))
                inspect("初回の起動と正常停止")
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
