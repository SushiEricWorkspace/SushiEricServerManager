package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.*

class SshSupervisorClientTest {
    @Test fun `応答ID不一致と上限違反を再利用可能な接続へ変換しない`() {
        for (mode in listOf("id", "size", "eof")) withChild(mode) { client ->
            assertFailsWith<SupervisorFailure> { client.request("status", buildJsonObject {}, "request-one") }
            assertFailsWith<IllegalStateException> { client.request("status", buildJsonObject {}, "request-two") }
        }
    }

    @Test fun `既知の作用前拒否だけは同じ接続を継続できる`() {
        withChild("reject") { client ->
            val error = assertFailsWith<SupervisorFailure> { client.request("io", buildJsonObject {}, "request-one") }
            assertTrue(error.rejectedBeforeEffect)
            assertEquals("request-two", client.request("status", buildJsonObject {}, "request-two")["echo"]?.jsonPrimitive?.content)
        }
    }

    @Test fun `作用前情報のないエラーは保存再送を受け付けない`() {
        withChild("unknown") { client ->
            assertFailsWith<SupervisorFailure> { client.request("io", buildJsonObject {}, "request-one") }
            assertFailsWith<IllegalStateException> { client.request("io", buildJsonObject {}, "new-operation") }
        }
    }

    @Test fun `応答が止まっても期限内で返り同じ接続へ要求を再送しない`() {
        val started = System.nanoTime()
        withChild("silence") { client ->
            assertFailsWith<SupervisorFailure> { client.request("io", buildJsonObject {}, "request-one") }
            assertFailsWith<IllegalStateException> { client.request("io", buildJsonObject {}, "request-two") }
        }
        assertTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.SECONDS.toNanos(5))
    }

    @Test fun `送信とcloseが詰まってもfinishは期限内に未終了を返し解放後に再確認できる`() {
        val process = BlockedProcess()
        val client = SshSupervisorClient(process, timeoutSeconds = 1)
        val executor = Executors.newSingleThreadExecutor()
        var finish: Future<Exception?>? = null
        try {
            assertFailsWith<SupervisorFailure> { client.request("io", buildJsonObject {}, "blocked-request") }
            assertTrue(process.writing.await(1, TimeUnit.SECONDS))
            repeat(3) { client.abandon() }
            finish = executor.submit<Exception?> {
                try { client.finish(); null } catch (error: Exception) { error }
            }
            assertEquals("SSH仲介の終了が未確認です。", finish.get(3, TimeUnit.SECONDS)?.message)
            assertTrue(process.isAlive)
            assertEquals(0, process.waits.get(), "close待機が期限切れならprocess待機へ進まない")
            assertFailsWith<IllegalStateException> { client.request("io", buildJsonObject {}, "unsent-request") }
            process.release.countDown()
            client.finish()
            assertFalse(process.isAlive)
            assertEquals(1, process.closes.get(), "abandonとfinishは同じcloseを追跡する")
        } finally {
            process.release.countDown()
            finish?.get(5, TimeUnit.SECONDS)
            client.finish()
            executor.shutdown()
            check(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun `通常finishは一度だけ要求し仲介終了後は再送しない`() = withChild("normal") { client ->
        assertNotNull(client.request("status", buildJsonObject {}, "before-finish"))
        client.finish()
        assertFalse(client.isAvailable)
        client.finish()
        assertFailsWith<IllegalStateException> { client.request("io", buildJsonObject {}, "after-finish") }
    }

    @Test fun `処理中の要求が詰まってもabandonは要求monitorを待たず戻る`() {
        val process = BlockedProcess()
        val client = SshSupervisorClient(process, timeoutSeconds = 5)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val request = executor.submit<SupervisorFailure> {
                assertFailsWith<SupervisorFailure> { client.request("io", buildJsonObject {}, "blocked-request") }
            }
            assertTrue(process.writing.await(1, TimeUnit.SECONDS))
            executor.submit { client.abandon() }.get(1, TimeUnit.SECONDS)
            assertFalse(client.isAvailable)
            process.release.countDown()
            request.get(5, TimeUnit.SECONDS)
            client.finish()
            assertEquals(1, process.closes.get())
            assertFalse(process.isAlive)
        } finally {
            process.release.countDown()
            client.finish()
            executor.shutdown()
            check(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun `finish応答停止も終了全体の期限内で戻り同じclientで終了だけ再確認する`() = withChild("silence") { client ->
        val executor = Executors.newSingleThreadExecutor()
        try {
            val finish = executor.submit<Exception?> {
                try { client.finish(); null } catch (error: Exception) { error }
            }
            assertEquals("SSH仲介の終了が未確認です。", finish.get(3, TimeUnit.SECONDS)?.message)
            assertFalse(client.isAvailable)
            client.finish()
        } finally {
            executor.shutdown()
            check(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    /** writeとcloseが同じmonitorを使うpipe閉塞。解除は試験の所有者だけが行います。 */
    private class BlockedProcess : Process() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closes = AtomicInteger()
        val waits = AtomicInteger()
        private val ended = CountDownLatch(1)
        private val output = object : OutputStream() {
            @Synchronized override fun write(value: Int) { writing.countDown(); release.await() }
            @Synchronized override fun write(value: ByteArray, offset: Int, length: Int) { writing.countDown(); release.await() }
            @Synchronized override fun close() { closes.incrementAndGet(); ended.countDown() }
        }
        private val input = object : InputStream() {
            override fun read(): Int { ended.await(); return -1 }
        }
        override fun getOutputStream() = output
        override fun getInputStream() = input
        override fun getErrorStream() = InputStream.nullInputStream()
        override fun waitFor(): Int { ended.await(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean { waits.incrementAndGet(); return ended.await(timeout, unit) }
        override fun exitValue(): Int { check(!isAlive); return 0 }
        override fun isAlive() = ended.count > 0
        override fun destroy() = output.close()
    }

    private fun withChild(mode: String, action: (SshSupervisorClient) -> Unit) {
        val python = System.getenv("MANAGED_PYTHON")
        assumeTrue(python != null && Files.isRegularFile(Path.of(python)))
        val script = Files.createTempFile("manager-197-frame-", ".py")
        Files.writeString(script, """
            import json, sys
            mode=sys.argv[1]
            number=0
            while True:
                prefix=sys.stdin.buffer.read(4)
                if not prefix: break
                request=json.loads(sys.stdin.buffer.read(int.from_bytes(prefix,'big')))
                number+=1
                if mode=='eof': break
                if mode=='silence': continue
                if mode=='size':
                    sys.stdout.buffer.write((65537).to_bytes(4,'big')); sys.stdout.buffer.flush(); break
                if number==1 and mode in ('reject','unknown'):
                    response={'ok':False,'operationId':request['operationId'],'error':{'code':'TEST_REJECTED','rejectedBeforeEffect':mode=='reject'}}
                else:
                    response={'ok':True,'operationId':'old-request' if mode=='id' else request['operationId'],'result':{'echo':request['operationId']}}
                body=json.dumps(response).encode()
                sys.stdout.buffer.write(len(body).to_bytes(4,'big')+body); sys.stdout.buffer.flush()
        """.trimIndent())
        val process = ProcessBuilder(python, "-B", script.toString(), mode).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try { action(SshSupervisorClient(process, timeoutSeconds = 1)) }
        finally { process.outputStream.close(); check(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)); Files.delete(script) }
    }
}
