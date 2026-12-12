package io.github.sushiericworkspace.sushiericservermanager.ui.component

import io.github.sushiericworkspace.sushiericservermanager.app.AppScreen
import io.github.sushiericworkspace.sushiericservermanager.config.AppSettingsManager
import io.github.sushiericworkspace.sushiericservermanager.config.AppTheme
import io.github.sushiericworkspace.sushiericservermanager.config.OS
import io.github.sushiericworkspace.sushiericservermanager.ui.theme.ThemeManager
import io.github.sushiericworkspace.sushiericservermanager.util.Utility
import javafx.application.Platform
import javafx.css.PseudoClass
import javafx.scene.Node
import javafx.scene.control.Button
import javafx.scene.control.ContentDisplay
import javafx.scene.control.Label
import javafx.scene.control.ProgressIndicator
import javafx.scene.layout.Region
import javafx.scene.layout.VBox
import javafx.scene.paint.Color
import javafx.scene.shape.Circle
import javafx.scene.text.Text
import javafx.stage.Stage
import org.kordamp.ikonli.javafx.FontIcon
import org.kordamp.ikonli.materialdesign2.MaterialDesignC
import org.kordamp.ikonli.materialdesign2.MaterialDesignP
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.*

class CommonComponentsTest {
    @Test
    fun `ボタンの種類と寸法が両テーマで塗りと文字色を切り替え図柄だけでも操作名を保つ`() {
        startFx()
        val primary = fx { Button("保存").apply { styleClass.addAll("btn", "btn-primary") } }
        val normal = fx { Button("再読み込み").apply { styleClass.add("btn") } }
        val ghost = fx { Button("詳細").apply { styleClass.addAll("btn", "btn-ghost") } }
        val danger = fx { Button("削除").apply { styleClass.addAll("btn", "btn-danger") } }
        val dangerSolid = fx { Button("完全に削除").apply { styleClass.addAll("btn-lg", "btn-danger-solid") } }
        val small = fx { Button("追加").apply { styleClass.add("btn-sm") } }
        val plain = fx { Button("通常") }
        val icon = fx { AppIcons.graphicOnly(Button("プレビュー"), MaterialDesignP.PLAY, AppIcons.TOOLBAR).apply { styleClass.add("btn") } }
        withStage(VBox(8.0, primary, normal, ghost, danger, dangerSolid, small, plain, icon)) { stage, theme ->
            val root = stage.scene.root
            assertEquals(28.0, primary.height)
            assertEquals(28.0, normal.height)
            assertEquals(38.0, dangerSolid.height)
            assertEquals(24.0, small.height)
            assertEquals(30.0, plain.height)
            assertEquals(token(theme, "#4c5bd4", "#5b69e6"), primary.background.fills.last().fill)
            assertEquals(Color.WHITE, primary.textFill)
            assertEquals(token(theme, "#c3373c", "#f07679"), dangerSolid.background.fills.last().fill)
            assertEquals(Color.WHITE, dangerSolid.textFill)
            assertEquals(token(theme, "#c3373c", "#f07679"), danger.textFill)
            assertEquals(Color.TRANSPARENT, ghost.background.fills.last().fill)
            assertEquals(token(theme, "#5a606b", "#a4a9b3"), ghost.textFill)
            ghost.pseudoClassStateChanged(PseudoClass.getPseudoClass("hover"), true)
            root.applyCss()
            assertEquals(token(theme, "#e8eaee", "#292b31"), ghost.background.fills.last().fill)
            ghost.pseudoClassStateChanged(PseudoClass.getPseudoClass("hover"), false)
            primary.requestFocus()
            root.applyCss()
            assertEquals(token(theme, "rgba(76,91,212,0.28)", "rgba(139,151,255,0.32)"), primary.background.fills.first().fill)
            assertEquals(token(theme, "#4c5bd4", "#5b69e6"), primary.background.fills.last().fill)
            assertEquals(Color.WHITE, (primary.lookup(".text") as Text).fill)

            assertEquals("プレビュー", icon.text)
            assertEquals(ContentDisplay.GRAPHIC_ONLY, icon.contentDisplay)
            assertEquals("プレビュー", icon.tooltip.text)
            assertEquals(16, (icon.graphic as FontIcon).iconSize)
            assertEquals(token(theme, "#1c1f24", "#e6e8ec"), (icon.graphic as FontIcon).iconColor)
            assertEquals(icon.height, icon.width)
        }
    }

    @Test
    fun `状態チップは種類ごとに色と形と文言を併せて示す`() {
        startFx()
        val chips = fx { DocumentStatus.entries.associateWith { StatusChip(it) } }
        withStage(VBox(4.0, *chips.values.toTypedArray())) { _, theme ->
            chips.values.forEach { assertEquals(22.0, it.height, it.text) }
            val unsaved = chips.getValue(DocumentStatus.UNSAVED)
            assertEquals("未保存の変更あり", unsaved.text)
            assertEquals(token(theme, "#fcf1e0", "#33270f"), unsaved.background.fills.last().fill)
            assertEquals(token(theme, "#9a5800", "#e0a440"), (unsaved.graphic as Circle).fill)
            assertEquals(token(theme, "#4c5bd4", "#8b97ff"), (chips.getValue(DocumentStatus.SAVED_LOCAL).graphic as Circle).fill)
            val inSync = chips.getValue(DocumentStatus.IN_SYNC).graphic as FontIcon
            assertEquals(MaterialDesignC.CHECK, inSync.iconCode)
            assertEquals(token(theme, "#1e7f4b", "#4bbf85"), inSync.iconColor)
            val neutral = chips.getValue(DocumentStatus.BASE_UNKNOWN)
            assertNull(neutral.graphic)
            assertEquals(token(theme, "#e8eaee", "#292b31"), neutral.background.fills.last().fill)
            assertEquals(token(theme, "#c3373c", "#f07679"), (chips.getValue(DocumentStatus.RESULT_UNKNOWN).graphic as FontIcon).iconColor)
            assertTrue(chips.getValue(DocumentStatus.CONFIRMING).graphic is ProgressIndicator)
            chips.values.forEach { assertFalse(it.isTextTruncated(), it.text) }
        }
    }

    @Test
    fun `通知帯は3本目以降をほかn件へ畳みトーストとキーキャップとカードが両テーマで表示される`() {
        startFx()
        val bars = fx {
            listOf(
                InfoBarView(InfoBarKind.WARNING, "接続 / 接続状態:", "サーバーは読取専用です。").apply { actions.add(Button("接続の詳細")) },
                InfoBarView(InfoBarKind.DANGER, "接続 / 接続状態:", "管理API: タイムアウトしました"),
                InfoBarView(InfoBarKind.INFO, "", "反映を確認中"),
                InfoBarView(InfoBarKind.INFO, "", "4本目"),
            )
        }
        val stack = fx { InfoBarStack().apply { setBars(bars) } }
        var closed = false
        val toast = fx { ToastView(ToastKind.SUCCESS, "items.sample_sword を保存しました", "このPCに保存済み", onClose = { closed = true }) }
        val keycap = fx { KeycapLabel("Ctrl+S") }
        val card = fx { CardView("詳細", "名前・説明文", Label("本文"), collapsible = true) }
        val plain = fx { CardView("条件", content = Label("本文")) }
        withStage(VBox(8.0, stack, toast, keycap, card, plain), width = 640.0, height = 520.0) { stage, theme ->
            assertEquals<List<Node>>(bars.take(2), stack.children)
            assertEquals(0, bars[0].overflowCount)
            assertEquals(2, bars[1].overflowCount)
            assertEquals(listOf("ほか 2 件"), bars[1].lookupAll(".info-bar-overflow").filter { it.isVisible }.map { (it as Label).text })
            assertTrue(bars[0].lookupAll(".info-bar-overflow").none { it.isVisible })
            assertEquals(token(theme, "#fcf1e0", "#33270f"), bars[0].background.fills.last().fill)
            assertEquals(token(theme, "#fcebec", "#3a1a1c"), bars[1].background.fills.last().fill)
            assertEquals(token(theme, "#9a5800", "#e0a440"), icons(bars[0]).first().iconColor)
            assertEquals(token(theme, "#c3373c", "#f07679"), icons(bars[1]).first().iconColor)
            assertTrue(bars[0].lookupAll(".button").any { (it as Button).text == "接続の詳細" })

            assertEquals(token(theme, "#ffffff", "#1b1c20"), toast.background.fills.last().fill)
            assertEquals(10.0, toast.background.fills.last().radii.topLeftHorizontalRadius)
            assertNotNull(toast.effect)
            assertEquals(token(theme, "#1e7f4b", "#4bbf85"), icons(toast).first().iconColor)
            val close = toast.lookupAll(".button").single() as Button
            assertEquals("閉じる", close.text)
            close.fire()
            assertTrue(closed)
            closed = false

            assertEquals(19.0, keycap.height)
            assertEquals(2.0, keycap.border.strokes.single().widths.bottom)
            assertEquals(4.0, keycap.border.strokes.single().radii.topLeftHorizontalRadius)
            assertEquals(11.0, keycap.font.size)

            for (c in listOf(card, plain)) {
                assertEquals(8.0, c.background.fills.last().radii.topLeftHorizontalRadius)
                assertEquals(token(theme, "#e4e6eb", "#2a2c32"), c.border.strokes.single().topStroke)
                assertNull(c.effect)
            }
            val body = card.lookup(".card-body")
            val toggle = card.lookup(".card-toggle") as Button
            assertEquals("詳細", toggle.text)
            assertTrue(body.isVisible)
            toggle.fire()
            stage.scene.root.applyCss(); stage.scene.root.layout()
            assertFalse(body.isVisible)
            assertFalse(body.isManaged)
            assertEquals(MaterialDesignC.CHEVRON_RIGHT, (toggle.graphic as FontIcon).iconCode)
            toggle.fire()
            assertTrue(body.isVisible)
            assertNull(plain.lookup(".card-toggle"))
        }
        fx { stack.setBars(bars.take(1)) }
        assertEquals(0, bars[1].overflowCount)
        assertEquals<List<Node>>(listOf(bars[0]), stack.children)
    }

    private fun icons(node: Node): List<FontIcon> = node.lookupAll(".ikonli-font-icon").filterIsInstance<FontIcon>()

    private fun withStage(content: Region, width: Double = 420.0, height: Double = 420.0, check: (Stage, AppTheme) -> Unit) {
        val previous = AppSettingsManager.load()
        val originalTheme = fx { ThemeManager.current }
        val stage = fx {
            Stage().apply {
                scene = Utility.createScene(AppScreen.WIDGETS_ONLY, width, height, customRoot = content)
                show()
            }
        }
        try {
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) fx {
                ThemeManager.select(theme)
                stage.scene.root.applyCss()
                stage.scene.root.layout()
                check(stage, theme)
            }
        } finally {
            fx { stage.close(); ThemeManager.select(originalTheme); AppSettingsManager.save(previous) }
        }
    }

    private fun token(theme: AppTheme, light: String, dark: String): Color = Color.web(if (theme == AppTheme.LIGHT) light else dark)

    private fun startFx() {
        val root = System.getProperty("sushieric.test.configRoot")
            ?: error("設定を変更するFX試験は隔離されたGradle testタスクから実行してください")
        assertTrue(Path.of(OS.dataConfigBase).toAbsolutePath().normalize().startsWith(Path.of(root).toAbsolutePath().normalize()), "設定保存先が隔離領域外です")
        val ready = CountDownLatch(1)
        try { Platform.startup { Platform.setImplicitExit(false); ready.countDown() } }
        catch (_: IllegalStateException) { Platform.runLater { Platform.setImplicitExit(false); ready.countDown() } }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
    }

    private fun <T> fx(action: () -> T): T {
        val task = FutureTask(action)
        Platform.runLater(task)
        return task.get(10, TimeUnit.SECONDS)
    }
}
