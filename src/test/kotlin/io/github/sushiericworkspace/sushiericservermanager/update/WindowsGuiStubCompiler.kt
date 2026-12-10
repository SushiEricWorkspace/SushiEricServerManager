package io.github.sushiericworkspace.sushiericservermanager.update

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Windows テスト用の無窓 GUI サブシステム実行ファイル（`IMAGE_SUBSYSTEM_WINDOWS_GUI`）を生成・検証するヘルパー。
 *
 * `.cmd` を `Start-Process` で起動すると Windows Terminal 等のコンソール窓が開くため、
 * 本番配布物と同じ GUI サブシステムの `.exe` を `.NET Framework` 標準の `csc.exe` で生成する。
 */
internal object WindowsGuiStubCompiler {
    const val IMAGE_SUBSYSTEM_WINDOWS_GUI = 2
    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    fun csString(value: String): String = "@\"" + value.replace("\"", "\"\"") + "\""

    fun compile(outputExe: File, csharpSource: String) {
        outputExe.parentFile?.mkdirs()
        val csc = findCscExecutable()
        val sourceFile = Files.createTempFile("win-gui-stub-", ".cs").toFile()
        try {
            sourceFile.writeBytes(UTF8_BOM + csharpSource.toByteArray(Charsets.UTF_8))
            val process = ProcessBuilder(
                csc.absolutePath,
                "/nologo",
                "/target:winexe",
                "/utf8output",
                "/out:${outputExe.absolutePath}",
                sourceFile.absolutePath
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
            check(process.waitFor(30, TimeUnit.SECONDS)) { "csc.exe がタイムアウトしました: $output" }
            check(process.exitValue() == 0) { "csc.exe が失敗しました (${process.exitValue()}): $output" }
        } finally {
            sourceFile.delete()
        }
        val subsystem = readPeSubsystem(outputExe)
        check(subsystem == IMAGE_SUBSYSTEM_WINDOWS_GUI) {
            "生成された実行ファイルの Subsystem が GUI ($IMAGE_SUBSYSTEM_WINDOWS_GUI) ではありません: $subsystem (${outputExe.absolutePath})"
        }
    }

    fun writeMarkerExe(outputExe: File, markerFile: File, markerText: String, pidFile: File) {
        val source = """
            using System;
            using System.Diagnostics;
            using System.IO;
            using System.Text;

            internal static class Program
            {
                private static void WriteAtomic(string targetPath, string content)
                {
                    string dir = Path.GetDirectoryName(targetPath);
                    if (!string.IsNullOrEmpty(dir))
                    {
                        Directory.CreateDirectory(dir);
                    }
                    string tempPath = targetPath + "." + Guid.NewGuid().ToString("N") + ".tmp";
                    File.WriteAllText(tempPath, content, new UTF8Encoding(false));
                    if (File.Exists(targetPath))
                    {
                        File.Delete(targetPath);
                    }
                    File.Move(tempPath, targetPath);
                }

                public static int Main()
                {
                    WriteAtomic(${csString(pidFile.absolutePath)}, Process.GetCurrentProcess().Id.ToString());
                    WriteAtomic(${csString(markerFile.absolutePath)}, ${csString(markerText)});
                    return 0;
                }
            }
        """.trimIndent()
        compile(outputExe, source)
    }

    fun waitForMarkerAndExit(markerFile: File, pidFile: File) {
        repeat(50) {
            if (markerFile.exists()) return@repeat
            Thread.sleep(100)
        }
        waitForProcessExit(pidFile)
    }

    fun waitForProcessExit(pidFile: File) {
        if (!pidFile.isFile) return
        val pid = pidFile.readText(Charsets.UTF_8).trim().toLongOrNull() ?: return
        ProcessHandle.of(pid).ifPresent { handle ->
            handle.onExit().get(10, TimeUnit.SECONDS)
        }
    }

    fun readPeSubsystem(exe: File): Int {
        val bytes = exe.readBytes()
        require(bytes.size >= 0x40 && bytes[0] == 0x4D.toByte() && bytes[1] == 0x5A.toByte()) {
            "MZ ヘッダーがありません: ${exe.absolutePath}"
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val peOffset = buffer.getInt(0x3C)
        require(peOffset >= 0 && peOffset + 94 <= bytes.size) {
            "PE ヘッダー位置が不正です: $peOffset (${exe.absolutePath})"
        }
        require(
            bytes[peOffset] == 0x50.toByte() &&
                bytes[peOffset + 1] == 0x45.toByte() &&
                bytes[peOffset + 2] == 0x00.toByte() &&
                bytes[peOffset + 3] == 0x00.toByte()
        ) {
            "PE シグネチャがありません: ${exe.absolutePath}"
        }
        val optionalHeaderOffset = peOffset + 24
        val magic = buffer.getShort(optionalHeaderOffset).toInt() and 0xFFFF
        require(magic == 0x010B || magic == 0x020B) {
            "未対応の Optional Header Magic です: 0x${magic.toString(16)} (${exe.absolutePath})"
        }
        return buffer.getShort(optionalHeaderOffset + 68).toInt() and 0xFFFF
    }

    private fun findCscExecutable(): File {
        val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
        val candidates = listOf(
            File(systemRoot, "Microsoft.NET\\Framework64\\v4.0.30319\\csc.exe"),
            File(systemRoot, "Microsoft.NET\\Framework\\v4.0.30319\\csc.exe")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error(".NET Framework の csc.exe が見つかりません: ${candidates.joinToString { it.absolutePath }}")
    }
}
