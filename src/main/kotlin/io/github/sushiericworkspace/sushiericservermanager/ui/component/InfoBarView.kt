package io.github.sushiericworkspace.sushiericservermanager.ui.component

import javafx.collections.ObservableList
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.control.Label
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.VBox
import org.kordamp.ikonli.Ikon
import org.kordamp.ikonli.materialdesign2.MaterialDesignA
import org.kordamp.ikonli.materialdesign2.MaterialDesignC
import org.kordamp.ikonli.materialdesign2.MaterialDesignI

/** 通知帯の種類です。種類ごとに淡色の背景と図柄を持ちます。 */
enum class InfoBarKind(internal val styleClass: String, internal val icon: Ikon) {
    WARNING("info-bar-warning", MaterialDesignA.ALERT_OUTLINE),
    DANGER("info-bar-danger", MaterialDesignC.CLOSE_CIRCLE_OUTLINE),
    INFO("info-bar-info", MaterialDesignI.INFORMATION_OUTLINE),
}

/**
 * 条件が続く間だけ出す、画面幅の通知帯です。
 *
 * 左から図柄、範囲（[scope]）、本文、「ほか n 件」、操作の順に並べます。
 *
 * @param scope 「接続 / 接続状態:」などの範囲。空文字なら出しません
 */
class InfoBarView(val kind: InfoBarKind, scope: String, message: String) : HBox(10.0) {
    private val scopeLabel = Label(scope).apply {
        styleClass.add("info-bar-scope")
        isVisible = scope.isNotEmpty()
        isManaged = scope.isNotEmpty()
    }
    private val messageLabel = Label(message).apply { styleClass.add("info-bar-message") }
    private val overflowLabel = Label().apply {
        styleClass.add("info-bar-overflow")
        isVisible = false
        isManaged = false
    }
    private val actionBox = HBox(6.0).apply { alignment = Pos.CENTER_RIGHT }

    /** 畳んだ残りの件数。1以上なら「ほか n 件」を出します。 */
    var overflowCount = 0
        set(value) {
            field = value
            overflowLabel.text = "ほか $value 件"
            overflowLabel.isVisible = value > 0
            overflowLabel.isManaged = value > 0
        }

    /** 右端に置く操作（ボタンなど）。 */
    val actions: ObservableList<Node> get() = actionBox.children

    init {
        styleClass.addAll("info-bar", kind.styleClass)
        alignment = Pos.CENTER_LEFT
        val text = HBox(4.0, scopeLabel, messageLabel).apply { alignment = Pos.CENTER_LEFT }
        setHgrow(text, Priority.ALWAYS)
        messageLabel.minWidth = 0.0
        children.addAll(AppIcons.create(kind.icon, AppIcons.TOOLBAR), text, overflowLabel, actionBox)
    }
}

/**
 * 通知帯を縦に積みます。[VISIBLE_LIMIT]本を超える分は最後の帯の「ほか n 件」に畳みます。
 */
class InfoBarStack : VBox() {
    init {
        styleClass.add("info-bar-stack")
    }

    /** 表示する通知帯を、上から並べる順に置き換えます。 */
    fun setBars(bars: List<InfoBarView>) {
        val shown = bars.take(VISIBLE_LIMIT)
        (children.filterIsInstance<InfoBarView>() + bars).forEach { it.overflowCount = 0 }
        shown.lastOrNull()?.overflowCount = bars.size - shown.size
        children.setAll(shown)
    }

    companion object {
        /** 畳まずに出す通知帯の本数。 */
        const val VISIBLE_LIMIT = 2
    }
}
