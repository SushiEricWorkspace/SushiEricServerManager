package io.github.sushiericworkspace.sushiericservermanager.ui.component

import javafx.geometry.Pos
import javafx.scene.control.Button
import javafx.scene.control.Label
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.VBox
import org.kordamp.ikonli.Ikon
import org.kordamp.ikonli.materialdesign2.MaterialDesignC
import org.kordamp.ikonli.materialdesign2.MaterialDesignI

/** トーストの種類です。 */
enum class ToastKind(internal val styleClass: String, internal val icon: Ikon) {
    SUCCESS("toast-success", MaterialDesignC.CHECK_CIRCLE_OUTLINE),
    INFO("toast-info", MaterialDesignI.INFORMATION_OUTLINE),
}

/**
 * 一時的な結果を示すトーストの見た目です。表示位置と表示時間は置く側で決めます。
 *
 * @param detail 見出しの下に出す補足。`null`なら出しません
 * @param onClose 閉じるボタンを押したときの処理。`null`なら閉じるボタンを出しません
 */
class ToastView(
    val kind: ToastKind,
    title: String,
    detail: String? = null,
    onClose: (() -> Unit)? = null,
) : HBox(10.0) {
    init {
        styleClass.addAll("toast", kind.styleClass)
        alignment = Pos.TOP_LEFT
        val texts = VBox(2.0, Label(title).apply { styleClass.add("toast-title"); isWrapText = true })
        detail?.let { texts.children.add(Label(it).apply { styleClass.add("toast-detail"); isWrapText = true }) }
        setHgrow(texts, Priority.ALWAYS)
        children.addAll(AppIcons.create(kind.icon, 18), texts)
        onClose?.let { close ->
            children.add(AppIcons.graphicOnly(Button("閉じる"), MaterialDesignC.CLOSE, 13).apply {
                styleClass.addAll("btn-ghost", "btn-sm")
                setOnAction { close() }
            })
        }
    }
}
