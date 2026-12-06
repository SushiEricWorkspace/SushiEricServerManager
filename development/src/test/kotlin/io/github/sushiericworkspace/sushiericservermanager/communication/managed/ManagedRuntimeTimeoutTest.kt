package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class ManagedRuntimeTimeoutTest {
    @Test fun `起動と停止のpayloadとCLI期限を別々に送りIPCに応答確定の余裕を残す`() = withCli { client, root ->
        val observed = linkedMapOf<String, JsonObject>()
        val lease = lease(SupervisorClient { command, payload, operation ->
            client.request(command, payload, operation).also {
                if (command in setOf("start", "stop")) observed[command] = it
            }
        })
        try {
            lease.runtime("start")
            lease.runtime("stop")
            for ((command, requestTimeout, ipcTimeout) in listOf(Triple("start", 300, 360), Triple("stop", 120, 180))) {
                val response = observed.getValue(command)
                assertEquals(requestTimeout, response.getValue("payloadTimeout").jsonPrimitive.int, command)
                assertEquals(ipcTimeout, response.getValue("ipcTimeout").jsonPrimitive.int, command)
                assertTrue(response.getValue("ipcTimeout").jsonPrimitive.int > response.getValue("payloadTimeout").jsonPrimitive.int, command)
            }
            assertEquals(listOf("start", "stop"), Files.readAllLines(root.resolve("calls.txt")))
            assertEquals(ManagedLease.State.ACTIVE, lease.state)
        } finally { lease.abort() }
    }

    @Test fun `起動期限拒否を保全しその後readyになっても同じ貸出で再送しない`() = withCli { client, root ->
        Files.writeString(root.resolve("reply-mode"), "timeout")
        val lease = lease(client)
        val original = lease.token
        try {
            assertEquals("START_TIMEOUT", assertFailsWith<SupervisorFailure> { lease.runtime("start") }.code)
            assertEquals(ManagedLease.State.UNKNOWN, lease.state)
            assertEquals(original, lease.token)
            Files.writeString(root.resolve("reply-mode"), "ready")
            assertFailsWith<IllegalStateException> { lease.runtime("start") }
            assertEquals(listOf("start"), Files.readAllLines(root.resolve("calls.txt")))
        } finally { lease.abort() }
    }

    private fun lease(client: SupervisorClient) = ManagedLease(
        ManagedLease.Source.MANAGER, "test-owner", client,
        buildJsonObject { put("instanceId", "persistent-01"); put("leaseId", "test-lease"); put("epoch", 1); put("expectedGeneration", "generation-1") },
        System.currentTimeMillis() / 1000.0 + 3600, null, { _, _, _, _ -> })

    private fun withCli(action: (CliSupervisorClient, Path) -> Unit) = ManagedConnectionServiceTest.withFixture { profile, root ->
        val cli = root.resolve("runtime-cli.py")
        Files.writeString(cli, """
            import json, sys, time
            from pathlib import Path
            root=Path(__file__).parent
            command=sys.argv[1]
            payload=json.load(sys.stdin)
            operation=sys.argv[sys.argv.index('--operation-id')+1]
            ipc=int(sys.argv[sys.argv.index('--timeout-seconds')+1])
            result=dict(instanceId=payload['instanceId'],generation=payload['expectedGeneration'])
            if command=='lease-check':
                result.update(owner=payload['owner'],epoch=payload['epoch'],expiresAt=time.time()+3600,
                              generationBound=True,state='LEASED_STOPPED')
            else:
                with (root/'calls.txt').open('a',encoding='utf-8') as calls: calls.write(command+'\n')
                if command=='start' and (root/'reply-mode').exists() and (root/'reply-mode').read_text()=='timeout':
                    print(json.dumps(dict(ok=False,operationId=operation,error=dict(code='START_TIMEOUT'))))
                    raise SystemExit(1)
                result.update(payloadTimeout=payload['timeoutSeconds'],ipcTimeout=ipc)
                if command=='start': result['running']=True
                elif command=='stop':
                    result.update(runtimeStopped=True,modSaveCompleted=True,jvmAndChildrenExited=True,exitCode=0)
                else: raise AssertionError(command)
            print(json.dumps(dict(ok=True,operationId=operation,result=result)))
        """.trimIndent())
        action(CliSupervisorClient(profile.root, profile.python, cli), root)
    }
}
