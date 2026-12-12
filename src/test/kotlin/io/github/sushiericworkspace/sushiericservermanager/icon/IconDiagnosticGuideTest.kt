package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.rs0325.mcicon.DiagnosticReport
import io.github.rs0325.mcicon.ManagedOptions
import io.github.rs0325.mcicon.McIconException
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IconDiagnosticGuideTest {

    private val winX64 = HostEnvironment(HostOs.WINDOWS, "amd64", 16_384L)
    private val winArm64 = HostEnvironment(HostOs.WINDOWS, "aarch64", 16_384L)
    private val macArm8Gb = HostEnvironment(HostOs.MAC, "aarch64", 8_192L)
    private val macArm16Gb = HostEnvironment(HostOs.MAC, "aarch64", 16_384L)
    private val macArm32Gb = HostEnvironment(HostOs.MAC, "aarch64", 32_768L)
    private val macIntel = HostEnvironment(HostOs.MAC, "x86_64", 16_384L)

    private val winHelperFooter =
        "\n対象file: C:\\Users\\test\\lease.json。distroの状態を確認し、wsl --shutdownを実行して再試行してください"

    @Test
    fun `ホスト物理RAMとOSに応じてManagedOptionsのメモリ予算を最適化する`() {
        val defaults = ManagedOptions(
            Path.of("/tmp/mcicon-runtime"),
            Duration.ofMinutes(10),
            Duration.ofMinutes(5),
            Duration.ofSeconds(30),
            3072,
            2048
        )

        val optMac8 = IconDiagnosticGuide.createManagedOptions(macArm8Gb, defaults)
        assertEquals(2048, optMac8.containerMemoryMiB())
        assertEquals(1536, optMac8.heapMemoryMiB())
        assertEquals(defaults.runtimeRoot(), optMac8.runtimeRoot())

        val optMac16 = IconDiagnosticGuide.createManagedOptions(macArm16Gb, defaults)
        assertEquals(2048, optMac16.containerMemoryMiB())
        assertEquals(1536, optMac16.heapMemoryMiB())

        val optMac32 = IconDiagnosticGuide.createManagedOptions(macArm32Gb, defaults)
        assertEquals(3072, optMac32.containerMemoryMiB())
        assertEquals(2048, optMac32.heapMemoryMiB())

        val optWin16 = IconDiagnosticGuide.createManagedOptions(winX64, defaults)
        assertEquals(3072, optWin16.containerMemoryMiB())
        assertEquals(2048, optWin16.heapMemoryMiB())
    }

    @Test
    fun `Windowsのmcicon-core 1_1_3実メッセージと定型フッター付きエラーを誤分類なく原因別に案内する`() {
        fun analyzeSingle(detail: String): DiagnosticGuidance {
            val report = DiagnosticReport(
                "1.21.11",
                false,
                listOf(DiagnosticReport.Check("managed_setup", false, "MANAGED_SETUP_REQUIRED: $detail$winHelperFooter"))
            )
            val analysis = IconDiagnosticGuide.analyze(report, winX64)
            assertFalse(analysis.healthy)
            return analysis.issues.single()
        }

        // 空き容量不足（"WSL準備..." やフッターの "wsl --shutdown" に引っ張られないこと）
        val disk = analyzeSingle("WSL準備の空き容量が不足しています")
        assertEquals(DiagnosticCause.INSUFFICIENT_DISK_SPACE, disk.cause)
        assertTrue(disk.summary.contains("4 GiB"))

        // 既定 WSL ディストリビューション未登録
        val defaultDistro = analyzeSingle("WSL初回登録のdefault変更についてsetup側の明示同意と既存defaultが必要です")
        assertEquals(DiagnosticCause.WINDOWS_WSL_NO_DEFAULT_DISTRO, defaultDistro.cause)
        assertTrue(defaultDistro.remediationSteps.joinToString("\n").contains("wsl --install"))

        // ホスト物理 RAM 不足（WSL2 ゲストメモリ不足に誤分類されないこと）
        val hostRam = analyzeSingle("hostのjob memory予算が不足しています")
        assertEquals(DiagnosticCause.INSUFFICIENT_HOST_MEMORY, hostRam.cause)

        // WSL2 未導入 / 固定 WSL 実行物不在
        val wslMissing = analyzeSingle("導入済みWSL確認に失敗しました")
        assertEquals(DiagnosticCause.WINDOWS_WSL_NOT_ENABLED, wslMissing.cause)

        val wslExeMissing = analyzeSingle("固定WSL実行物がありません")
        assertEquals(DiagnosticCause.WINDOWS_WSL_NOT_ENABLED, wslExeMissing.cause)

        // CPU / OS 能力不足
        val cpu = analyzeSingle("Windows native能力の結果が不正または不足です")
        assertEquals(DiagnosticCause.INSUFFICIENT_CPU, cpu.cause)

        // Windows arm64 非対応
        val armReport = DiagnosticReport(
            "1.21.11",
            false,
            listOf(DiagnosticReport.Check("managed_setup", false, "MANAGED_SETUP_REQUIRED: Unsupported host windows/arm64"))
        )
        val armAnalysis = IconDiagnosticGuide.analyze(armReport, winArm64)
        assertEquals(DiagnosticCause.UNSUPPORTED_OS_ARCH, armAnalysis.issues.single().cause)
        assertTrue(armAnalysis.issues.single().summary.contains("Windows arm64"))
    }

    @Test
    fun `WindowsのWSL2ゲストメモリ8GiB不足がIO_FAILED例外で送出されてもwslconfig案内へ解析できる`() {
        val wrapped = McIconException(
            "IO_FAILED",
            "Input/output operation failed",
            1,
            IOException("guest実容量が自jobとoverheadの予算を満たしません$winHelperFooter")
        )

        val analysis = IconDiagnosticGuide.analyzeException("1.21.11", wrapped, winX64)
        assertNotNull(analysis)
        assertFalse(analysis.healthy)
        val guidance = analysis.issues.single()
        assertEquals(DiagnosticCause.WINDOWS_WSL_MEMORY_INSUFFICIENT, guidance.cause)
        val stepsText = guidance.remediationSteps.joinToString("\n")
        assertTrue(stepsText.contains(".wslconfig"))
        assertTrue(stepsText.contains("memory=9GB"))
        assertTrue(stepsText.contains("wsl --shutdown"))
    }

    @Test
    fun `macOSのバージョン不足・Intel非対応・Rosetta未導入・CPU不足・空き容量不足・ホストメモリ不足を実文言で案内する`() {
        val report = DiagnosticReport(
            "1.21.11",
            false,
            listOf(
                DiagnosticReport.Check("managed_setup", false, "MANAGED_SETUP_REQUIRED: この描画環境にはmacOS 15.8.1以降が必要です"),
                DiagnosticReport.Check("managed_setup", false, "MANAGED_SETUP_REQUIRED: rosetta is not installed"),
                DiagnosticReport.Check("managed_setup", false, "MANAGED_SETUP_REQUIRED: macOS能力の結果が不正です"),
                DiagnosticReport.Check("managed_setup", false, "MANAGED_SETUP_REQUIRED: 管理rootの空き容量が2GiB未満です"),
                DiagnosticReport.Check("managed_setup", false, "MANAGED_SETUP_REQUIRED: ホストのメモリ容量が不足しています")
            )
        )

        val armAnalysis = IconDiagnosticGuide.analyze(report, macArm16Gb)
        assertFalse(armAnalysis.healthy)
        assertEquals(
            listOf(
                DiagnosticCause.MAC_OS_VERSION_TOO_OLD,
                DiagnosticCause.MAC_ROSETTA_NOT_INSTALLED,
                DiagnosticCause.INSUFFICIENT_CPU,
                DiagnosticCause.INSUFFICIENT_DISK_SPACE,
                DiagnosticCause.INSUFFICIENT_HOST_MEMORY
            ),
            armAnalysis.issues.map { it.cause }
        )
        assertTrue(
            armAnalysis.issues[1].remediationSteps.joinToString("\n")
                .contains("softwareupdate --install-rosetta")
        )
        assertTrue(armAnalysis.issues[3].summary.contains("2 GiB"))

        val intelReport = DiagnosticReport(
            "1.21.11",
            false,
            listOf(DiagnosticReport.Check("managed_setup", false, "MANAGED_SETUP_REQUIRED: Unsupported host macos/x86_64"))
        )
        val intelAnalysis = IconDiagnosticGuide.analyze(intelReport, macIntel)
        assertEquals(DiagnosticCause.UNSUPPORTED_OS_ARCH, intelAnalysis.issues.single().cause)
        assertTrue(intelAnalysis.issues.single().summary.contains("Intel Mac"))
    }

    @Test
    fun `Program Filesやparameterなどram部分一致を含む無関係エラーをメモリ不足に誤分類しない`() {
        val unrelatedException = McIconException(
            "IO_FAILED",
            "Input/output operation failed",
            1,
            IOException("Failed to open C:\\Program Files\\example\\frame.dat: invalid parameter")
        )
        assertEquals(null, IconDiagnosticGuide.analyzeException("1.21.11", unrelatedException, winX64))

        val report = DiagnosticReport(
            "1.21.11",
            false,
            listOf(DiagnosticReport.Check("managed_setup", false, "C:\\Program Files\\example\\frame.dat invalid parameter"))
        )
        val analysis = IconDiagnosticGuide.analyze(report, winX64)
        assertEquals(DiagnosticCause.RUNTIME_OR_DOCKER_ERROR, analysis.issues.single().cause)
    }
}
