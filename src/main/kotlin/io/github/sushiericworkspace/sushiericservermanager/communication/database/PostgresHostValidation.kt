package io.github.sushiericworkspace.sushiericservermanager.communication.database

import io.github.sushiericworkspace.sushiericdatamodel.database.host.*

/** 通常Hostと管理仲介に共通する正式応答の相関・期待点検証。通信や再送は行いません。 */
object PostgresHostValidation {
    private val SHA256 = Regex("[0-9a-f]{64}")

    fun result(response: PostgresWriterResponse, request: HostAdapterRequest, session: String,
               runSha256: String, revision: Long): HostAdapterResponse {
        require(response.version == 1 && response.sessionUuid == session && response.requestId == request.requestId)
        val edit = request.action is HostAdapterAction.Edit
        require(response.status == if (edit) PostgresWriterStatus.SAVED else PostgresWriterStatus.READ)
        require(requireNotNull(response.runSha256).matches(SHA256))
        val next = requireNotNull(response.stateRevision)
        require(if (edit) next > revision else next == revision && response.runSha256 == runSha256)
        val result = if (edit) HostAdapterResult.Edited(emptyList()) else requireNotNull(response.result).also {
            when (val action = request.action) {
                is HostAdapterAction.Products -> require(it is HostAdapterResult.Products)
                is HostAdapterAction.DirectoryManifests -> {
                    require(it is HostAdapterResult.DirectoryManifests)
                    val expected = action.ids.toSet()
                    require(expected.size == action.ids.size && it.scopes.size == expected.size &&
                        it.scopes.map { scope -> scope.id }.toSet() == expected &&
                        it.scopes.all { scope -> SHA256.matches(scope.manifestSha256) })
                }
                is HostAdapterAction.HistoryStart -> require(it is HostAdapterResult.Snapshot)
                is HostAdapterAction.HistoryPage -> require(it is HostAdapterResult.History)
                is HostAdapterAction.HistoryNames -> require(it is HostAdapterResult.Names)
                is HostAdapterAction.Edit -> error("編集要求は読取経路で扱えません")
            }
        }
        return HostAdapterResponse(requestId = request.requestId, status = HostAdapterStatus.SUCCESS, result = result)
    }

    /** COMPLETEの全終端証拠を確認します。正常化や新しい編集の許可は返しません。 */
    fun lookup(response: PostgresOfflineLookupResponse, request: HostAdapterRequest): HostAdapterResponse {
        require(request.action is HostAdapterAction.Edit && response.requestId == request.requestId &&
            response.requestSha256 == PostgresOfflineLookupCodec.requestHash(request))
        if (response.outcome == PostgresOfflineLookupOutcome.COMPLETE) {
            return HostAdapterResponse(requestId = request.requestId, status = HostAdapterStatus.SUCCESS,
                result = HostAdapterResult.Edited(response.transactionIds))
        }
        return HostAdapterResponse(requestId = request.requestId, status = HostAdapterStatus.UNKNOWN, code = response.outcome.name)
    }
}
