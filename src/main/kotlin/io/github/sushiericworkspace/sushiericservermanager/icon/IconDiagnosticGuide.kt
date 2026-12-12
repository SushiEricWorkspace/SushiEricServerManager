package io.github.sushiericworkspace.sushiericservermanager.icon

import com.sun.management.OperatingSystemMXBean
import io.github.rs0325.mcicon.DiagnosticReport
import io.github.rs0325.mcicon.ManagedOptions
import io.github.sushiericworkspace.sushiericservermanager.config.OS
import java.lang.management.ManagementFactory
import java.util.IdentityHashMap
import java.util.Locale

/**
 * 事前診断およびメモリ予算調整に用いるホスト OS 区分。
 */
enum class HostOs {
    WINDOWS,
    MAC,
    OTHER
}

/**
 * 実行端末の OS・アーキテクチャ・物理メモリ情報。
 *
 * @property os ホスト OS 区分
 * @property arch CPU アーキテクチャ（例: `amd64`, `aarch64`）
 * @property physicalMemoryMiB 取得できたホスト物理メモリ量（MiB）。取得不能時は `null`
 */
data class HostEnvironment(
    val os: HostOs,
    val arch: String,
    val physicalMemoryMiB: Long?
) {
    /** Windows arm64 環境であるかを返す。 */
    val isWindowsArm64: Boolean
        get() = os == HostOs.WINDOWS && isArm64(arch)

    /** Intel Mac（x86_64）環境であるかを返す。 */
    val isIntelMac: Boolean
        get() = os == HostOs.MAC && isX86_64(arch)

    companion object {
        /** 現在の JVM 実行環境から [HostEnvironment] を検出する。 */
        fun detect(): HostEnvironment {
            val os = when {
                OS.isWindows -> HostOs.WINDOWS
                OS.isMac -> HostOs.MAC
                else -> HostOs.OTHER
            }
            val arch = System.getProperty("os.arch", "").lowercase(Locale.ROOT)
            val memoryMiB = runCatching {
                val bean = ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean
                bean?.totalMemorySize?.takeIf { it > 0L }?.div(1024L * 1024L)
            }.getOrNull()
            return HostEnvironment(os = os, arch = arch, physicalMemoryMiB = memoryMiB)
        }

        internal fun isArm64(arch: String): Boolean {
            val normalized = arch.lowercase(Locale.ROOT)
            return normalized == "aarch64" || normalized == "arm64"
        }

        internal fun isX86_64(arch: String): Boolean {
            val normalized = arch.lowercase(Locale.ROOT)
            return normalized == "x86_64" || normalized == "amd64" || normalized == "x64"
        }
    }
}

/**
 * `doctorManaged` の診断失敗から分類した原因区分。
 */
enum class DiagnosticCause {
    /** Windows arm64・Intel Mac など非対応の OS / アーキテクチャ。 */
    UNSUPPORTED_OS_ARCH,

    /** Windows で WSL2 または仮想マシンプラットフォームが有効化されていない。 */
    WINDOWS_WSL_NOT_ENABLED,

    /** Windows で既定の WSL ディストリビューションが 1 つも登録されていない。 */
    WINDOWS_WSL_NO_DEFAULT_DISTRO,

    /** Windows の WSL2 ゲストメモリ（MemTotal）が 8,192 MiB（8 GiB）未満である。 */
    WINDOWS_WSL_MEMORY_INSUFFICIENT,

    /** macOS のバージョンが 15.8.1 未満である。 */
    MAC_OS_VERSION_TOO_OLD,

    /** macOS で VM 用 Rosetta が導入されていない。 */
    MAC_ROSETTA_NOT_INSTALLED,

    /** macOS で Virtualization.framework が利用できない。 */
    MAC_VIRTUALIZATION_UNAVAILABLE,

    /** ディスク空き容量（Windows 4 GiB / macOS 2 GiB）が不足している。 */
    INSUFFICIENT_DISK_SPACE,

    /** ホスト物理メモリが不足している。 */
    INSUFFICIENT_HOST_MEMORY,

    /** CPU コア数または SSE4.1 などの要件を満たしていない。 */
    INSUFFICIENT_CPU,

    /** 管理ランタイム・Docker・ワーカーの起動または検査で問題が発生した。 */
    RUNTIME_OR_DOCKER_ERROR,

    /** 上記に分類できない診断失敗。 */
    UNKNOWN
}

/**
 * UI へそのまま提示できる原因別の事前診断案内。
 *
 * @property cause 原因区分
 * @property title 短い見出し
 * @property summary 原因の要約説明
 * @property remediationSteps 具体的な対処手順の箇条書き
 * @property checkName 元の [DiagnosticReport.Check.name]
 * @property rawDetail 元の [DiagnosticReport.Check.detail]
 */
data class DiagnosticGuidance(
    val cause: DiagnosticCause,
    val title: String,
    val summary: String,
    val remediationSteps: List<String>,
    val checkName: String,
    val rawDetail: String
)

/**
 * `doctorManaged` の解析結果。
 *
 * @property healthy 生成前提をすべて満たしている場合に `true`
 * @property version 診断対象の Minecraft バージョン
 * @property issues 検出された問題と原因別案内の一覧（[healthy] が `true` なら空）
 * @property rawChecks 元の [DiagnosticReport.checks] 一覧
 */
data class DiagnosticAnalysis(
    val healthy: Boolean,
    val version: String,
    val issues: List<DiagnosticGuidance>,
    val rawChecks: List<DiagnosticReport.Check>
)

/**
 * `MCIconGenerator.doctorManaged` の結果解析と、ホスト物理 RAM に応じた [ManagedOptions] の最適化を行うガイド。
 */
object IconDiagnosticGuide {
    /** macOS 8 GB / 16 GB 端末向けに最適化したコンテナメモリ上限（MiB）。 */
    const val OPTIMIZED_CONTAINER_MEMORY_MIB: Int = 2048

    /** macOS 8 GB / 16 GB 端末向けに最適化したワーカー JVM ヒープ上限（MiB）。 */
    const val OPTIMIZED_HEAP_MEMORY_MIB: Int = 1536

    private const val MAC_OPTIMIZED_RAM_THRESHOLD_MIB: Long = 16_384L
    private const val GENERAL_OPTIMIZED_RAM_THRESHOLD_MIB: Long = 12_288L

    private val PREREQUISITE_CAUSES: Set<DiagnosticCause> = setOf(
        DiagnosticCause.UNSUPPORTED_OS_ARCH,
        DiagnosticCause.WINDOWS_WSL_NOT_ENABLED,
        DiagnosticCause.WINDOWS_WSL_NO_DEFAULT_DISTRO,
        DiagnosticCause.WINDOWS_WSL_MEMORY_INSUFFICIENT,
        DiagnosticCause.MAC_OS_VERSION_TOO_OLD,
        DiagnosticCause.MAC_ROSETTA_NOT_INSTALLED,
        DiagnosticCause.MAC_VIRTUALIZATION_UNAVAILABLE,
        DiagnosticCause.INSUFFICIENT_DISK_SPACE,
        DiagnosticCause.INSUFFICIENT_HOST_MEMORY,
        DiagnosticCause.INSUFFICIENT_CPU
    )

    /**
     * ホスト環境に応じてメモリ予算を調整した [ManagedOptions] を生成する。
     *
     * macOS の 8 GB / 16 GB 端末（および物理 RAM 12 GiB 未満の端末）では
     * `containerMemoryMiB = 2048, heapMemoryMiB = 1536` へ最適化し、`runtimeRoot` や各種タイムアウトは
     * [defaults] をそのまま維持する。
     */
    fun createManagedOptions(
        env: HostEnvironment = HostEnvironment.detect(),
        defaults: ManagedOptions = ManagedOptions.defaults()
    ): ManagedOptions {
        val shouldOptimizeMemory = when {
            env.os == HostOs.MAC && (env.physicalMemoryMiB == null || env.physicalMemoryMiB <= MAC_OPTIMIZED_RAM_THRESHOLD_MIB) -> true
            env.physicalMemoryMiB != null && env.physicalMemoryMiB < GENERAL_OPTIMIZED_RAM_THRESHOLD_MIB -> true
            else -> false
        }
        if (!shouldOptimizeMemory) {
            return defaults
        }
        return ManagedOptions(
            defaults.runtimeRoot(),
            defaults.preparationTimeout(),
            defaults.startupTimeout(),
            defaults.itemTimeout(),
            minOf(defaults.containerMemoryMiB(), OPTIMIZED_CONTAINER_MEMORY_MIB),
            minOf(defaults.heapMemoryMiB(), OPTIMIZED_HEAP_MEMORY_MIB)
        )
    }

    /**
     * [DiagnosticReport] を解析し、失敗項目ごとに OS 別の原因区分と具体的な対処案内を返す。
     */
    fun analyze(
        report: DiagnosticReport,
        env: HostEnvironment = HostEnvironment.detect()
    ): DiagnosticAnalysis {
        if (report.healthy()) {
            return DiagnosticAnalysis(
                healthy = true,
                version = report.version(),
                issues = emptyList(),
                rawChecks = report.checks()
            )
        }

        val failedChecks = report.checks().filter { !it.passed() }
        val issues = if (failedChecks.isEmpty()) {
            listOf(
                DiagnosticGuidance(
                    cause = DiagnosticCause.UNKNOWN,
                    title = "描画環境の事前診断に失敗しました",
                    summary = "環境条件を満たしていない可能性がありますが、詳細な失敗項目が報告されませんでした。",
                    remediationSteps = listOf(
                        "アプリを再起動するか、しばらく待ってから再度診断を実行してください。",
                        "問題が続く場合は共通記号のまま編集機能を継続利用できます。"
                    ),
                    checkName = "managed_setup",
                    rawDetail = ""
                )
            )
        } else {
            failedChecks.map { check -> classifyCheck(check, env) }
        }

        return DiagnosticAnalysis(
            healthy = false,
            version = report.version(),
            issues = issues,
            rawChecks = report.checks()
        )
    }

    /**
     * `doctorManaged` が `DiagnosticReport` ではなく例外を送出した場合に、
     * `cause` / `suppressed` 連鎖から既知の端末前提不足（Windows WSL2 ゲストメモリ 8 GiB 未満等）を判定する。
     *
     * 既知の前提不足に該当すれば [DiagnosticAnalysis] を返し、該当しなければ `null` を返す。
     */
    fun analyzeException(
        version: String,
        error: Throwable,
        env: HostEnvironment = HostEnvironment.detect()
    ): DiagnosticAnalysis? {
        val messages = collectMessages(error)
        if (messages.isEmpty()) return null

        val joined = messages.joinToString("\n")
        val check = DiagnosticReport.Check("managed_setup", false, joined)
        val guidance = classifyCheck(check, env)
        if (guidance.cause !in PREREQUISITE_CAUSES) {
            return null
        }
        return DiagnosticAnalysis(
            healthy = false,
            version = version,
            issues = listOf(guidance),
            rawChecks = listOf(check)
        )
    }

    private fun classifyCheck(check: DiagnosticReport.Check, env: HostEnvironment): DiagnosticGuidance {
        val name = check.name().orEmpty()
        val rawDetail = check.detail().orEmpty()
        val body = stripHelperFooter(rawDetail)
        val combined = "$name $body".lowercase(Locale.ROOT)

        if (isUnsupportedOsArch(combined, env)) {
            return unsupportedOsArchGuidance(name, rawDetail, env)
        }

        // 空き容量不足は "WSL準備の空き容量が不足しています" を含むため Windows WSL 判定より先に分類する。
        if (isDiskSpaceIssue(combined)) {
            val requiredText = when (env.os) {
                HostOs.WINDOWS -> "4 GiB 以上（展開後の総使用量は約 3.0〜4.5 GB）"
                HostOs.MAC -> "`runtimeRoot` に 2 GiB 以上（一時 VM 領域を含め計 3.5〜5.0 GB 程度）"
                HostOs.OTHER -> "十分な空きディスク容量"
            }
            return DiagnosticGuidance(
                cause = DiagnosticCause.INSUFFICIENT_DISK_SPACE,
                title = "ディスクの空き容量が不足しています",
                summary = "アイテム画像の生成とランタイム展開には $requiredText の空き容量が必要です。",
                remediationSteps = listOf(
                    "不要なファイルを整理して $requiredText の空き容量を確保してください。",
                    "空き容量を確保した後、再度アイコン生成を実行してください。"
                ),
                checkName = name,
                rawDetail = rawDetail
            )
        }

        if (env.os == HostOs.WINDOWS) {
            if (isWslDefaultDistroIssue(combined)) {
                return DiagnosticGuidance(
                    cause = DiagnosticCause.WINDOWS_WSL_NO_DEFAULT_DISTRO,
                    title = "既定の WSL ディストリビューションが登録されていません",
                    summary = "Windows でアイコン生成を行うには、既定の WSL2 ディストリビューションが 1 つ以上登録されている必要があります。",
                    remediationSteps = listOf(
                        "PowerShell を開いて `wsl --install`（または `wsl --install -d Ubuntu`）を実行し、初期セットアップを完了してください。",
                        "`wsl --list --verbose` で既定（`*` 付き）のディストリビューションが表示されることを確認してください。",
                        "完了後に再度アイコン生成を実行してください。"
                    ),
                    checkName = name,
                    rawDetail = rawDetail
                )
            }
            if (isWslMemoryIssue(combined)) {
                return DiagnosticGuidance(
                    cause = DiagnosticCause.WINDOWS_WSL_MEMORY_INSUFFICIENT,
                    title = "WSL2 の割り当てメモリが不足しています（8 GiB 以上が必要）",
                    summary = "アイコン生成には WSL2 ゲストメモリ（MemTotal）が 8,192 MiB（8 GiB）以上必要です。物理 RAM 16 GB の PC では標準設定（50% 割当・約 7.8 GiB）で不足します。",
                    remediationSteps = listOf(
                        "`%USERPROFILE%\\.wslconfig` を作成または編集し、以下を記載してください:\n[wsl2]\nmemory=9GB",
                        "PowerShell で `wsl --shutdown` を実行して WSL2 を再起動してください。",
                        "再度アイコン生成を実行してください。"
                    ),
                    checkName = name,
                    rawDetail = rawDetail
                )
            }
            if (isHostMemoryIssue(combined)) {
                return hostMemoryGuidance(name, rawDetail)
            }
            if (isWslNotEnabledIssue(combined)) {
                return DiagnosticGuidance(
                    cause = DiagnosticCause.WINDOWS_WSL_NOT_ENABLED,
                    title = "WSL2 が有効化されていません",
                    summary = "Windows 11 x86_64 でのアイテム画像生成には WSL2 と仮想マシンプラットフォームの有効化が必要です。",
                    remediationSteps = listOf(
                        "管理者権限の PowerShell で `wsl --install` を実行し、指示に従って PC を再起動してください。",
                        "再起動後、`wsl.exe --status` が正常に表示されることを確認して再度実行してください。"
                    ),
                    checkName = name,
                    rawDetail = rawDetail
                )
            }
            if (isWindowsCpuOrNativeCapabilityIssue(combined)) {
                return cpuGuidance(name, rawDetail)
            }
        }

        if (env.os == HostOs.MAC) {
            if (isMacOsVersionIssue(combined)) {
                return DiagnosticGuidance(
                    cause = DiagnosticCause.MAC_OS_VERSION_TOO_OLD,
                    title = "macOS 15.8.1 以降が必要です",
                    summary = "Apple Silicon Mac でアイテム画像を生成するには macOS 15.8.1 以降が必要です。",
                    remediationSteps = listOf(
                        "システム設定の「ソフトウェアアップデート」から macOS を 15.8.1 以降へ更新してください。",
                        "更新できない場合でも共通記号のまま全編集機能を利用できます。"
                    ),
                    checkName = name,
                    rawDetail = rawDetail
                )
            }
            if (combined.contains("rosetta")) {
                return DiagnosticGuidance(
                    cause = DiagnosticCause.MAC_ROSETTA_NOT_INSTALLED,
                    title = "Rosetta が導入されていません",
                    summary = "Apple Silicon Mac でアイテム画像を生成するには、VM 用の Rosetta の導入が必要です。",
                    remediationSteps = listOf(
                        "ターミナルで `softwareupdate --install-rosetta` を実行し、利用規約に同意して導入してください。",
                        "導入完了後、再度アイコン生成を実行してください。"
                    ),
                    checkName = name,
                    rawDetail = rawDetail
                )
            }
            if (combined.contains("virtualization") || combined.contains("vz")) {
                return DiagnosticGuidance(
                    cause = DiagnosticCause.MAC_VIRTUALIZATION_UNAVAILABLE,
                    title = "macOS の仮想化機能（Virtualization.framework）が利用できません",
                    summary = "macOS 15.8.1 以降の Apple Silicon 実機環境で仮想化機能が有効である必要があります。",
                    remediationSteps = listOf(
                        "macOS のバージョンが 15.8.1 以降であることを確認してください。",
                        "ネスト仮想化が制限された環境ではないことを確認して再度お試しください。"
                    ),
                    checkName = name,
                    rawDetail = rawDetail
                )
            }
            if (isMacCpuIssue(combined)) {
                return cpuGuidance(name, rawDetail)
            }
        }

        if (isHostMemoryIssue(combined)) {
            return hostMemoryGuidance(name, rawDetail)
        }

        if (isGeneralCpuIssue(combined)) {
            return cpuGuidance(name, rawDetail)
        }

        return DiagnosticGuidance(
            cause = DiagnosticCause.RUNTIME_OR_DOCKER_ERROR,
            title = "描画環境の準備または検査に失敗しました",
            summary = body.ifBlank { "管理ランタイムの事前診断項目 `$name` が不合格でした。" },
            remediationSteps = listOf(
                "ネットワーク接続やセキュリティソフトの制限を確認してから再試行してください。",
                "問題が解消しない場合は共通記号のまま編集機能を継続利用できます。"
            ),
            checkName = name,
            rawDetail = rawDetail
        )
    }

    private fun hostMemoryGuidance(name: String, rawDetail: String): DiagnosticGuidance =
        DiagnosticGuidance(
            cause = DiagnosticCause.INSUFFICIENT_HOST_MEMORY,
            title = "端末の物理メモリが不足しています",
            summary = "描画コンテナを起動するための十分な物理メモリ予算を確保できませんでした。",
            remediationSteps = listOf(
                "他の重いアプリケーションを終了してメモリに余裕を持たせてから再試行してください。",
                "物理メモリが不足する環境では、共通記号のまま編集機能を継続利用できます。"
            ),
            checkName = name,
            rawDetail = rawDetail
        )

    private fun cpuGuidance(name: String, rawDetail: String): DiagnosticGuidance =
        DiagnosticGuidance(
            cause = DiagnosticCause.INSUFFICIENT_CPU,
            title = "CPU または OS 能力の要件を満たしていません",
            summary = "アイテム画像の生成には論理 4 コア以上（Windows は Windows 11 x86_64・SSE4.1 対応）が必要です。",
            remediationSteps = listOf(
                "端末の CPU および OS 要件を確認してください。要件を満たさない端末でも共通記号で全編集機能を利用できます。"
            ),
            checkName = name,
            rawDetail = rawDetail
        )

    /**
     * Windows helper (`helpers/windows/Main.java`) が全エラー末尾へ無条件付加する定型フッター
     *（`\n対象file: ... wsl --shutdown ...`）を切り離し、誤分類を防ぐ。
     */
    private fun stripHelperFooter(detail: String): String {
        val markerIndex = detail.indexOf("対象file:")
        return if (markerIndex >= 0) detail.substring(0, markerIndex).trim() else detail.trim()
    }

    private fun collectMessages(root: Throwable): List<String> {
        val visited = IdentityHashMap<Throwable, Boolean>()
        val result = mutableListOf<String>()
        fun visit(t: Throwable?) {
            if (t == null || visited.put(t, true) != null) return
            t.message?.takeIf { it.isNotBlank() }?.let(result::add)
            visit(t.cause)
            t.suppressed.forEach(::visit)
        }
        visit(root)
        return result
    }

    private fun isUnsupportedOsArch(combined: String, env: HostEnvironment): Boolean {
        if (env.isWindowsArm64 || env.isIntelMac || env.os == HostOs.OTHER) {
            if (combined.contains("unsupported") ||
                combined.contains("非対応") ||
                combined.contains("arm64") ||
                combined.contains("aarch64") ||
                combined.contains("x86_64") ||
                combined.contains("amd64") ||
                combined.contains("intel") ||
                combined.contains("arch") ||
                combined.contains("host") ||
                combined.contains("managed_setup")
            ) {
                return true
            }
        }
        return (combined.contains("windows") && (combined.contains("arm64") || combined.contains("aarch64"))) ||
            (combined.contains("mac") && (combined.contains("intel") || combined.contains("x86_64") || combined.contains("amd64"))) ||
            combined.contains("unsupported host") ||
            combined.contains("unsupported os") ||
            combined.contains("unsupported arch")
    }

    private fun unsupportedOsArchGuidance(name: String, rawDetail: String, env: HostEnvironment): DiagnosticGuidance {
        val summary = when {
            env.isWindowsArm64 || (env.os == HostOs.WINDOWS && (rawDetail.contains("arm64", true) || rawDetail.contains("aarch64", true))) ->
                "Windows arm64 は端末内アイコン生成に対応していません（対応環境: Windows 11 x86_64）。"
            env.isIntelMac || (env.os == HostOs.MAC && (rawDetail.contains("x86_64", true) || rawDetail.contains("intel", true))) ->
                "Intel Mac（x86_64）は端末内アイコン生成に対応していません（対応環境: macOS 15.8.1 以降の Apple Silicon / arm64）。"
            else ->
                "現在の OS / アーキテクチャは端末内アイコン生成に対応していません（対応環境: Windows 11 x86_64 または macOS 15.8.1+ Apple Silicon）。"
        }
        return DiagnosticGuidance(
            cause = DiagnosticCause.UNSUPPORTED_OS_ARCH,
            title = "この端末はアイテム画像の端末内生成に対応していません",
            summary = summary,
            remediationSteps = listOf(
                "このまま共通記号表示ですべての編集・保存・アップロード機能を利用できます。"
            ),
            checkName = name,
            rawDetail = rawDetail
        )
    }

    private fun isDiskSpaceIssue(combined: String): Boolean =
        combined.contains("空き容量") ||
            combined.contains("容量不足") ||
            combined.contains("no space left") ||
            combined.contains("not enough space") ||
            combined.contains("insufficient space") ||
            combined.contains("disk space") ||
            combined.contains("free space")

    private fun isWslDefaultDistroIssue(combined: String): Boolean =
        combined.contains("default変更") ||
            combined.contains("既存default") ||
            combined.contains("defaultdistribution") ||
            combined.contains("default distro") ||
            combined.contains("default distribution") ||
            combined.contains("no default") ||
            (combined.contains("既定") && (combined.contains("wsl") || combined.contains("ディストリビューション") || combined.contains("distro")))

    private fun isWslMemoryIssue(combined: String): Boolean =
        combined.contains("guest実容量") ||
            combined.contains("memtotal") ||
            combined.contains(".wslconfig") ||
            combined.contains("8192")

    private fun isWslNotEnabledIssue(combined: String): Boolean =
        combined.contains("導入済みwsl確認") ||
            combined.contains("固定wsl実行物がありません") ||
            combined.contains("wsl.exe") ||
            combined.contains("virtualmachineplatform") ||
            combined.contains("wsl2 is not enabled") ||
            combined.contains("wsl2が有効") ||
            combined.contains("wsl2 が有効")

    private fun isMacOsVersionIssue(combined: String): Boolean =
        combined.contains("15.8.1") ||
            (combined.contains("macos") && combined.contains("以降が必要"))

    private fun isHostMemoryIssue(combined: String): Boolean =
        combined.contains("hostのjob memory予算") ||
            combined.contains("ホストのメモリ容量が不足") ||
            combined.contains("host memory") ||
            combined.contains("物理メモリ") ||
            combined.contains("memory予算") ||
            combined.contains("メモリ不足") ||
            combined.contains("メモリが不足")

    private fun isWindowsCpuOrNativeCapabilityIssue(combined: String): Boolean =
        combined.contains("windows native能力の結果が不正または不足") || isGeneralCpuIssue(combined)

    private fun isMacCpuIssue(combined: String): Boolean =
        combined.contains("macos能力の結果が不正") || isGeneralCpuIssue(combined)

    private fun isGeneralCpuIssue(combined: String): Boolean =
        combined.contains("cpu") ||
            combined.contains("sse4") ||
            combined.contains("コア")
}
