package io.github.sushiericworkspace.sushiericservermanager.ui.component

import javafx.scene.Node
import javafx.scene.control.Label
import javafx.scene.control.ProgressIndicator
import javafx.scene.shape.Circle
import org.kordamp.ikonli.materialdesign2.MaterialDesignA
import org.kordamp.ikonli.materialdesign2.MaterialDesignC

/**
 * 文書の保存・反映状態の種類です。
 *
 * 色だけに頼らないよう、種類ごとに点・図柄・進捗の形と既定の文言を持ちます。
 *
 * @property text 既定の文言
 */
enum class DocumentStatus(val text: String, internal val styleClass: String?) {
    /** 編集中で、未保存の変更があります。warningの点で示します。 */
    UNSAVED("未保存の変更あり", "chip-warning"),

    /** このPCに保存済みで、サーバーへは未反映です。accentの点で示します。 */
    SAVED_LOCAL("このPCに保存済み・サーバー未反映", "chip-accent"),

    /** サーバー基準と一致しています。successのチェックで示します。 */
    IN_SYNC("サーバー基準と一致", "chip-success"),

    /** 反映基準を取得していません。中立のチップで示します。 */
    BASE_UNKNOWN("反映基準 未取得", null),

    /** 反映の結果が分かりません。dangerの警告図柄で示します。 */
    RESULT_UNKNOWN("結果不明", "chip-danger"),

    /** 反映を確認しています。accentの進捗で示します。 */
    CONFIRMING("反映を確認中", "chip-accent"),
}

/**
 * [status]を形・色・文言で示すチップです。
 *
 * @param text 表示する文言。省略時は[DocumentStatus.text]
 */
class StatusChip(val status: DocumentStatus, text: String = status.text) : Label(text) {
    init {
        styleClass.add("chip")
        status.styleClass?.let(styleClass::add)
        graphic = marker()
    }

    private fun marker(): Node? = when (status) {
        DocumentStatus.UNSAVED, DocumentStatus.SAVED_LOCAL -> Circle(3.5).apply { styleClass.add("status-dot") }
        DocumentStatus.IN_SYNC -> AppIcons.create(MaterialDesignC.CHECK, AppIcons.CHIP)
        DocumentStatus.BASE_UNKNOWN -> null
        DocumentStatus.RESULT_UNKNOWN -> AppIcons.create(MaterialDesignA.ALERT, AppIcons.CHIP)
        DocumentStatus.CONFIRMING -> ProgressIndicator().apply { styleClass.add("chip-progress") }
    }
}
