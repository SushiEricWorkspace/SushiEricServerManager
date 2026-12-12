package io.github.sushiericworkspace.sushiericservermanager.icon

import javafx.scene.image.Image

/**
 * アイテム・ブロックアイコンが共通記号フォールバックになった理由。
 */
enum class PlaceholderReason {
    /** アイコンがまだ生成されていない。 */
    NOT_GENERATED,

    /** アイコンをバックグラウンドで生成している。 */
    GENERATING,

    /** オフライン起動かつローカルキャッシュが未生成である。 */
    OFFLINE_UNAVAILABLE,

    /** 端末の前提条件（WSL2・メモリ・Rosetta・空き容量等）を満たしていない。 */
    PREREQUISITE_NOT_MET,

    /** 直前の生成処理が失敗した。 */
    FAILED
}

/**
 * [ItemIconService] によるアイコン解決結果。
 */
sealed interface ItemIconResolution {
    /** 表示に使用する画像。 */
    val image: Image

    /** キャッシュキー整合に使用する画像リビジョン文字列。 */
    val revision: String

    /**
     * 生成済みバニラアイコンまたはカスタムスキン合成画像の解決結果。
     *
     * @property image 表示するアイコン画像
     * @property revision 画像のハッシュに基づくリビジョン文字列
     * @property isFallbackSkin カスタムスキン取得不能時にバニラ画像へフォールバックした場合に `true`
     */
    data class Ready(
        override val image: Image,
        override val revision: String,
        val isFallbackSkin: Boolean = false
    ) : ItemIconResolution

    /**
     * 未生成・生成中・オフライン未取得・前提不足時の安全なフォールバック結果。
     * [image] には同梱の共通アイテム記号（`PreviewResources.ITEM`）を返す。
     *
     * @property image 同梱の共通アイテム記号画像
     * @property reason 共通記号を返した理由
     * @property revision 同梱記号に基づくリビジョン文字列
     */
    data class Placeholder(
        override val image: Image,
        val reason: PlaceholderReason,
        override val revision: String
    ) : ItemIconResolution

    /**
     * 無効な ID・存在しない ID・モデル欠損・ファイル読込不能時の結果。
     * [image] には同梱の欠損記号（`PreviewResources.MISSING`）を返す。
     *
     * @property image 同梱の欠損記号画像
     * @property detail 欠損または失敗の詳細説明
     * @property revision 同梱記号に基づくリビジョン文字列
     */
    data class Missing(
        override val image: Image,
        val detail: String,
        override val revision: String
    ) : ItemIconResolution
}
