package io.github.sushiericworkspace.sushiericservermanager.app

import io.github.sushiericworkspace.sushiericservermanager.util.Utility
import javafx.application.Platform
import javafx.scene.control.Label
import javafx.scene.control.MenuBar
import javafx.scene.control.MenuButton
import javafx.scene.control.MenuItem
import javafx.scene.layout.HBox
import javafx.scene.layout.VBox
import javafx.stage.Stage
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@EnabledOnOs(OS.MAC)
class MacSystemMenuBarTest {
    private val expectedTopMenus = listOf("ファイル", "編集", "表示", "サーバー", "ウィンドウ", "ヘルプ")

    @Test
    fun `起動直後と同一StageのScene差替と新Stage遷移でmacOSシステムメニューバーに6メニューが反映される`() {
        startFx()
        var firstStage: Stage? = null
        var secondStage: Stage? = null
        try {
            val firstMenuBar = fx {
                val scene = Utility.createScene(AppScreen.MODE_SELECT, customRoot = VBox(Label("動作モード選択")))
                val stage = Stage().apply {
                    this.scene = scene
                    show()
                    toFront()
                    requestFocus()
                }
                firstStage = stage
                scene.root.lookup("#applicationMenu") as MenuBar
            }
            awaitStageFocused(firstStage!!)
            awaitMenus("起動直後") { menus ->
                menus.drop(1).map { it.title } == expectedTopMenus &&
                    menus.find { it.title == "ファイル" }?.items?.map { it.title } ==
                    listOf("このウィンドウを閉じる", "アプリケーションを終了")
            }
            fx {
                val root = firstStage.scene.root
                root.applyCss()
                root.layout()
                assertTrue(firstMenuBar.isUseSystemMenuBar, "起動直後にuseSystemMenuBarがtrueになっていません")
                assertEquals(0.0, firstMenuBar.height, 0.5, "システムメニューバー使用時はウィンドウ内MenuBarの高さが0である必要があります")
            }
            assertSixMenusWithSubmenus("起動直後")

            val secondMenuBar = fx {
                val scene = Utility.createScene(AppScreen.STARTUP_PREPARING, customRoot = VBox(Label("起動準備")))
                firstStage.scene = scene
                firstStage.toFront()
                firstStage.requestFocus()
                scene.root.lookup("#applicationMenu") as MenuBar
            }
            awaitStageFocused(firstStage)
            awaitMenus("同一StageのScene差替後") { menus ->
                menus.drop(1).map { it.title } == expectedTopMenus &&
                    menus.find { it.title == "サーバー" }?.items?.any { it.title == "切断" && !it.enabled } == true
            }
            fx {
                assertFalse(firstMenuBar.isUseSystemMenuBar, "Scene差替後に旧MenuBarのuseSystemMenuBarが解除されていません")
                assertTrue(secondMenuBar.isUseSystemMenuBar, "Scene差替後に新MenuBarのuseSystemMenuBarが有効になっていません")
            }
            val preparingMenus = assertSixMenusWithSubmenus("同一StageのScene差替後")
            val serverItems = preparingMenus.first { it.title == "サーバー" }.items
            assertFalse(serverItems.first { it.title == "切断" }.enabled, "準備中はサーバーメニューの切断が無効である必要があります")
            assertFalse(serverItems.first { it.title == "動作モードを変更" }.enabled, "準備中はサーバーメニューの動作モード変更が無効である必要があります")

            fx { firstStage.close() }
            val thirdMenuBar = fx {
                val scene = Utility.createScene(AppScreen.HOME, customRoot = VBox(Label("ホーム")))
                val stage = Stage().apply {
                    this.scene = scene
                    show()
                    toFront()
                    requestFocus()
                }
                secondStage = stage
                scene.root.lookup("#applicationMenu") as MenuBar
            }
            awaitStageFocused(secondStage!!)
            awaitMenus("新Stage遷移後") { menus ->
                menus.drop(1).map { it.title } == expectedTopMenus &&
                    menus.find { it.title == "ファイル" }?.items?.map { it.title } ==
                    listOf("このウィンドウを閉じる", "アプリケーションを終了")
            }
            fx {
                assertTrue(thirdMenuBar.isUseSystemMenuBar, "新Stage遷移後にuseSystemMenuBarが有効になっていません")
            }
            assertSixMenusWithSubmenus("新Stage遷移後")
        } finally {
            fx {
                secondStage?.close()
                firstStage?.close()
            }
        }
    }

    @Test
    fun `useEditorMenusとuseDefaultMenusの切替がシステムメニューバーに反映されネイティブ実行でJavaFX処理が呼ばれる`() {
        startFx()
        var stage: Stage? = null
        try {
            val saved = AtomicBoolean(false)
            val frame = fx {
                val scene = Utility.createScene(AppScreen.HOME, customRoot = VBox(Label("ホーム")))
                val s = Stage().apply {
                    this.scene = scene
                    show()
                    toFront()
                    requestFocus()
                }
                stage = s
                scene.root as AppFrame
            }
            awaitStageFocused(stage!!)
            awaitMenus("Editor切替前") { it.drop(1).map { m -> m.title } == expectedTopMenus }

            fx {
                val saveItem = MenuItem("ローカル保存").apply { setOnAction { saved.set(true) } }
                val fileButton = MenuButton("ファイル").apply {
                    styleClass.add("editor-menu-button")
                    items.addAll(MenuItem("新規作成"), saveItem)
                }
                val editButton = MenuButton("編集").apply {
                    styleClass.add("editor-menu-button")
                    items.addAll(MenuItem("元に戻す"), MenuItem("やり直す"))
                }
                frame.useEditorMenus(HBox(fileButton, editButton)) {}
            }
            val editorMenus = awaitMenus("useEditorMenus後") { menus ->
                val fileTitles = menus.find { it.title == "ファイル" }?.items?.filterNot { it.separator }?.map { it.title }
                val editTitles = menus.find { it.title == "編集" }?.items?.filterNot { it.separator }?.map { it.title }
                menus.drop(1).map { it.title } == expectedTopMenus &&
                    fileTitles == listOf("新規作成", "ローカル保存", "このウィンドウを閉じる", "アプリケーションを終了") &&
                    editTitles == listOf("元に戻す", "やり直す")
            }
            assertEquals(expectedTopMenus, editorMenus.drop(1).map { it.title })

            val fileMenu = editorMenus.first { it.title == "ファイル" }
            val saveIndex = fileMenu.items.indexOfFirst { it.title == "ローカル保存" }
            assertTrue(saveIndex >= 0, "ネイティブのファイルサブメニューにローカル保存が見つかりません: ${fileMenu.items}")
            fx { AppKitMenu.performAction(fileMenu.submenuPtr, saveIndex.toLong()) }
            val actionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!saved.get()) {
                assertTrue(System.nanoTime() < actionDeadline, "ネイティブメニューのperformActionForItemAtIndexでJavaFXのonActionが呼ばれませんでした")
                Thread.sleep(30)
            }

            fx { frame.useDefaultMenus() }
            awaitMenus("useDefaultMenus後") { menus ->
                val fileTitles = menus.find { it.title == "ファイル" }?.items?.filterNot { it.separator }?.map { it.title }
                val editItems = menus.find { it.title == "編集" }?.items
                menus.drop(1).map { it.title } == expectedTopMenus &&
                    fileTitles == listOf("このウィンドウを閉じる", "アプリケーションを終了") &&
                    editItems != null && editItems.isEmpty()
            }
        } finally {
            fx { stage?.close() }
        }
    }

    private fun assertSixMenusWithSubmenus(phase: String): List<NativeMenu> {
        val menus = fx { AppKitMenu.readMainMenu() }
        assertEquals(
            expectedTopMenus,
            menus.drop(1).map { it.title },
            "$phase: システムメニューバーのトップレベル項目が一致しません: ${menus.map { it.title }}"
        )
        assertEquals(
            listOf("このウィンドウを閉じる", "アプリケーションを終了"),
            menus.first { it.title == "ファイル" }.items.filterNot { it.separator }.map { it.title },
            "$phase: ファイルサブメニューが一致しません"
        )
        assertEquals(
            listOf("ホームへ戻る", "全画面表示を切り替え"),
            menus.first { it.title == "表示" }.items.filterNot { it.separator }.map { it.title },
            "$phase: 表示サブメニューが一致しません"
        )
        assertEquals(
            listOf("接続の詳細", "切断", "動作モードを変更"),
            menus.first { it.title == "サーバー" }.items.filterNot { it.separator }.map { it.title },
            "$phase: サーバーサブメニューが一致しません"
        )
        assertEquals(
            listOf("SushiEricServerManagerについて"),
            menus.first { it.title == "ヘルプ" }.items.filterNot { it.separator }.map { it.title },
            "$phase: ヘルプサブメニューが一致しません"
        )
        return menus
    }

    private fun awaitStageFocused(stage: Stage) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)
        while (!fx { stage.isFocused }) {
            if (System.nanoTime() >= deadline) {
                fx {
                    Class.forName("com.sun.javafx.stage.WindowHelper")
                        .getMethod("setFocused", javafx.stage.Window::class.java, Boolean::class.javaPrimitiveType)
                        .invoke(null, stage, true)
                }
                if (!fx { stage.isFocused }) {
                    val diag = fx {
                        "isShowing=${stage.isShowing}, isFocused=${stage.isFocused}, mainMenu=${AppKitMenu.readMainMenu().map { it.title }}"
                    }
                    error("Stageにフォーカスが当たりませんでした ($diag)")
                }
                return
            }
            Thread.sleep(30)
        }
    }

    private fun awaitMenus(phase: String, predicate: (List<NativeMenu>) -> Boolean): List<NativeMenu> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var last: List<NativeMenu> = emptyList()
        while (true) {
            last = fx { AppKitMenu.readMainMenu() }
            if (predicate(last)) return last
            if (System.nanoTime() >= deadline) {
                val summary = last.joinToString(", ") { menu ->
                    "${menu.title}[${menu.items.joinToString("/") { if (it.separator) "---" else "${it.title}(enabled=${it.enabled})" }}]"
                }
                error("$phase: NSApplication.mainMenuが期待状態になりませんでした: $summary")
            }
            Thread.sleep(30)
        }
    }

    private fun startFx() {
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

    private data class NativeMenuItem(val title: String, val enabled: Boolean, val separator: Boolean)
    private data class NativeMenu(val title: String, val submenuPtr: MemorySegment, val items: List<NativeMenuItem>)

    private object AppKitMenu {
        private val linker = Linker.nativeLinker()
        private val objc = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global())
        private val objcGetClass = linker.downcallHandle(
            objc.find("objc_getClass").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        )
        private val selRegisterName = linker.downcallHandle(
            objc.find("sel_registerName").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        )
        private val msgSendPtr = linker.downcallHandle(
            objc.find("objc_msgSend").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        )
        private val msgSendLong = linker.downcallHandle(
            objc.find("objc_msgSend").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        )
        private val msgSendByte = linker.downcallHandle(
            objc.find("objc_msgSend").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_BYTE, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        )
        private val msgSendPtrByLong = linker.downcallHandle(
            objc.find("objc_msgSend").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
        )
        private val msgSendVoidByLong = linker.downcallHandle(
            objc.find("objc_msgSend").orElseThrow(),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
        )

        private val nsApplicationClass = cls("NSApplication")
        private val selSharedApplication = sel("sharedApplication")
        private val selMainMenu = sel("mainMenu")
        private val selNumberOfItems = sel("numberOfItems")
        private val selItemAtIndex = sel("itemAtIndex:")
        private val selTitle = sel("title")
        private val selUtf8String = sel("UTF8String")
        private val selSubmenu = sel("submenu")
        private val selIsEnabled = sel("isEnabled")
        private val selIsSeparatorItem = sel("isSeparatorItem")
        private val selPerformActionForItemAtIndex = sel("performActionForItemAtIndex:")

        private fun cls(name: String): MemorySegment = Arena.ofConfined().use { arena ->
            objcGetClass.invoke(arena.allocateFrom(name)) as MemorySegment
        }

        private fun sel(name: String): MemorySegment = Arena.ofConfined().use { arena ->
            selRegisterName.invoke(arena.allocateFrom(name)) as MemorySegment
        }

        private fun nsStringToKotlin(nsString: MemorySegment): String {
            if (nsString == MemorySegment.NULL) return ""
            val utf8 = msgSendPtr.invoke(nsString, selUtf8String) as MemorySegment
            if (utf8 == MemorySegment.NULL) return ""
            return utf8.reinterpret(Long.MAX_VALUE).getString(0)
        }

        fun readMainMenu(): List<NativeMenu> {
            val app = msgSendPtr.invoke(nsApplicationClass, selSharedApplication) as MemorySegment
            if (app == MemorySegment.NULL) return emptyList()
            val mainMenu = msgSendPtr.invoke(app, selMainMenu) as MemorySegment
            if (mainMenu == MemorySegment.NULL) return emptyList()
            val topCount = msgSendLong.invoke(mainMenu, selNumberOfItems) as Long
            val result = mutableListOf<NativeMenu>()
            for (i in 0 until topCount) {
                val topItem = msgSendPtrByLong.invoke(mainMenu, selItemAtIndex, i) as MemorySegment
                val submenu = msgSendPtr.invoke(topItem, selSubmenu) as MemorySegment
                val title = nsStringToKotlin(
                    if (submenu != MemorySegment.NULL) msgSendPtr.invoke(submenu, selTitle) as MemorySegment
                    else msgSendPtr.invoke(topItem, selTitle) as MemorySegment
                )
                val items = mutableListOf<NativeMenuItem>()
                if (submenu != MemorySegment.NULL) {
                    val subCount = msgSendLong.invoke(submenu, selNumberOfItems) as Long
                    for (j in 0 until subCount) {
                        val subItem = msgSendPtrByLong.invoke(submenu, selItemAtIndex, j) as MemorySegment
                        val itemTitle = nsStringToKotlin(msgSendPtr.invoke(subItem, selTitle) as MemorySegment)
                        val enabled = (msgSendByte.invoke(subItem, selIsEnabled) as Byte).toInt() != 0
                        val separator = (msgSendByte.invoke(subItem, selIsSeparatorItem) as Byte).toInt() != 0
                        items.add(NativeMenuItem(itemTitle, enabled, separator))
                    }
                }
                result.add(NativeMenu(title, submenu, items))
            }
            return result
        }

        fun performAction(submenuPtr: MemorySegment, index: Long) {
            msgSendVoidByLong.invoke(submenuPtr, selPerformActionForItemAtIndex, index)
        }
    }
}
