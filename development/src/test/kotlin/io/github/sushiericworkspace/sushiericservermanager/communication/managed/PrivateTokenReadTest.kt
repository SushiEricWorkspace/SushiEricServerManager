package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class PrivateTokenReadTest {
    @Test fun `lookup専用読取の期限超過は自分の子を終了確認してから返す`() = blockedReader(true)

    @Test fun `通常要求の結果不明では共通helperから子を停止しない`() = blockedReader(false)

    private fun blockedReader(privateRead: Boolean) {
        val python = System.getenv("MANAGED_PYTHON")
        assumeTrue(python != null && Files.isRegularFile(Path.of(python)))
        val directory = createTempDirectory("managed-private-reader-")
        val script = directory.resolve("reader.py")
        val pid = directory.resolve("pid")
        val release = directory.resolve("release")
        Files.writeString(script, """
            import os, sys, time
            from pathlib import Path
            sys.stdin.buffer.read()
            Path(sys.argv[1]).write_text(str(os.getpid()))
            while not Path(sys.argv[2]).exists(): time.sleep(0.02)
        """.trimIndent())
        var child: ProcessHandle? = null
        try {
            val error = assertFailsWith<SupervisorFailure> {
                invokePython(Path.of(python), listOf(script.toString(), pid.toString(), release.toString()),
                    buildJsonObject { if (privateRead) put("command", "lookup-token") }, "private-read",
                    timeoutSeconds = 1, privateRead = privateRead)
            }
            assertEquals("RESULT_UNKNOWN", error.code)
            child = ProcessHandle.of(Files.readString(pid).toLong()).orElse(null)
            assertEquals(!privateRead, child?.isAlive == true)
        } finally {
            Files.writeString(release, "done")
            child?.onExit()?.get(5, TimeUnit.SECONDS)
            directory.toFile().deleteRecursively()
        }
    }
}
