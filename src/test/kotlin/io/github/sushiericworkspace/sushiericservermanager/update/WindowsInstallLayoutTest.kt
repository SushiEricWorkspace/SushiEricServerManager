package io.github.sushiericworkspace.sushiericservermanager.update

import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** MSIの削除範囲を一時領域で再現し、本物のPowerShell Updaterで移行と分離後の更新を確認します。 */
@EnabledOnOs(OS.WINDOWS)
class WindowsInstallLayoutTest {
    @Test fun `直下のインストールからデータを復元しapp配下の新アプリを起動する`() = checkUpdate(legacy = true)
    @Test fun `app配下の上書きはデータを退避せず保持する`() = checkUpdate(legacy = false)

    private fun checkUpdate(legacy: Boolean) {
        val root = Files.createTempDirectory("manager-layout-test-").toFile()
        val data = File(root, "データ 領域").apply { mkdirs() }
        val app = File(data, "app")
        val install = if (legacy) data else app.apply { mkdirs() }
        val exe = File(install, "Manager.exe")
        val marker = File(root, "relaunch.txt")
        val pidFile = File(root, "relaunch.pid")
        val config = File(data, "config.json").apply { writeText("設定") }
        File(data, "ssh").mkdirs()
        File(data, "ssh/known_hosts").writeText("test")
        File(data, "offline/nested").mkdirs()
        File(data, "offline/nested/item.yml").writeText("id: item")
        WindowsGuiStubCompiler.writeMarkerExe(exe, marker, "old", pidFile)
        val newExe = File(root, "new.exe")
        WindowsGuiStubCompiler.writeMarkerExe(newExe, marker, "new", pidFile)
        val installer = File(root, "install.exe")
        // 疑似インストーラーの削除対象はcreateTempDirectoryの子であることを先に確認します。
        assertTrue(install.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()))
        val installSource = """
            using System.IO;

            internal static class Program
            {
                public static int Main()
                {
                    string installDir = ${WindowsGuiStubCompiler.csString(install.absolutePath)};
                    string appDir = ${WindowsGuiStubCompiler.csString(app.absolutePath)};
                    string newExe = ${WindowsGuiStubCompiler.csString(newExe.absolutePath)};
                    if (Directory.Exists(installDir))
                    {
                        Directory.Delete(installDir, true);
                    }
                    Directory.CreateDirectory(appDir);
                    File.Copy(newExe, Path.Combine(appDir, "Manager.exe"));
                    return 0;
                }
            }
        """.trimIndent()
        WindowsGuiStubCompiler.compile(installer, installSource)
        try {
            val result = File(data, "update-result.json")
            val updater = WindowsUpdater(exe, data, result, processId = 2_000_000_000L)
            val script = updater.writeScript(root)
            val process = ProcessBuilder(updater.buildCommand(script, installer, "0.3.0")).redirectErrorStream(true).start()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
            assertEquals(true, UpdateResultStore(result).read()?.success)
            assertEquals("設定", config.readText())
            assertEquals("test", File(data, "ssh/known_hosts").readText())
            assertEquals("id: item", File(data, "offline/nested/item.yml").readText())
            WindowsGuiStubCompiler.waitForMarkerAndExit(marker, pidFile)
            assertEquals("new", marker.readText().trim())
        } finally {
            // このテストで生成した一時ディレクトリだけを削除します。
            WindowsGuiStubCompiler.waitForProcessExit(pidFile)
            assertTrue(root.deleteRecursively(), "一時ディレクトリを削除できませんでした: ${root.absolutePath}")
        }
    }
}
