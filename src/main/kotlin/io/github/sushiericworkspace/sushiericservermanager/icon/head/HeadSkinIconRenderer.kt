package io.github.sushiericworkspace.sushiericservermanager.icon.head

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Minecraft スキン PNG（64×64 または旧 64×32）から、頭本体と帽子オーバーレイ層を
 * 純 JVM で等角 3 面 64×64 透過 PNG に合成するレンダラー。
 */
object HeadSkinIconRenderer {
    /** キャッシュ形式識別子。 */
    const val FORMAT_ID: String = "head-iso-v1"

    /** 既定の出力アイコンサイズ（px）。 */
    const val DEFAULT_SIZE: Int = 64

    /** 上面の明度係数。 */
    const val TOP_BRIGHTNESS: Double = 1.0

    /** 左前面の明度係数。 */
    const val LEFT_FRONT_BRIGHTNESS: Double = 0.8

    /** 右側面の明度係数。 */
    const val RIGHT_SIDE_BRIGHTNESS: Double = 0.6

    private const val TILE_SIZE = 8
    private const val HAT_SCALE = 1.125
    private const val COS_30 = 0.8660254037844386
    private const val SIN_30 = 0.5

    // 頭本体 UV（上面・左前面・右側面）
    private val HEAD_TOP = UvRect(8, 0)
    private val HEAD_LEFT_FRONT = UvRect(8, 8)
    private val HEAD_RIGHT_SIDE = UvRect(0, 8)

    // 帽子オーバーレイ UV（上面・左前面・右側面）
    private val HAT_TOP = UvRect(40, 0)
    private val HAT_LEFT_FRONT = UvRect(40, 8)
    private val HAT_RIGHT_SIDE = UvRect(32, 8)

    private data class UvRect(val u: Int, val v: Int)

    /**
     * スキン PNG バイト配列を等角 3 面透過 PNG バイト配列へ合成する。
     * 不正な画像データまたは非対応寸法（64×64 / 64×32 以外）の場合は `null` を返す。
     */
    fun renderPng(rawSkinPng: ByteArray, size: Int = DEFAULT_SIZE): ByteArray? {
        if (size <= 0 || rawSkinPng.isEmpty()) return null
        val skin = runCatching { ImageIO.read(ByteArrayInputStream(rawSkinPng)) }.getOrNull() ?: return null
        val rendered = render(skin, size) ?: return null
        val out = ByteArrayOutputStream()
        return if (ImageIO.write(rendered, "PNG", out)) out.toByteArray() else null
    }

    /**
     * スキン [BufferedImage] を等角 3 面透過 [BufferedImage] へ合成する。
     * 非対応寸法（64×64 / 64×32 以外）の場合は `null` を返す。
     */
    fun render(skin: BufferedImage, size: Int = DEFAULT_SIZE): BufferedImage? {
        if (size <= 0) return null
        if (skin.width != 64 || (skin.height != 64 && skin.height != 32)) return null

        val output = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val cx = size * 0.5
        val cy = size * 0.5
        // 帽子層（1.125 倍）の上下端がキャンバス内に収まる辺長
        val headEdge = size * 0.40625

        renderCubeLayer(
            skin = skin,
            output = output,
            cx = cx,
            cy = cy,
            edgeLength = headEdge,
            topUv = HEAD_TOP,
            leftUv = HEAD_LEFT_FRONT,
            rightUv = HEAD_RIGHT_SIDE
        )

        if (shouldRenderHatLayer(skin)) {
            renderCubeLayer(
                skin = skin,
                output = output,
                cx = cx,
                cy = cy,
                edgeLength = headEdge * HAT_SCALE,
                topUv = HAT_TOP,
                leftUv = HAT_LEFT_FRONT,
                rightUv = HAT_RIGHT_SIDE
            )
        }

        return output
    }

    /**
     * 旧 64×32 スキンでは帽子領域全体が単一の不透明色で埋められている場合にダミーとみなして除外する。
     */
    private fun shouldRenderHatLayer(skin: BufferedImage): Boolean {
        val faces = arrayOf(HAT_TOP, HAT_LEFT_FRONT, HAT_RIGHT_SIDE)
        var firstArgb: Int? = null
        var hasTransparent = false
        var hasMultipleColors = false

        for (face in faces) {
            for (dy in 0 until TILE_SIZE) {
                for (dx in 0 until TILE_SIZE) {
                    val argb = skin.getRGB(face.u + dx, face.v + dy)
                    val alpha = (argb ushr 24) and 0xFF
                    if (alpha == 0) {
                        hasTransparent = true
                    }
                    if (alpha > 0) {
                        if (firstArgb == null) {
                            firstArgb = argb
                        } else if (firstArgb != argb) {
                            hasMultipleColors = true
                        }
                    }
                }
            }
        }

        if (firstArgb == null) return false
        if (skin.height == 32 && !hasTransparent && !hasMultipleColors) {
            return false
        }
        return true
    }

    private fun renderCubeLayer(
        skin: BufferedImage,
        output: BufferedImage,
        cx: Double,
        cy: Double,
        edgeLength: Double,
        topUv: UvRect,
        leftUv: UvRect,
        rightUv: UvRect
    ) {
        val dx = edgeLength * COS_30
        val dy = edgeLength * SIN_30
        val width = output.width
        val height = output.height

        for (py in 0 until height) {
            val sy = py + 0.5
            for (px in 0 until width) {
                val sx = px + 0.5

                // 上面: T=(cx, cy-edgeLength), TR=(cx+dx, cy-dy), TL=(cx-dx, cy-dy), C=(cx, cy)
                val topU = 0.5 * ((sx - cx) / dx + (sy - (cy - edgeLength)) / dy)
                val topV = 0.5 * ((sy - (cy - edgeLength)) / dy - (sx - cx) / dx)
                if (topU >= 0.0 && topU < 1.0 && topV >= 0.0 && topV < 1.0) {
                    sampleAndBlend(skin, output, px, py, topUv, topU, topV, TOP_BRIGHTNESS)
                    continue
                }

                // 左前面: TL=(cx-dx, cy-dy), C=(cx, cy), BL=(cx-dx, cy+dy), B=(cx, cy+edgeLength)
                val leftU = (sx - (cx - dx)) / dx
                val leftV = (sy - (cy - dy) - leftU * dy) / edgeLength
                if (leftU >= 0.0 && leftU < 1.0 && leftV >= 0.0 && leftV < 1.0) {
                    sampleAndBlend(skin, output, px, py, leftUv, leftU, leftV, LEFT_FRONT_BRIGHTNESS)
                    continue
                }

                // 右側面: C=(cx, cy), TR=(cx+dx, cy-dy), B=(cx, cy+edgeLength), BR=(cx+dx, cy+dy)
                val rightU = (sx - cx) / dx
                val rightV = (sy - cy + rightU * dy) / edgeLength
                if (rightU >= 0.0 && rightU < 1.0 && rightV >= 0.0 && rightV < 1.0) {
                    sampleAndBlend(skin, output, px, py, rightUv, rightU, rightV, RIGHT_SIDE_BRIGHTNESS)
                }
            }
        }
    }

    private fun sampleAndBlend(
        skin: BufferedImage,
        output: BufferedImage,
        px: Int,
        py: Int,
        uv: UvRect,
        u: Double,
        v: Double,
        brightness: Double
    ) {
        val tx = uv.u + (u * TILE_SIZE).toInt().coerceIn(0, TILE_SIZE - 1)
        val ty = uv.v + (v * TILE_SIZE).toInt().coerceIn(0, TILE_SIZE - 1)
        val srcArgb = skin.getRGB(tx, ty)
        val srcA = (srcArgb ushr 24) and 0xFF
        if (srcA == 0) return

        val srcR = (((srcArgb ushr 16) and 0xFF) * brightness).roundToInt().coerceIn(0, 255)
        val srcG = (((srcArgb ushr 8) and 0xFF) * brightness).roundToInt().coerceIn(0, 255)
        val srcB = ((srcArgb and 0xFF) * brightness).roundToInt().coerceIn(0, 255)

        val dstArgb = output.getRGB(px, py)
        val dstA = (dstArgb ushr 24) and 0xFF

        if (srcA == 255 || dstA == 0) {
            output.setRGB(px, py, (srcA shl 24) or (srcR shl 16) or (srcG shl 8) or srcB)
            return
        }

        // Porter-Duff SRC_OVER
        val sa = srcA / 255.0
        val da = dstA / 255.0
        val outA = sa + da * (1.0 - sa)
        val outR = ((srcR * sa + ((dstArgb ushr 16) and 0xFF) * da * (1.0 - sa)) / outA).roundToInt().coerceIn(0, 255)
        val outG = ((srcG * sa + ((dstArgb ushr 8) and 0xFF) * da * (1.0 - sa)) / outA).roundToInt().coerceIn(0, 255)
        val outB = ((srcB * sa + (dstArgb and 0xFF) * da * (1.0 - sa)) / outA).roundToInt().coerceIn(0, 255)
        val finalA = (outA * 255.0).roundToInt().coerceIn(0, 255)
        output.setRGB(px, py, (finalA shl 24) or (outR shl 16) or (outG shl 8) or outB)
    }
}
