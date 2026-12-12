package io.github.sushiericworkspace.sushiericservermanager.ui.component

import io.github.sushiericworkspace.sushiericservermanager.editor.render.PreviewResources
import io.github.sushiericworkspace.sushiericservermanager.ui.AppTooltip
import javafx.animation.Animation
import javafx.animation.Interpolator
import javafx.animation.KeyFrame
import javafx.animation.KeyValue
import javafx.animation.Timeline
import javafx.application.Platform
import javafx.beans.property.SimpleDoubleProperty
import javafx.beans.property.SimpleObjectProperty
import javafx.css.PseudoClass
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.control.Label
import javafx.scene.control.Tooltip
import javafx.scene.image.Image
import javafx.scene.image.ImageView
import javafx.scene.image.WritableImage
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.shape.Rectangle
import javafx.util.Duration

/**
 * アイテム画像の表示枠に出す状態です。画像の生成・取得を担う側が作り、[ItemIconSlotView]へ渡します。
 */
sealed interface IconSlotState {
    /**
     * 画像を表示します。短縮IDは出しません。
     *
     * @param imageKey 画像の内容ごとに一意なキー。再生成で内容が変わったときは別のキーにします。
     *   同じキーと寸法の拡大済み画像を、すべての表示枠で共有します
     * @param image 読込みが完了した画像。`backgroundLoading`で読込み中の画像は渡しません
     */
    data class Ready(val imageKey: String, val image: Image) : IconSlotState

    /** 生成待ち・生成中です。枠と同じ寸法で、左から右へ流れる明暗を出します。 */
    data object Generating : IconSlotState

    /**
     * 画像がまだありません。共通記号を無彩色で出します。
     *
     * @param shortId 重ねて出すID。先頭8文字だけを、48px以上の枠か[isWorkbenchSlot]が`true`のときに出します
     * @param isWorkbenchSlot レシピ作業台のスロットかどうか
     */
    data class Ungenerated(val shortId: String?, val isWorkbenchSlot: Boolean = false) : IconSlotState

    /**
     * 画像を生成できませんでした。[Ungenerated]と同じ表示に、右上のdangerの点と[message]のツールチップを足します。
     */
    data class Failed(
        val shortId: String?,
        val isWorkbenchSlot: Boolean = false,
        val message: String = "画像を生成できませんでした",
    ) : IconSlotState

    /**
     * 参照先のIDを解決できません。missing記号とdangerの破線枠を出し、[detail]をツールチップにします。
     */
    data class Missing(val detail: String) : IconSlotState
}

/**
 * アイテム画像の表示枠の寸法です。
 *
 * @property imageSize 画像を置く領域の一辺(px)
 * @property frameSize 枠の外寸の一辺(px)
 */
enum class IconSlotSize(val imageSize: Int, val frameSize: Int, internal val frame: Frame) {
    /** IDタブ。下地なし。 */
    ID_TAB(16, 16, Frame.BARE),

    /** 一覧のツリー。下地なし。 */
    TREE(20, 20, Frame.BARE),

    /** プレビューのツールチップ。下地なし。 */
    PREVIEW(20, 20, Frame.BARE),

    /** パレット・ショップの商品行・差分の一覧の小さい表示。 */
    LIST_SMALL(24, 24, Frame.TILE),

    /** パレット・ショップの商品行・差分の一覧。 */
    LIST(32, 32, Frame.TILE),

    /** 作業台の材料スロット。 */
    WORKBENCH(36, 52, Frame.SLOT),

    /** 作業台の結果スロット。 */
    WORKBENCH_RESULT(44, 68, Frame.SLOT),

    /** フォームの概要カード。 */
    SUMMARY(64, 64, Frame.TILE);

    internal enum class Frame(val styleClass: String, val border: Int) {
        BARE("item-slot-bare", 0),
        TILE("item-slot-tile", 1),
        SLOT("item-slot-slot", 1),
    }

    /** 枠線の内側で画像を描ける一辺(px)。 */
    internal val drawLimit: Int get() = minOf(imageSize, frameSize - frame.border * 2)
}

/**
 * アイテム画像を[IconSlotState]に従って表示する枠です。
 *
 * ドット絵は補間せず、元の寸法の整数倍（大きい元画像は整数分の1）で描き、残りを余白にします。
 * 生成中の明暗はすべての枠で1つのTimelineを共有します。表示中のWindowにない枠、非表示の枠、
 * 動きを減らす設定（`Scene.preferences.reducedMotion`）の枠は動かしません。
 *
 * JavaFX Application Threadで生成・操作します。
 */
class ItemIconSlotView(val size: IconSlotSize, state: IconSlotState = IconSlotState.Generating) : StackPane() {
    /** 表示する状態。 */
    val stateProperty = SimpleObjectProperty(state)
    var state: IconSlotState
        get() = stateProperty.get()
        set(value) = stateProperty.set(value)

    private val limit = size.drawLimit
    private val imageView = ImageView().apply { isSmooth = false }
    private val shimmerBand = Region().apply {
        styleClass.add("item-slot-shimmer-band")
        setMinSize(limit.toDouble(), limit.toDouble())
        setMaxSize(limit.toDouble(), limit.toDouble())
    }
    private val shimmer = StackPane(shimmerBand).apply {
        styleClass.add("item-slot-shimmer")
        setMinSize(limit.toDouble(), limit.toDouble())
        setMaxSize(limit.toDouble(), limit.toDouble())
        clip = Rectangle(limit.toDouble(), limit.toDouble()).apply { arcWidth = 6.0; arcHeight = 6.0 }
    }
    private val shortIdLabel = Label().apply {
        styleClass.addAll("item-slot-short-id", "mono")
        StackPane.setAlignment(this, Pos.BOTTOM_CENTER)
    }
    private val errorDot = Region().apply {
        styleClass.add("item-slot-error-dot")
        setMinSize(7.0, 7.0)
        setMaxSize(7.0, 7.0)
        StackPane.setAlignment(this, Pos.TOP_RIGHT)
        StackPane.setMargin(this, Insets(2.0))
    }
    private var tooltip: Tooltip? = null
    private val windowShowing = sceneProperty().flatMap { it.windowProperty() }.flatMap { it.showingProperty() }.orElse(false)
    private val sceneReducedMotion = sceneProperty().flatMap { it.preferences.reducedMotionProperty() }

    /** 動きを減らす設定が有効かどうか。 */
    internal val reducesMotion: Boolean get() = scene?.preferences?.isReducedMotion == true

    init {
        styleClass.addAll("item-slot", size.frame.styleClass)
        val frame = size.frameSize.toDouble()
        setMinSize(frame, frame)
        setPrefSize(frame, frame)
        setMaxSize(frame, frame)
        children.addAll(imageView, shimmer, shortIdLabel, errorDot)
        stateProperty.subscribe { _ -> render() }
        windowShowing.subscribe { _ -> updateAnimation() }
        visibleProperty().subscribe { _ -> updateAnimation() }
        sceneReducedMotion.subscribe { _ -> updateAnimation() }
    }

    private fun render() {
        val current = state
        val image = when (current) {
            is IconSlotState.Ready -> PixelImageCache.scaled(current.imageKey, current.image, limit)
            is IconSlotState.Ungenerated, is IconSlotState.Failed -> PixelImageCache.scaled(UNGENERATED_KEY, ungeneratedImage, limit)
            is IconSlotState.Missing -> PixelImageCache.scaled(MISSING_KEY, missingImage, limit)
            IconSlotState.Generating -> null
        }
        imageView.image = image
        imageView.isVisible = image != null
        shimmer.isVisible = current == IconSlotState.Generating
        val (id, isWorkbenchSlot) = when (current) {
            is IconSlotState.Ungenerated -> current.shortId to current.isWorkbenchSlot
            is IconSlotState.Failed -> current.shortId to current.isWorkbenchSlot
            else -> null to false
        }
        val shortId = id.takeIf { isWorkbenchSlot || size.frameSize >= SHORT_ID_MIN_FRAME }
        shortIdLabel.text = shortId?.take(SHORT_ID_LENGTH)
        shortIdLabel.isVisible = shortId != null
        errorDot.isVisible = current is IconSlotState.Failed
        pseudoClassStateChanged(FALLBACK, current is IconSlotState.Ungenerated || current is IconSlotState.Failed)
        styleClass.remove("item-slot-missing")
        if (current is IconSlotState.Missing) styleClass.add("item-slot-missing")
        tooltip?.let { Tooltip.uninstall(this, it) }
        tooltip = when (current) {
            is IconSlotState.Failed -> AppTooltip.create(current.message)
            is IconSlotState.Missing -> AppTooltip.create(current.detail)
            else -> null
        }?.also { Tooltip.install(this, it) }
        updateAnimation()
    }

    private fun updateAnimation() {
        if (state == IconSlotState.Generating && windowShowing.value && isVisible) ShimmerClock.subscribe(this)
        else ShimmerClock.unsubscribe(this)
    }

    internal fun applyMotion(animate: Boolean) {
        shimmerBand.isVisible = animate
    }

    internal fun moveShimmer(phase: Double) {
        shimmerBand.translateX = (phase * 2 - 1) * limit
    }

    private companion object {
        const val SHORT_ID_LENGTH = 8
        const val SHORT_ID_MIN_FRAME = 48
        const val UNGENERATED_KEY = "#ungenerated"
        const val MISSING_KEY = "#missing"
        val FALLBACK: PseudoClass = PseudoClass.getPseudoClass("fallback")
        val ungeneratedImage: Image by lazy { PixelImageCache.grayscale(load(PreviewResources.ITEM)) }
        val missingImage: Image by lazy { load(PreviewResources.MISSING) }

        fun load(path: String): Image = ItemIconSlotView::class.java.classLoader.getResourceAsStream(path)!!.use { Image(it) }
    }
}

/**
 * 生成中の明暗を動かす共有の時計です。購読する枠がなくなるか、すべての枠が動きを減らす設定なら止まります。
 */
internal object ShimmerClock {
    private val period: Duration = Duration.millis(1400.0)
    private val subscribers = LinkedHashSet<ItemIconSlotView>()
    private val phase = SimpleDoubleProperty()
    private val timeline = Timeline(
        KeyFrame(Duration.ZERO, KeyValue(phase, 0.0)),
        KeyFrame(period, KeyValue(phase, 1.0, Interpolator.LINEAR)),
    ).apply { cycleCount = Animation.INDEFINITE }

    init {
        phase.subscribe { value -> subscribers.forEach { it.moveShimmer(value.toDouble()) } }
        Platform.getPreferences().reducedMotionProperty().subscribe { _ -> refresh() }
    }

    val isRunning: Boolean get() = timeline.status == Animation.Status.RUNNING
    val subscriberCount: Int get() = subscribers.size

    fun subscribe(view: ItemIconSlotView) {
        subscribers.add(view)
        refresh()
    }

    fun unsubscribe(view: ItemIconSlotView) {
        if (subscribers.remove(view)) refresh()
    }

    private fun refresh() {
        var animate = false
        subscribers.forEach { view ->
            val moves = !view.reducesMotion
            view.applyMotion(moves)
            animate = animate || moves
        }
        when {
            animate && !isRunning -> timeline.play()
            !animate && isRunning -> timeline.stop()
        }
    }
}

/**
 * ドット絵を最近傍で拡大・縮小した画像を、キーと寸法ごとに共有します。
 */
internal object PixelImageCache {
    private const val MAX_ENTRIES = 1024
    private val entries = object : LinkedHashMap<Pair<String, Int>, Image>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Int>, Image>) = size > MAX_ENTRIES
    }

    /** [image]を[limit]px四方に収まる整数倍（または整数分の1）にした画像を返します。 */
    fun scaled(key: String, image: Image, limit: Int): Image = entries.getOrPut(key to limit) {
        val width = image.width.toInt()
        val height = image.height.toInt()
        val (targetWidth, targetHeight) = fittedSize(width, height, limit)
        if (targetWidth == width && targetHeight == height) return@getOrPut image
        val reader = image.pixelReader
        WritableImage(targetWidth, targetHeight).apply {
            for (y in 0 until targetHeight) for (x in 0 until targetWidth) {
                pixelWriter.setArgb(x, y, reader.getArgb(x * width / targetWidth, y * height / targetHeight))
            }
        }
    }

    /** 長辺が[limit]以下になる最大の整数倍、または整数分の1の寸法です。 */
    fun fittedSize(width: Int, height: Int, limit: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= limit) {
            val factor = limit / longest
            return width * factor to height * factor
        }
        val divisor = (longest + limit - 1) / limit
        return maxOf(1, width / divisor) to maxOf(1, height / divisor)
    }

    /** 透明度を保ったまま無彩色にした画像です。 */
    fun grayscale(image: Image): Image {
        val width = image.width.toInt()
        val height = image.height.toInt()
        val reader = image.pixelReader
        return WritableImage(width, height).apply {
            for (y in 0 until height) for (x in 0 until width) {
                val argb = reader.getArgb(x, y)
                val luma = (((argb shr 16) and 0xff) * 299 + ((argb shr 8) and 0xff) * 587 + (argb and 0xff) * 114) / 1000
                pixelWriter.setArgb(x, y, (argb and 0xff000000.toInt()) or (luma shl 16) or (luma shl 8) or luma)
            }
        }
    }
}
