package io.github.sushiericworkspace.sushiericservermanager.ui.theme

import io.github.sushiericworkspace.sushiericservermanager.app.AppScreen
import io.github.sushiericworkspace.sushiericservermanager.config.AppSettingsManager
import io.github.sushiericworkspace.sushiericservermanager.config.AppTheme
import io.github.sushiericworkspace.sushiericservermanager.config.OS
import io.github.sushiericworkspace.sushiericservermanager.util.Utility
import javafx.application.ColorScheme
import javafx.application.Platform
import javafx.collections.FXCollections
import javafx.collections.ListChangeListener
import javafx.css.PseudoClass
import javafx.scene.Scene
import javafx.scene.control.*
import javafx.scene.control.cell.CheckBoxTreeCell
import javafx.scene.control.skin.VirtualFlow
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent
import javafx.scene.input.ScrollEvent
import javafx.scene.layout.HeaderBar
import javafx.scene.layout.VBox
import javafx.scene.paint.Color
import javafx.scene.text.Font
import javafx.scene.text.Text
import javafx.stage.Stage
import javafx.stage.StageStyle
import io.github.sushiericworkspace.sushiericservermanager.app.ApplicationFlow
import javafx.stage.Window
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ThemeManagerTest {
    @Test
    fun `両テーマでhoverは面の色を変えフォーカスは強調色の枠と外側の輪で示す`() {
        startFx()
        val originalTheme = fx { ThemeManager.current }
        val previous = AppSettingsManager.load()
        val close = fx { Button("×").apply { styleClass.add("workspace-close-button") } }
        val danger = fx { Button("削除").apply { styleClass.add("btn-danger") } }
        val menu = fx { MenuButton("操作") }
        val toggle = fx { ToggleButton("切替") }
        val tabs = fx { TabPane(Tab("履歴", Label("内容"))).apply { tabClosingPolicy = TabPane.TabClosingPolicy.UNAVAILABLE } }
        val stage = fx {
            Stage().apply {
                scene = Utility.createScene(AppScreen.WIDGETS_ONLY, 420.0, 240.0,
                    customRoot = VBox(8.0, close, danger, menu, toggle, tabs))
                show()
            }
        }
        try {
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) fx {
                ThemeManager.select(theme)
                val root = stage.scene.root
                root.applyCss(); root.layout()
                val hover = PseudoClass.getPseudoClass("hover")
                val tab = tabs.lookup(".tab") as javafx.scene.layout.Region
                for (node in listOf(close, danger, menu, toggle, tab)) {
                    node.pseudoClassStateChanged(hover, true)
                    root.applyCss()
                    assertEquals(token(theme, "#e8eaee", "#292b31"), node.background.fills.last().fill, "${node.styleClass} / $theme")
                    node.pseudoClassStateChanged(hover, false)
                }
                root.applyCss()
                assertEquals(6.0, menu.background.fills.last().radii.topLeftHorizontalRadius)
                assertEquals(token(theme, "#d2d5dc", "#383b42"), menu.border.strokes.last().topStroke)
                close.requestFocus()
                root.applyCss()
                assertFocusRing(close, theme)
                assertEquals(28.0, close.width)
                assertEquals(18.0, close.font.size)
                assertEquals("×", (close.lookup(".text") as Text).text)
                for (button in listOf(danger, menu, toggle)) {
                    button.requestFocus()
                    root.applyCss()
                    assertFocusRing(button, theme)
                    assertFalse(button.isUnderline)
                }
                tabs.requestFocus()
                root.applyCss()
                assertTrue((tab.lookup(".tab-label") as Label).isUnderline)
                val indicator = tab.lookup(".focus-indicator") as javafx.scene.layout.Region
                assertTrue(indicator.border.strokes.all { stroke ->
                    listOf(stroke.topStroke, stroke.rightStroke, stroke.bottomStroke, stroke.leftStroke)
                        .all { it == Color.TRANSPARENT }
                })
                close.requestFocus()
                root.applyCss()
                assertFalse((tab.lookup(".tab-label") as Label).isUnderline)
            }
        } finally { fx { stage.close(); ThemeManager.select(originalTheme); AppSettingsManager.save(previous) } }
    }

    @Test
    fun `開いたSceneと確認DialogとTooltipが保存した配色へ即時追従する`() {
        startFx()
        val previous = AppSettingsManager.load()
        val originalTheme = fx { ThemeManager.current }
        val button = fx { Button("操作") }
        val label = fx { Label("配色") }
        val owner = fx { Stage().apply { scene = Utility.createScene(AppScreen.MODE_SELECT, customRoot = VBox(label, button)); show() } }
        val alert = fx { Alert(Alert.AlertType.CONFIRMATION, "確認本文").apply { initOwner(owner); show() } }
        val tooltip = fx { Tooltip("ホバー本文").apply { show(owner, owner.x + 10, owner.y + 100) } }
        try {
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
                fx {
                    assertTrue(ThemeManager.select(theme))
                    val text = token(theme, "#1c1f24", "#e6e8ec")
                    listOf(owner.scene, alert.dialogPane.scene, tooltip.scene).forEach { scene ->
                        scene.root.applyCss(); scene.root.layout()
                        assertTrue(scene.root.styleClass.contains("theme-${theme.name.lowercase()}"))
                        assertEquals(if (theme == AppTheme.LIGHT) ColorScheme.LIGHT else ColorScheme.DARK, scene.preferences.colorScheme)
                    }
                    assertEquals(text, label.textFill)
                    assertEquals(text, (alert.dialogPane.lookup(".content.label") as Label).textFill)
                    assertEquals(text, (tooltip.skin.node as Label).textFill)
                    assertEquals(if (theme == AppTheme.LIGHT) ColorScheme.LIGHT else ColorScheme.DARK, HeaderBar.getSystemColorScheme(owner))
                    button.pseudoClassStateChanged(PseudoClass.getPseudoClass("hover"), true)
                    owner.scene.root.applyCss()
                    assertEquals(token(theme, "#e8eaee", "#292b31"), button.background.fills.last().fill)
                    assertEquals(6.0, button.background.fills.last().radii.topLeftHorizontalRadius)
                    assertEquals(theme, AppSettingsManager.load().theme)
                }
            }
        } finally {
            fx { tooltip.hide(); alert.close(); owner.close(); ThemeManager.select(originalTheme); AppSettingsManager.save(previous) }
        }
    }

    @Test
    fun `Windowの監視は非表示で外れ再表示後も一度だけ反映する`() {
        startFx()
        val previous = AppSettingsManager.load()
        val originalTheme = fx { ThemeManager.current }
        val listeners = fx { ThemeManager::class.java.getDeclaredField("windowListeners").apply { isAccessible = true }.get(null) as Map<*, *> }
        val count = fx { listeners.size }
        val stage = fx { Stage().apply { scene = Utility.createScene(AppScreen.WIDGETS_ONLY, customRoot = VBox(Label("監視"))); show() } }
        try {
            fx {
                assertEquals(count + 1, listeners.size)
                repeat(3) {
                    stage.hide()
                    assertFalse(listeners.containsKey(stage))
                    assertEquals(count, listeners.size)
                    stage.show()
                    assertTrue(listeners.containsKey(stage))
                    assertEquals(count + 1, listeners.size)
                }
                val root = VBox(Label("Scene差替"))
                var notifications = 0
                root.styleClass.addListener(ListChangeListener { change ->
                    while (change.next()) notifications += change.addedSubList.count { it.startsWith("theme-") }
                })
                stage.scene = Scene(root)
                assertEquals(1, notifications)
                val theme = if (ThemeManager.current == AppTheme.DARK) AppTheme.LIGHT else AppTheme.DARK
                assertTrue(ThemeManager.select(theme))
                assertEquals(2, notifications)
                assertTrue(root.styleClass.contains("theme-${theme.name.lowercase()}"))
            }
        } finally { fx { stage.close(); assertEquals(count, listeners.size); ThemeManager.select(originalTheme); AppSettingsManager.save(previous) } }
    }

    @Test
    fun `非表示barの一万件一覧でwheelとキーと末尾選択を保ちセルを仮想化する`() {
        startFx()
        val list = fx { ListView(FXCollections.observableArrayList((0 until 10000).map { "行$it" })).apply { fixedCellSize = 24.0 } }
        val stage = fx { Stage().apply { scene = Utility.createScene(AppScreen.WIDGETS_ONLY, 360.0, 220.0, customRoot = list); show() } }
        try {
            fx {
                list.applyCss(); list.layout(); list.requestFocus()
                assertTrue(list.lookupAll(".scroll-bar").filterIsInstance<ScrollBar>().all { it.opacity == 0.0 })
                assertTrue(list.lookupAll(".list-cell").size < 100)
                list.lookup(".virtual-flow").fireEvent(ScrollEvent(ScrollEvent.SCROLL, 20.0, 40.0, 20.0, 40.0, false, false, false, false, false, false,
                    0.0, -120.0, 0.0, -120.0, ScrollEvent.HorizontalTextScrollUnits.NONE, 0.0, ScrollEvent.VerticalTextScrollUnits.LINES, -3.0, 0, null))
            }
            await { (list.lookup(".virtual-flow") as VirtualFlow<*>).firstVisibleCell?.index?.let { it > 0 } == true }
            fx { list.fireEvent(KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.END, false, false, false, false)) }
            await { list.selectionModel.selectedIndex == 9999 }
            await { (list.lookup(".virtual-flow") as VirtualFlow<*>).lastVisibleCell?.index == 9999 }
            fx { assertTrue(list.lookupAll(".list-cell").size < 100) }
        } finally { fx { stage.close() } }
    }

    @Test
    fun `表示外のエラー入力欄へのフォーカスでScrollPaneが表示位置を合わせる`() {
        startFx()
        val fields = fx { (0 until 60).map { TextField("入力$it") } }
        val pane = fx { ScrollPane(VBox(4.0, *fields.toTypedArray())).apply { isFitToWidth = true } }
        val stage = fx { Stage().apply { scene = Utility.createScene(AppScreen.WIDGETS_ONLY, 350.0, 220.0, customRoot = pane); show() } }
        try {
            fx { fields.last().requestFocus() }
            await {
                val viewport = pane.lookup(".viewport")
                val visible = viewport.localToScene(viewport.layoutBounds)
                val target = fields.last().localToScene(fields.last().layoutBounds)
                pane.vvalue > 0.0 && target.minY >= visible.minY - 1 && target.maxY <= visible.maxY + 1
            }
        } finally { fx { stage.close() } }
    }

    @Test
    fun `SceneのfocusOwnerだけでは未表示Windowのfocus枠を表示しない`() {
        startFx()
        val checkBox = fx { CheckBox("焦点の前提") }
        val stage = fx { Stage().apply {
            scene = Utility.createScene(AppScreen.MODE_SELECT, customRoot = VBox(checkBox))
        } }
        try {
            fx {
                checkBox.requestFocus()
                stage.scene.root.applyCss()
                assertSame(checkBox, stage.scene.focusOwner)
                assertFalse(stage.isFocused)
                assertFalse(checkBox.isFocused)
                val box = checkBox.lookup(".box") as javafx.scene.layout.Region
                assertEquals(1, box.background.fills.size)
                stage.show()
            }
            await(diagnostic = {
                "showing=${stage.isShowing} focused=${stage.isFocused} sceneOwner=${stage.scene.focusOwner?.javaClass?.simpleName} " +
                    "checkBoxFocused=${checkBox.isFocused} windows=${Window.getWindows().map { "${it.javaClass.simpleName}@${System.identityHashCode(it)} showing=${it.isShowing} focused=${it.isFocused}" }}"
            }) { stage.isFocused && checkBox.isFocused }
            fx {
                stage.scene.root.applyCss()
                assertFocusRing(checkBox.lookup(".box") as javafx.scene.layout.Region, ThemeManager.current)
            }
        } finally { fx { stage.close() } }
    }

    @Test
    fun `両テーマで未選択CheckBoxと確認ボタンのキーボードfocusを表示する`() {
        startFx()
        val previous = AppSettingsManager.load()
        val originalTheme = fx { ThemeManager.current }
        val checkBox = fx { CheckBox("対象を含める") }
        val alert = fx { Alert(Alert.AlertType.CONFIRMATION).apply {
            dialogPane.content = checkBox
            buttonTypes.setAll(ButtonType.OK)
            dialogPane.scene.let(ThemeManager::apply)
            show()
        } }
        try {
            val button = fx { alert.dialogPane.lookupButton(ButtonType.OK) as Button }
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
                fx { assertTrue(ThemeManager.select(theme)); checkBox.requestFocus() }
                await(diagnostic = {
                    val window = alert.dialogPane.scene.window
                    "showing=${window.isShowing} focused=${window.isFocused} sceneOwner=${alert.dialogPane.scene.focusOwner?.javaClass?.simpleName} " +
                        "checkBoxFocused=${checkBox.isFocused} windows=${Window.getWindows().map { "${it.javaClass.simpleName}@${System.identityHashCode(it)} showing=${it.isShowing} focused=${it.isFocused}" }}"
                }) { alert.dialogPane.scene.window.isFocused && checkBox.isFocused }
                fx {
                    val scene = alert.dialogPane.scene
                    scene.root.applyCss()
                    assertSame(checkBox, scene.focusOwner)
                    assertFalse(checkBox.isSelected)
                    assertFocusRing(checkBox.lookup(".box") as javafx.scene.layout.Region, theme)
                    checkBox.fireEvent(KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.TAB, false, false, false, false))
                }
                await { alert.dialogPane.scene.window.isFocused && button.isFocused }
                fx {
                    alert.dialogPane.scene.root.applyCss()
                    assertSame(button, alert.dialogPane.scene.focusOwner)
                    assertFalse(button.isUnderline)
                    assertFocusRing(button, theme)
                    assertEquals(token(theme, "#ffffff", "#1b1c20"), button.background.fills.last().fill)
                }
            }
        } finally { fx { alert.close(); ThemeManager.select(originalTheme); AppSettingsManager.save(previous) } }
    }

    @Test
    fun `両テーマで差分確認のCheckBoxTreeCell選択を表示する`() {
        startFx()
        val previous = AppSettingsManager.load()
        val originalTheme = fx { ThemeManager.current }
        val tree = fx { TreeView(CheckBoxTreeItem("root").apply {
            isExpanded = true
            children.addAll(CheckBoxTreeItem("変更項目1"), CheckBoxTreeItem("変更項目2"))
        }).apply {
            isShowRoot = false
            styleClass.add("diff-tree-view")
            cellFactory = CheckBoxTreeCell.forTreeView()
        } }
        val stage = fx { Stage().apply { scene = Utility.createScene(AppScreen.WIDGETS_ONLY, 360.0, 220.0, customRoot = tree); show() } }
        try {
            for (theme in listOf(AppTheme.LIGHT, AppTheme.DARK)) {
                fx {
                    assertTrue(ThemeManager.select(theme))
                    tree.selectionModel.select(1)
                    tree.focusModel.focus(1)
                    tree.applyCss(); tree.layout()
                    val selected = tree.lookupAll(".tree-cell").filterIsInstance<TreeCell<*>>().first { it.index == 1 }
                    assertTrue(selected.isSelected)
                    assertEquals(token(theme, "#eef0fd", "#252a4d"), selected.background.fills.last().fill)
                }
            }
        } finally { fx { stage.close(); ThemeManager.select(originalTheme); AppSettingsManager.save(previous) } }
    }

    @Test
    fun `起動準備のSceneは表示前から保存した配色で塗られる`() {
        startFx()
        val previous = AppSettingsManager.load()
        val originalTheme = fx { ThemeManager.current }
        try {
            for (theme in AppTheme.entries) fx {
                assertTrue(ThemeManager.select(theme))
                val stage = Stage()
                try {
                    ApplicationFlow.showPreparing(stage, "オフラインデータを確認しています...")
                    val expected = token(theme, "#f6f7f9", "#141518")
                    assertEquals(expected, stage.scene.fill)
                    assertEquals(expected, (stage.scene.root as javafx.scene.layout.Region).background.fills.last().fill)
                    stage.show()
                    assertEquals(StageStyle.EXTENDED, stage.style)
                    assertEquals(if (theme == AppTheme.LIGHT) ColorScheme.LIGHT else ColorScheme.DARK,
                        HeaderBar.getSystemColorScheme(stage))
                } finally { stage.close() }
            }
        } finally { fx { ThemeManager.select(originalTheme); AppSettingsManager.save(previous) } }
    }

    @Test
    fun `同梱書体と論理等幅書体を文字サイズの段階へ適用する`() {
        startFx()
        val body = fx { Label("本文") }
        val title = fx { Label("見出し").apply { styleClass.add("title-2") } }
        val code = fx { Label("items.sample_sword").apply { styleClass.add("mono") } }
        val stage = fx { Stage().apply { scene = Utility.createScene(AppScreen.WIDGETS_ONLY, customRoot = VBox(body, title, code)); show() } }
        try {
            fx {
                stage.scene.root.applyCss()
                assertEquals("Noto Sans JP", body.font.family)
                assertEquals(13.0, body.font.size)
                assertEquals("Noto Sans JP", title.font.family)
                assertEquals("Bold", title.font.style)
                assertEquals(20.0, title.font.size)
                assertEquals(Font.font("Monospaced", 13.0).family, code.font.family)
            }
        } finally { fx { stage.close() } }
    }

    private fun token(theme: AppTheme, light: String, dark: String): Color = Color.web(if (theme == AppTheme.LIGHT) light else dark)

    /** 強調色の枠と、外側へ3px広げた半透明の輪が描かれていることを確認します。 */
    private fun assertFocusRing(region: javafx.scene.layout.Region, theme: AppTheme) {
        val ring = region.background.fills.first()
        assertEquals(token(theme, "rgba(76,91,212,0.28)", "rgba(139,151,255,0.32)"), ring.fill, region.styleClass.toString())
        assertEquals(-3.0, ring.insets.top)
        assertEquals(token(theme, "#4c5bd4", "#8b97ff"), region.border.strokes.last().topStroke, region.styleClass.toString())
    }

    private fun await(diagnostic: (() -> String)? = null, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!fx(condition)) {
            val withinDeadline = System.nanoTime() < deadline
            val detail = if (withinDeadline || diagnostic == null) "" else {
                runCatching { fx(diagnostic) }.getOrElse { "diagnosticError=${it.javaClass.simpleName}" }
            }
            assertTrue(withinDeadline, "画面状態の待機超過" + if (detail.isEmpty()) "" else ": $detail")
            Thread.sleep(30)
        }
    }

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
