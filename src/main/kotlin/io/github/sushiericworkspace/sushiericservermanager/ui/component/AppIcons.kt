package io.github.sushiericworkspace.sushiericservermanager.ui.component

import io.github.sushiericworkspace.sushiericservermanager.ui.AppTooltip
import javafx.scene.control.ContentDisplay
import javafx.scene.control.Labeled
import org.kordamp.ikonli.Ikon
import org.kordamp.ikonli.javafx.FontIcon

/**
 * Material Design Icons 2の図柄を、Workbench Calmの寸法で生成します。
 *
 * 図柄の色は`-fx-icon-color`をCSSで指定し、置かれた部品の文字色に合わせます。
 */
object AppIcons {
    /** 左端のレールの図柄の寸法。 */
    const val RAIL = 20

    /** ツールバー・見出しの図柄の寸法。 */
    const val TOOLBAR = 16

    /** 一覧の行の図柄の寸法。 */
    const val LIST = 14

    /** チップの図柄の寸法。 */
    const val CHIP = 12

    /** [icon]を[size]pxで表示する図柄を生成します。 */
    fun create(icon: Ikon, size: Int = TOOLBAR): FontIcon = FontIcon(icon).apply {
        // AtlantaFXの`.ikonli-font-icon`が`-fx-icon-size: 18px`を指定するため、インラインで寸法を固定する
        style = "-fx-icon-size: ${size}px;"
    }

    /**
     * [control]を図柄だけの表示にします。
     *
     * `text`は操作名として残し、読み上げと文字による部品の検索に使います。
     * 同じ操作名をツールチップに出します。
     *
     * @return 同じ[control]
     */
    fun <T : Labeled> graphicOnly(control: T, icon: Ikon, size: Int = TOOLBAR): T = control.apply {
        graphic = create(icon, size)
        contentDisplay = ContentDisplay.GRAPHIC_ONLY
        tooltip = AppTooltip.create(text)
        styleClass.add("icon-only")
    }
}
