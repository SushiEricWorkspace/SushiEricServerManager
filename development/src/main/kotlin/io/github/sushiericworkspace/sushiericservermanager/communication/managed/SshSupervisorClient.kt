package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** 正本SshConnectionへの上限付きstdin/stdout経路。一度結果不明になった子プロセスへ再送しません。 */
internal class SshSupervisorClient internal constructor(private val process: Process, private val timeoutSeconds: Long = 45) : SupervisorClient {
    private val input = DataInputStream(process.inputStream)
    private val output = DataOutputStream(process.outputStream)
    private val reader = Executors.newSingleThreadExecutor { Thread(it, "managed-ssh-response").apply { isDaemon = true } }
    private val sender = Executors.newSingleThreadExecutor { Thread(it, "managed-ssh-request").apply { isDaemon = true } }
    @Volatile private var unavailable = false
    private val closeLock = Any()
    private var closing: FutureTask<Unit>? = null
    internal val isAvailable: Boolean get() = !unavailable

    constructor(profile: ConnectionProfile) : this(start(profile)) {
        try { request("configure", profile.configuration, operationId()) } catch (error: Exception) {
            abandon()
            try { finish() } catch (closing: Exception) { error.addSuppressed(closing) }
            throw error
        }
    }

    @Synchronized override fun request(command: String, payload: JsonObject, operationId: String): JsonObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(offlineTimeout(command, payload)?.plus(15)?.toLong() ?: timeoutSeconds)
        return requestUntil(command, payload, operationId, deadline)
    }

    private fun requestUntil(command: String, payload: JsonObject, operationId: String, deadline: Long): JsonObject {
        check(!unavailable) { "SSH接続は終了済みまたは結果不明です。" }
        val bytes = buildJsonObject { put("command", command); put("payload", payload); put("operationId", operationId) }
            .toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > CliSupervisorClient.IPC_LIMIT) throw SupervisorFailure("MESSAGE_TOO_LARGE", rejectedBeforeEffect = true)
        try {
            val received = reader.submit<ByteArray> {
                val size = input.readInt()
                check(size in 1..CliSupervisorClient.IPC_LIMIT)
                ByteArray(size).also { input.readFully(it) }
            }
            sender.submit { output.writeInt(bytes.size); output.write(bytes); output.flush() }
                .get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            val response = Json.parseToJsonElement(received.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS).toString(Charsets.UTF_8)).jsonObject
            check(!unavailable)
            check(response["operationId"]?.jsonPrimitive?.content == operationId)
            if (response.getValue("ok").jsonPrimitive.boolean) return response.getValue("result").jsonObject
            val error = response.getValue("error").jsonObject
            throw SupervisorFailure(error.getValue("code").jsonPrimitive.content,
                rejectedBeforeEffect = error["rejectedBeforeEffect"]?.jsonPrimitive?.booleanOrNull == true)
        } catch (error: SupervisorFailure) {
            if (!error.rejectedBeforeEffect) abandon()
            throw error
        } catch (_: Exception) {
            abandon()
            throw SupervisorFailure("RESULT_UNKNOWN")
        }
    }

    internal fun abandon() {
        unavailable = true
        reader.shutdown(); sender.shutdown()
        closeOutput()
    }

    private fun closeOutput(): FutureTask<Unit> = synchronized(closeLock) {
        closing ?: FutureTask<Unit> { output.close() }.also {
            closing = it
            Thread(it, "managed-ssh-close").apply { isDaemon = true }.start()
        }
    }

    /** writerのない仲介を単一期限内で終了確認します。失敗時は所有を保持して再確認し、要求を再送しません。 */
    @Synchronized fun finish() {
        val abandoned = unavailable
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        try {
            if (!abandoned) requestUntil("finish-client", buildJsonObject {}, operationId(), deadline)
            unavailable = true
            reader.shutdown(); sender.shutdown()
            closeOutput().get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            check(process.waitFor((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) &&
                (abandoned || process.exitValue() == 0)) {
                "SSH仲介の終了が未確認です。"
            }
            check(reader.awaitTermination((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) &&
                sender.awaitTermination((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)) {
                "SSH仲介workerの終了が未確認です。"
            }
        } catch (error: Exception) {
            abandon()
            throw IllegalStateException("SSH仲介の終了が未確認です。", error)
        }
    }

    companion object {
        private fun start(profile: ConnectionProfile): Process {
            val tools = profile.tools!!
            val directory = Files.createTempDirectory("manager-ssh-")
            val scripts = listOf("ssh-bridge.py", "connection-bridge.py")
            scripts.forEach { name ->
                val body = SshSupervisorClient::class.java.getResourceAsStream("/managed/$name")!!.use { it.readBytes() }
                Files.write(directory.resolve(name), body)
            }
            val child = try {
                ProcessBuilder(tools.python.toString(), "-B", directory.resolve("ssh-bridge.py").toString(), tools.cli.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).apply { environment()["PYTHONUTF8"] = "1" }.start()
            } catch (_: Exception) {
                scripts.forEach { Files.deleteIfExists(directory.resolve(it)) }
                Files.deleteIfExists(directory)
                throw SupervisorFailure("CLI_UNAVAILABLE", rejectedBeforeEffect = true)
            }
            Thread({
                child.waitFor()
                scripts.forEach { Files.deleteIfExists(directory.resolve(it)) }
                Files.deleteIfExists(directory)
            }, "managed-ssh-script-cleanup").apply { isDaemon = true }.start()
            return child
        }
    }
}
