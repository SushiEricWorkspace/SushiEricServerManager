package io.github.sushiericworkspace.sushiericservermanager.ui.component

import io.github.sushiericworkspace.sushiericservermanager.app.AppScreen
import io.github.sushiericworkspace.sushiericservermanager.config.AppSettingsManager
import io.github.sushiericworkspace.sushiericservermanager.config.AppTheme
import io.github.sushiericworkspace.sushiericservermanager.config.OS
import io.github.sushiericworkspace.sushiericservermanager.ui.theme.ThemeManager
import io.github.sushiericworkspace.sushiericservermanager.util.Utility
import javafx.application.Platform
import javafx.scene.control.Label
import javafx.scene.control.Tooltip
import javafx.scene.image.Image
import javafx.scene.image.ImageView
import javafx.scene.image.WritableImage
import javafx.scene.layout.FlowPane
import javafx.scene.layout.Region
import javafx.scene.paint.Color
import javafx.stage.Stage
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ItemIconSlotViewTest {
    @Test
    fun `生成済みの画像は全寸法で整数倍に補間なしで描き同じキーと寸法で共有する`() {
        startFx()
        val expected = mapOf(
            IconSlotSize.ID_TAB to 16, IconSlotSize.TREE to 16, IconSlotSize.PREVIEW to 16,
            IconSlotSize.LIST_SMALL to 16, IconSlotSize.LIST to 16, IconSlotSize.WORKBENCH to 32,
            IconSlotSize.WORKBENCH_RESULT to 32, IconSlotSize.SUMMARY to 48,
        )
        val source = fx { checker(16) }
        val slots = fx { IconSlotSize.entries.associateWith { ItemIconSlotView(it, IconSlotState.Ready("items.sample_sword@1", source)) } }
        withStage(FlowPane(8.0, 8.0, *slots.values.toTypedArray())) { _, _ ->
            for ((size, slot) in slots) {
                assertEquals(size.frameSize.toDouble(), slot.width, size.name)
                assertEquals(size.frameSize.toDouble(), slot.height, size.name)
                val view = imageView(slot)
                assertFalse(view.isSmooth)
                val drawn = expected.getValue(size)
                assertEquals(drawn.toDouble(), view.image.width, size.name)
                assertEquals(drawn.toDouble(), view.layoutBounds.width, size.name)
                val factor = drawn / 16
                for (x in 0 until drawn) {
                    assertEquals(source.pixelReader.getArgb(x / factor, 0), view.image.pixelReader.getArgb(x, 0), "${size.name} x=$x")
                }
                assertFalse(shortId(slot).isVisible, size.name)
            }
            assertSame(imageView(slots.getValue(IconSlotSize.WORKBENCH)).image, imageView(ItemIconSlotView(IconSlotSize.WORKBENCH, IconSlotState.Ready("items.sample_sword@1", source))).image)
            assertSame(source, imageView(slots.getValue(IconSlotSize.ID_TAB)).image)
        }
        assertEquals(16 to 16, PixelImageCache.fittedSize(64, 64, 20))
        assertEquals(21 to 21, PixelImageCache.fittedSize(64, 64, 24))
        assertEquals(44 to 44, PixelImageCache.fittedSize(11, 11, 44))
    }

    @Test
    fun `未生成と失敗は48px以上か作業台スロットだけ短縮IDを重ね参照不明は破線枠とmissing記号を出す`() {
        startFx()
        val tree = fx { ItemIconSlotView(IconSlotSize.TREE, IconSlotState.Ungenerated("sample_sword_long")) }
        val summary = fx { ItemIconSlotView(IconSlotSize.SUMMARY, IconSlotState.Ungenerated("sample_sword_long")) }
        val workbench = fx { ItemIconSlotView(IconSlotSize.WORKBENCH, IconSlotState.Ungenerated("sample_sword_long", isWorkbenchSlot = true)) }
        val listAsSlot = fx { ItemIconSlotView(IconSlotSize.LIST, IconSlotState.Failed("iron_blade_x", isWorkbenchSlot = true)) }
        val failedSmall = fx { ItemIconSlotView(IconSlotSize.LIST_SMALL, IconSlotState.Failed("iron_blade_x", message = "素材がありません")) }
        val missing = fx { ItemIconSlotView(IconSlotSize.LIST, IconSlotState.Missing("参照不明: items.unknown")) }
        withStage(FlowPane(8.0, 8.0, tree, summary, workbench, listAsSlot, failedSmall, missing)) { _, theme ->
            assertFalse(shortId(tree).isVisible)
            for (slot in listOf(summary, workbench)) {
                assertTrue(shortId(slot).isVisible)
                assertEquals("sample_s", shortId(slot).text)
                assertFalse(shortId(slot).isTextTruncated)
            }
            assertEquals("iron_bla", shortId(listAsSlot).text)
            assertTrue(shortId(listAsSlot).isVisible)
            assertFalse(shortId(failedSmall).isVisible)

            val gray = imageView(tree).image
            for (x in 0 until gray.width.toInt()) for (y in 0 until gray.height.toInt()) {
                val c = gray.pixelReader.getColor(x, y)
                assertEquals(c.red, c.green, 0.01)
                assertEquals(c.green, c.blue, 0.01)
            }
            assertFalse(errorDot(tree).isVisible)
            for (slot in listOf(listAsSlot, failedSmall)) {
                assertTrue(errorDot(slot).isVisible)
                assertEquals(token(theme, "#c3373c", "#f07679"), errorDot(slot).background.fills.single().fill)
            }
            assertEquals("素材がありません", tooltip(failedSmall)?.text)
            assertEquals("画像を生成できませんでした", tooltip(listAsSlot)?.text)
            assertNull(tooltip(tree))

            assertEquals("参照不明: items.unknown", tooltip(missing)?.text)
            val stroke = missing.border.strokes.single()
            assertEquals(token(theme, "#c3373c", "#f07679"), stroke.topStroke)
            assertTrue(stroke.topStyle.dashArray.isNotEmpty())
            assertNotSame(gray, imageView(missing).image)
            assertFalse(shortId(missing).isVisible)

            summary.state = IconSlotState.Ready("items.sample_sword@1", checker(16))
            assertFalse(shortId(summary).isVisible)
            missing.state = IconSlotState.Generating
            assertFalse(missing.styleClass.contains("item-slot-missing"))
            assertNull(tooltip(missing))
            missing.state = IconSlotState.Missing("参照不明: items.unknown")
            summary.state = IconSlotState.Ungenerated("sample_sword_long")
        }
    }

    @Test
    fun `生成中の明暗は共有Timelineで動き表示中の枠がなくなると止まる`() {
        startFx()
        val first = fx { ItemIconSlotView(IconSlotSize.LIST) }
        val second = fx { ItemIconSlotView(IconSlotSize.WORKBENCH) }
        val ready = fx { ItemIconSlotView(IconSlotSize.LIST, IconSlotState.Ready("items.a@1", checker(16))) }
        val pane = fx { FlowPane(8.0, 8.0, first, second, ready) }
        val stage = fx { Stage().apply { scene = Utility.createScene(AppScreen.WIDGETS_ONLY, 300.0, 200.0, customRoot = pane) } }
        try {
            fx {
                assertEquals(0, ShimmerClock.subscriberCount)
                assertFalse(ShimmerClock.isRunning)
                stage.show()
                assertEquals(2, ShimmerClock.subscriberCount)
                assertTrue(ShimmerClock.isRunning)
                assertTrue(first.lookup(".item-slot-shimmer").isVisible)
                assertFalse(ready.lookup(".item-slot-shimmer").isVisible)
                assertFalse(imageView(first).isVisible)

                first.state = IconSlotState.Ungenerated(null)
                assertEquals(1, ShimmerClock.subscriberCount)
                assertTrue(ShimmerClock.isRunning)
                second.isVisible = false
                assertEquals(0, ShimmerClock.subscriberCount)
                assertFalse(ShimmerClock.isRunning)
                second.isVisible = true
                assertTrue(ShimmerClock.isRunning)
                pane.children.remove(second)
                assertFalse(ShimmerClock.isRunning)
                pane.children.add(second)
                first.state = IconSlotState.Generating
                assertEquals(2, ShimmerClock.subscriberCount)

                stage.scene.preferences.setReducedMotion(true)
                assertFalse(ShimmerClock.isRunning)
                assertFalse(first.lookup(".item-slot-shimmer-band").isVisible)
                assertTrue(first.lookup(".item-slot-shimmer").isVisible)
                stage.scene.preferences.setReducedMotion(false)
                assertTrue(ShimmerClock.isRunning)
                assertTrue(first.lookup(".item-slot-shimmer-band").isVisible)
            }
            val band = fx { first.lookup(".item-slot-shimmer-band") }
            val start = fx { band.translateX }
            Thread.sleep(300)
            assertNotEquals(start, fx { band.translateX })
            fx {
                stage.hide()
                assertEquals(0, ShimmerClock.subscriberCount)
                assertFalse(ShimmerClock.isRunning)
            }
        } finally {
            fx { stage.close() }
        }
    }

    private fun imageView(slot: ItemIconSlotView): ImageView = slot.children.filterIsInstance<ImageView>().single()
    private fun shortId(slot: ItemIconSlotView): Label = slot.lookup(".item-slot-short-id") as Label
    private fun errorDot(slot: ItemIconSlotView) = slot.lookup(".item-slot-error-dot") as Region
    private fun tooltip(slot: ItemIconSlotView): Tooltip? = slot.properties.values.filterIsInstance<Tooltip>().singleOrNull()

    /** 1pxごとに色が変わる、拡大の確認用の画像です。 */
    private fun checker(size: Int): Image = WritableImage(size, size).apply {
        for (y in 0 until size) for (x in 0 until size) {
            pixelWriter.setColor(x, y, if ((x + y) % 2 == 0) Color.rgb(200, 40, 40) else Color.rgb(20, 20, 160))
        }
    }

    private fun withStage(content: Region, check: (Stage, AppTheme) -> Unit) {
        val previous = AppSettingsManager.load()
        val originalTheme = fx { ThemeManager.current }
        val stage = fx {
            Stage().apply {
                scene = Utility.createScene(AppScreen.WIDGETS_ONLY, 480.0, 320.0, customRoot = content)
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
