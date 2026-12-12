package io.github.sushiericworkspace.sushiericservermanager.ui.component

import javafx.scene.control.Label

/** キー操作（`Ctrl+S`など）を等幅のキーキャップで示すラベルです。 */
class KeycapLabel(keys: String) : Label(keys) {
    init {
        styleClass.add("kbd")
    }
}
