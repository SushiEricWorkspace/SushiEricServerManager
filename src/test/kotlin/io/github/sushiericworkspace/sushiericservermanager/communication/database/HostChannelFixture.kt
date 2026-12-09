package io.github.sushiericworkspace.sushiericservermanager.communication.database

import io.github.sushiericworkspace.sushiericdatamodel.database.host.*
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.connection.channel.Channel
import net.schmizz.sshj.connection.channel.ChannelInputStream
import net.schmizz.sshj.connection.channel.Window
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.transport.Transport
import org.mockito.Mockito.any
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Objects
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal fun postgresReference() = PostgresHostReference(
    shop = io.github.sushiericworkspace.sushiericdatamodel.database.run.PostgresRunShopBinding("/approved/shop_data", "fixture-shop"),
    runState = requireNotNull(PostgresHostTransportTest::class.java.getResource("/postgres-port-run-saved.json")).readText(),
    javaExecutable = "/fixed/java", runtimeDirectory = "/fixed/host", settingsFile = "/protected/host.json")

/** stream上の実frameを復号し、テスト側が指定したHost応答だけを返します。 */
internal class HostChannelFixture(
    val reference: PostgresHostReference = postgresReference(),
    private val blockOnZeroLengthRead: Boolean = false,
    private val overrideResponse: (PostgresWriterCommand) -> PostgresWriterResponse? = { null }
) : HostChannel {
    val commands = mutableListOf<PostgresWriterCommand>()
    private val bufferLock = ReentrantLock()
    private val bufferReady = bufferLock.newCondition()
    private val incoming = ArrayDeque<Int>()
    private var session: String? = null
    private var hash = reference.status.sha256
    private var revision = reference.status.state.stateRevision
    var exit = 0
    var eof = false
    var closed = false
    override val error = ByteArrayInputStream(byteArrayOf())
    override val input = object : InputStream() {
        override fun read(): Int = bufferLock.withLock {
            while (incoming.isEmpty()) {
                if (eof) return -1
                bufferReady.await()
            }
            incoming.removeFirst()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            Objects.checkFromIndexSize(off, len, b.size)
            if (len == 0) {
                if (blockOnZeroLengthRead) {
                    bufferLock.withLock {
                        while (incoming.isEmpty() && !eof) {
                            bufferReady.await()
                        }
                    }
                }
                return 0
            }
            return super.read(b, off, len)
        }
    }
    override val output = object : ByteArrayOutputStream() {
        override fun flush() {
            val bytes = toByteArray()
            if (bytes.isEmpty()) return
            reset()
            val command = PostgresWriterCodec.decodeRequest(requireNotNull(
                PostgresWriterCodec.readFrame(ByteArrayInputStream(bytes)))).command
            commands += command
            val response = overrideResponse(command) ?: when (command) {
                is PostgresWriterCommand.Open -> {
                    session = command.sessionUuid
                    PostgresWriterResponse(status = PostgresWriterStatus.OPENED, sessionUuid = session,
                        runSha256 = hash, stateRevision = revision)
                }
                is PostgresWriterCommand.Read -> PostgresWriterResponse(status = PostgresWriterStatus.READ,
                    sessionUuid = session, requestId = command.request.requestId, runSha256 = hash,
                    stateRevision = revision, result = when (val action = command.request.action) {
                        HostAdapterAction.HistoryStart -> HostAdapterResult.Snapshot(HostHistorySnapshot(7, listOf(3)))
                        is HostAdapterAction.HistoryPage -> {
                            require(action.snapshot == HostHistorySnapshot(7, listOf(3)))
                            HostAdapterResult.History(emptyList())
                        }
                        is HostAdapterAction.Products -> HostAdapterResult.Products(emptyList())
                        else -> error("未指定の読取です。")
                    })
                is PostgresWriterCommand.Edit -> {
                    revision += 2
                    hash = "d".repeat(64)
                    PostgresWriterResponse(status = PostgresWriterStatus.SAVED, sessionUuid = session,
                        requestId = command.request.requestId, runSha256 = hash, stateRevision = revision)
                }
                PostgresWriterCommand.Close -> PostgresWriterResponse(status = PostgresWriterStatus.CLOSED,
                    sessionUuid = session)
            }
            val frame = ByteArrayOutputStream()
            PostgresWriterCodec.writeFrame(frame, PostgresWriterCodec.encodeResponse(response))
            bufferLock.withLock {
                frame.toByteArray().forEach { incoming.addLast(it.toInt() and 255) }
                bufferReady.signalAll()
            }
        }
        override fun close() {
            bufferLock.withLock {
                eof = true
                bufferReady.signalAll()
            }
        }
    }
    override fun awaitExit(timeoutMillis: Long) = exit
    override fun close() { output.close(); closed = true }
}

internal fun stubSshRunState(client: SSHClient, reference: PostgresHostReference) {
    val sftp = mock(SFTPClient::class.java)
    val file = mock(RemoteFile::class.java)
    val bytes = reference.runState.encodeToByteArray()
    `when`(client.newSFTPClient()).thenReturn(sftp)
    `when`(sftp.open(reference.runStatePath().replace('\\', '/'))).thenReturn(file)
    `when`(file.read(anyLong(), any(ByteArray::class.java), anyInt(), anyInt())).thenAnswer { call ->
        val offset = call.getArgument<Long>(0).toInt()
        if (offset >= bytes.size) -1 else {
            val target = call.getArgument<ByteArray>(1)
            val start = call.getArgument<Int>(2)
            val length = minOf(call.getArgument<Int>(3), bytes.size - offset)
            bytes.copyInto(target, start, offset, offset + length)
            length
        }
    }
}

internal fun createRealChannelInputStream(): ChannelInputStream {
    val channel = mock(Channel::class.java)
    val transport = mock(Transport::class.java)
    `when`(channel.loggerFactory).thenReturn(LoggerFactory.DEFAULT)
    `when`(channel.localMaxPacketSize).thenReturn(32_768)
    `when`(transport.config).thenReturn(DefaultConfig())
    val window = Window.Local(1024L * 1024L, 32_768, LoggerFactory.DEFAULT)
    return ChannelInputStream(channel, transport, window)
}
