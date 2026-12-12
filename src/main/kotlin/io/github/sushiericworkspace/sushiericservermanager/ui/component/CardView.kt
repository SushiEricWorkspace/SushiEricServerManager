package io.github.sushiericworkspace.sushiericservermanager.ui.component

import javafx.beans.property.SimpleBooleanProperty
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.control.Button
import javafx.scene.control.Label
import javafx.scene.layout.HBox
import javafx.scene.layout.Priority
import javafx.scene.layout.Region
import javafx.scene.layout.VBox
import org.kordamp.ikonli.materialdesign2.MaterialDesignC

/**
 * 見出しと本文を持つカードです。影を付けず、枠線と角丸8pxで区切ります。
 *
 * [collapsible]が`true`のときは見出しを押して本文を折りたためます。
 * 見出しはボタンなので、キーボードでも開閉できます。
 *
 * @param subtitle 見出しの右に出す補足。`null`なら出しません
 */
class CardView(
    title: String,
    subtitle: String? = null,
    content: Node,
    val collapsible: Boolean = false,
) : VBox() {
    /** 本文を開いているかどうか。見出しのボタンで切り替わります。 */
    val expandedProperty = SimpleBooleanProperty(true)

    private val body = VBox(10.0, content).apply { styleClass.add("card-body") }

    init {
        styleClass.add("card")
        val titleNode = if (collapsible) {
            Button(title).apply {
                styleClass.add("card-toggle")
                graphicProperty().bind(expandedProperty.map {
                    AppIcons.create(if (it) MaterialDesignC.CHEVRON_DOWN else MaterialDesignC.CHEVRON_RIGHT, AppIcons.LIST)
                })
                setOnAction { expandedProperty.set(!expandedProperty.get()) }
            }
        } else {
            Label(title).apply { styleClass.add("card-title") }
        }
        val header = HBox(8.0, titleNode).apply {
            styleClass.add("card-head")
            alignment = Pos.CENTER_LEFT
        }
        subtitle?.let {
            header.children.addAll(Region().apply { HBox.setHgrow(this, Priority.ALWAYS) },
                Label(it).apply { styleClass.add("card-subtitle") })
        }
        body.visibleProperty().bind(expandedProperty)
        body.managedProperty().bind(expandedProperty)
        children.addAll(header, body)
    }
}
