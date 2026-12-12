package io.github.sushiericworkspace.sushiericservermanager.icon.head

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeadSkinIconRendererTest {

    private fun fillRect(img: BufferedImage, x: Int, y: Int, w: Int, h: Int, argb: Int) {
        for (py in y until y + h) {
            for (px in x until x + w) {
                img.setRGB(px, py, argb)
            }
        }
    }

    private fun toPng(img: BufferedImage): ByteArray {
        val out = ByteArrayOutputStream()
        check(ImageIO.write(img, "PNG", out))
        return out.toByteArray()
    }

    private fun createBaseSkin(height: Int): BufferedImage {
        val img = BufferedImage(64, height, BufferedImage.TYPE_INT_ARGB)
        val white = (0xFF shl 24) or (200 shl 16) or (200 shl 8) or 200
        fillRect(img, 8, 0, 8, 8, white) // top
        fillRect(img, 8, 8, 8, 8, white) // left-front
        fillRect(img, 0, 8, 8, 8, white) // right-side
        return img
    }

    @Test
    fun `64x64スキンから透過64x64と面別明度係数を正しく合成する`() {
        val skin = createBaseSkin(64)
        val png = HeadSkinIconRenderer.renderPng(toPng(skin))
        assertNotNull(png)

        val out = ImageIO.read(ByteArrayInputStream(png))
        assertEquals(64, out.width)
        assertEquals(64, out.height)

        // 四隅は透過
        assertEquals(0, (out.getRGB(0, 0) ushr 24) and 0xFF)
        assertEquals(0, (out.getRGB(63, 0) ushr 24) and 0xFF)
        assertEquals(0, (out.getRGB(0, 63) ushr 24) and 0xFF)
        assertEquals(0, (out.getRGB(63, 63) ushr 24) and 0xFF)

        // 上面 (32, 20): brightness 1.0 -> 200
        val topR = (out.getRGB(32, 20) ushr 16) and 0xFF
        // 左前面 (22, 38): brightness 0.8 -> 160
        val leftR = (out.getRGB(22, 38) ushr 16) and 0xFF
        // 右側面 (42, 38): brightness 0.6 -> 120
        val rightR = (out.getRGB(42, 38) ushr 16) and 0xFF

        assertEquals(200, topR)
        assertEquals((200 * 0.8).roundToInt(), leftR)
        assertEquals((200 * 0.6).roundToInt(), rightR)
        assertTrue(topR > leftR && leftR > rightR)
    }

    @Test
    fun `帽子オーバーレイ層のアルファ合成と外周膨張が反映される`() {
        val skin = createBaseSkin(64)
        // 半透明の赤い帽子を上面へ塗る
        val semiRed = (0x80 shl 24) or (255 shl 16)
        fillRect(skin, 40, 0, 8, 8, semiRed)

        val baseOnly = HeadSkinIconRenderer.render(createBaseSkin(64))!!
        val withHat = HeadSkinIconRenderer.render(skin)!!

        // 上面中央: 赤成分が頭本体 (200) より増えている
        val baseR = (baseOnly.getRGB(32, 20) ushr 16) and 0xFF
        val hatR = (withHat.getRGB(32, 20) ushr 16) and 0xFF
        assertTrue(hatR > baseR, "帽子レイヤーのアルファ合成が反映されていません: baseR=$baseR hatR=$hatR")

        // 頭本体の上端より外側（y=4）に帽子膨張ピクセルがある
        val headEdgeAlpha = (baseOnly.getRGB(32, 4) ushr 24) and 0xFF
        val hatEdgeAlpha = (withHat.getRGB(32, 4) ushr 24) and 0xFF
        assertEquals(0, headEdgeAlpha)
        assertTrue(hatEdgeAlpha > 0, "帽子レイヤーの外周膨張が確認できませんでした")
    }

    @Test
    fun `旧64x32スキンで透過付き帽子は合成し単色不透明ダミー帽子は除外する`() {
        val legacyWithHat = createBaseSkin(32)
        val blue = (0xFF shl 24) or 255
        fillRect(legacyWithHat, 40, 0, 8, 8, blue)
        val outWithHat = HeadSkinIconRenderer.render(legacyWithHat)!!
        assertEquals(255, outWithHat.getRGB(32, 20) and 0xFF) // 青成分

        val legacyDummyHat = createBaseSkin(32)
        val opaqueBlack = 0xFF shl 24
        fillRect(legacyDummyHat, 32, 0, 32, 16, opaqueBlack)
        val outDummy = HeadSkinIconRenderer.render(legacyDummyHat)!!
        val r = (outDummy.getRGB(32, 20) ushr 16) and 0xFF
        assertEquals(200, r, "単色不透明の旧64x32ダミー帽子が除外されていません")
    }

    @Test
    fun `非対応寸法と壊れたPNGはnullを返す`() {
        assertNull(HeadSkinIconRenderer.render(BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB)))
        assertNull(HeadSkinIconRenderer.renderPng(byteArrayOf(1, 2, 3, 4)))
        assertNull(HeadSkinIconRenderer.renderPng(ByteArray(0)))
    }
}
