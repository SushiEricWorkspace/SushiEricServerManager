package io.github.sushiericworkspace.sushiericservermanager.editor.shop

import io.github.sushiericworkspace.sushiericdatamodel.database.host.*
import io.github.sushiericworkspace.sushiericservermanager.communication.database.*
import io.github.sushiericworkspace.sushiericservermanager.config.RemoteOperatingSystem
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import org.mockito.Mockito.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.assertTimeoutPreemptively
import kotlin.test.*

class SshShopTransportTest {
    @Test fun `timeoutはstdinをEOFにしchannelとworkerを終了して新しいHを起動しない`() {
        val reference = postgresReference()
        val client = mock(SSHClient::class.java)
        stubSshRunState(client, reference)
        val session = mock(Session::class.java)
        val command = mock(Session.Command::class.java)
        `when`(client.isConnected).thenReturn(true)
        `when`(client.startSession()).thenReturn(session)
        `when`(session.exec(anyString())).thenReturn(command)
        var eof = false
        `when`(command.outputStream).thenReturn(object : ByteArrayOutputStream() {
            override fun close() { eof = true }
        })
        `when`(command.errorStream).thenReturn(ByteArrayInputStream(byteArrayOf()))
        val stopped = CountDownLatch(1)
        `when`(command.inputStream).thenReturn(object : InputStream() {
            override fun read(): Int = try { CountDownLatch(1).await(); -1 } finally { stopped.countDown() }
        })
        `when`(command.exitStatus).thenReturn(0)
        val transport = SshShopTransport({ client }, reference, RemoteOperatingSystem.UBUNTU_SERVER, 30)
        val request = HostAdapterRequest(requestId = UUID.randomUUID().toString(),
            worldUuid = reference.status.state.binding.worldUuid, action = HostAdapterAction.Edit(emptyList()))
        assertFails { transport.execute(request) }
        assertTrue(stopped.await(1, TimeUnit.SECONDS))
        assertTrue(eof)
        assertFails { transport.execute(request) }
        verify(client, times(1)).startSession()
        verify(command).close()
        verify(session).close()
    }

    @Test fun `Windows shell展開と相対配置はCLI起動前に拒否する`() {
        val client = mock(SSHClient::class.java)
        `when`(client.isConnected).thenReturn(true)
        for (reference in listOf(
            postgresReference().copy(javaExecutable = "C:/java%OTHER%/java.exe", runtimeDirectory = "C:/host",
                settingsFile = "C:/protected/settings.json"),
            postgresReference().copy(javaExecutable = "java.exe"))) {
            assertFails { sshHostChannel(client, reference, RemoteOperatingSystem.WINDOWS, false) }
        }
        verify(client, never()).startSession()
    }

    @Test fun `実sshj ChannelInputStreamは未ラップでlen=0読取にブロックしguardZeroLengthReadで即座にフレーム復号できる`() {
        val reference = postgresReference()
        val expected = PostgresWriterResponse(
            status = PostgresWriterStatus.OPENED,
            sessionUuid = UUID.randomUUID().toString(),
            runSha256 = reference.status.sha256,
            stateRevision = reference.status.state.stateRevision
        )
        val frameBytes = ByteArrayOutputStream().also {
            PostgresWriterCodec.writeFrame(it, PostgresWriterCodec.encodeResponse(expected))
        }.toByteArray()

        val executor = Executors.newSingleThreadExecutor { Thread(it, "sshj-channel-test").apply { isDaemon = true } }
        try {
            val unwrapped = createRealChannelInputStream()
            unwrapped.receive(frameBytes, 0, frameBytes.size)
            val blocked = executor.submit<ByteArray?> {
                PostgresWriterCodec.readFrame(unwrapped)
            }
            assertFailsWith<TimeoutException> { blocked.get(200, TimeUnit.MILLISECONDS) }
            blocked.cancel(true)
            unwrapped.eof()

            val wrapped = createRealChannelInputStream()
            wrapped.receive(frameBytes, 0, frameBytes.size)
            val guarded = guardZeroLengthRead(wrapped)
            assertTimeoutPreemptively(Duration.ofSeconds(5)) {
                assertTrue(guarded.available() > 0)
                assertEquals(0, guarded.read(ByteArray(1), 0, 0))
                val decoded = PostgresWriterCodec.decodeResponse(requireNotNull(PostgresWriterCodec.readFrame(guarded)))
                assertEquals(expected, decoded)
                assertEquals(0, guarded.read(ByteArray(1), 0, 0))
            }
            assertEquals(0, guarded.read(ByteArray(2), 2, 0))
            assertFailsWith<IndexOutOfBoundsException> { guarded.read(ByteArray(2), -1, 0) }
            assertFailsWith<IndexOutOfBoundsException> { guarded.read(ByteArray(2), 0, -1) }
            assertFailsWith<IndexOutOfBoundsException> { guarded.read(ByteArray(2), 1, 2) }
            assertFailsWith<IndexOutOfBoundsException> { guarded.read(ByteArray(2), 3, 0) }
            guarded.close()
            assertEquals(-1, guarded.read())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun `len=0でブロックするストリーム上でSshShopTransportがOpenからRead・Edit・Read・Closeまで完走する`() {
        val reference = postgresReference()
        val fixture = HostChannelFixture(reference, blockOnZeroLengthRead = true)
        val client = mock(SSHClient::class.java)
        stubSshRunState(client, reference)
        val session = mock(Session::class.java)
        val command = mock(Session.Command::class.java)
        `when`(client.isConnected).thenReturn(true)
        `when`(client.startSession()).thenReturn(session)
        `when`(session.exec(anyString())).thenReturn(command)
        `when`(command.inputStream).thenReturn(fixture.input)
        `when`(command.outputStream).thenReturn(fixture.output)
        `when`(command.errorStream).thenReturn(fixture.error)
        `when`(command.exitStatus).thenReturn(0)

        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            val transport = SshShopTransport({ client }, reference, RemoteOperatingSystem.UBUNTU_SERVER, 2_000)
            val readReq = HostAdapterRequest(
                requestId = UUID.randomUUID().toString(),
                worldUuid = reference.status.state.binding.worldUuid,
                action = HostAdapterAction.Products(emptyList())
            )
            assertIs<HostAdapterResult.Products>(transport.execute(readReq).result)
            val editReq = readReq.copy(requestId = UUID.randomUUID().toString(), action = HostAdapterAction.Edit(emptyList()))
            assertEquals(HostAdapterStatus.SUCCESS, transport.execute(editReq).status)
            assertIs<HostAdapterResult.Products>(transport.execute(readReq.copy(requestId = UUID.randomUUID().toString())).result)
            transport.close()
        }
        assertEquals(1, fixture.commands.count { it is PostgresWriterCommand.Open })
        assertEquals(2, fixture.commands.count { it is PostgresWriterCommand.Read })
        assertEquals(1, fixture.commands.count { it is PostgresWriterCommand.Edit })
        assertIs<PostgresWriterCommand.Close>(fixture.commands.last())
        assertTrue(fixture.eof)
        verify(command).close()
        verify(session).close()
    }

    @Test fun `len=0でブロックするストリームと16384バイト超応答でreconcileがデッドロックせず完了する`() {
        val reference = postgresReference()
        val request = HostAdapterRequest(
            requestId = UUID.randomUUID().toString(),
            worldUuid = reference.status.state.binding.worldUuid,
            action = HostAdapterAction.Edit(emptyList())
        )
        var writerSessionUuid: String? = null
        val writerFixture = HostChannelFixture(reference, blockOnZeroLengthRead = true) { command ->
            if (command is PostgresWriterCommand.Open) writerSessionUuid = command.sessionUuid
            if (command is PostgresWriterCommand.Edit) {
                PostgresWriterResponse(
                    status = PostgresWriterStatus.UNKNOWN,
                    sessionUuid = writerSessionUuid,
                    requestId = command.request.requestId
                )
            } else null
        }

        val realLookupInput = createRealChannelInputStream()
        val responseBytes = PostgresOfflineLookupCodec.encodeResponse(
            PostgresOfflineLookupResponse(
                outcome = PostgresOfflineLookupOutcome.COMPLETE,
                requestId = request.requestId,
                requestSha256 = PostgresOfflineLookupCodec.requestHash(request),
                runSha256 = reference.status.sha256,
                transactionIds = List(4000) { it.toLong() + 1L }
            )
        )
        assertTrue(responseBytes.size > 16_384)
        val firstChunkSize = 8192
        val lookupInput = object : InputStream() {
            private var totalRead = 0
            private var restEnqueued = false
            private fun enqueueRestIfNeeded() {
                if (!restEnqueued && totalRead >= firstChunkSize) {
                    restEnqueued = true
                    realLookupInput.receive(responseBytes, firstChunkSize, responseBytes.size - firstChunkSize)
                    realLookupInput.eof()
                }
            }
            override fun read(): Int {
                enqueueRestIfNeeded()
                return realLookupInput.read().also { if (it >= 0) totalRead++ }
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len > 0) enqueueRestIfNeeded()
                return realLookupInput.read(b, off, len).also { if (it > 0) totalRead += it }
            }
            override fun available(): Int = realLookupInput.available()
            override fun close() = realLookupInput.close()
        }
        val lookupOutput = object : ByteArrayOutputStream() {
            private var closed = false
            override fun close() {
                if (closed) return
                closed = true
                // 先頭8,192バイトのみ投入してEOF未到達とし、readNBytesのlen=0境界を通過後に残余を投入する
                realLookupInput.receive(responseBytes, 0, firstChunkSize)
            }
        }

        val client = mock(SSHClient::class.java)
        stubSshRunState(client, reference)
        val writerSession = mock(Session::class.java)
        val writerCommand = mock(Session.Command::class.java)
        val lookupSession = mock(Session::class.java)
        val lookupCommand = mock(Session.Command::class.java)
        `when`(client.isConnected).thenReturn(true)
        `when`(client.startSession()).thenReturn(writerSession, lookupSession)
        `when`(writerSession.exec(anyString())).thenReturn(writerCommand)
        `when`(writerCommand.inputStream).thenReturn(writerFixture.input)
        `when`(writerCommand.outputStream).thenReturn(writerFixture.output)
        `when`(writerCommand.errorStream).thenReturn(writerFixture.error)
        `when`(writerCommand.exitStatus).thenReturn(0)

        `when`(lookupSession.exec(anyString())).thenReturn(lookupCommand)
        `when`(lookupCommand.inputStream).thenReturn(lookupInput)
        `when`(lookupCommand.outputStream).thenReturn(lookupOutput)
        `when`(lookupCommand.errorStream).thenReturn(ByteArrayInputStream(byteArrayOf()))
        `when`(lookupCommand.exitStatus).thenReturn(0)

        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            val transport = SshShopTransport({ client }, reference, RemoteOperatingSystem.UBUNTU_SERVER, 2_000)
            assertFailsWith<IllegalArgumentException> { transport.execute(request) }
            assertEquals(listOf(PostgresWriterCommand.Open::class, PostgresWriterCommand.Edit::class),
                writerFixture.commands.map { it::class })
            val reconciled = transport.reconcile(request)
            assertEquals(HostAdapterStatus.SUCCESS, reconciled.status)
            transport.close()
        }
        verify(lookupCommand).close()
        verify(lookupSession).close()
    }
}
