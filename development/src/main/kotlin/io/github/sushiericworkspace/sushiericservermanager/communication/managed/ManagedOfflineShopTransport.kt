package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import io.github.sushiericworkspace.sushiericdatamodel.database.host.HostAdapterRequest
import io.github.sushiericworkspace.sushiericdatamodel.database.host.HostAdapterResponse
import io.github.sushiericworkspace.sushiericservermanager.editor.shop.ShopTransport

/** Pの固定Hだけへ型付き要求を渡します。reconcileは元bytesのread-only lookup専用です。 */
class ManagedOfflineShopTransport(private val session: ManagedSession,
    private val reconnect: () -> SupervisorClient = { session.profile.freshClient() }) : ShopTransport {
    private val offline get() = requireNotNull(session.offline)
    override fun databaseBinding() = offline.databaseBinding
    override fun worldUuid() = offline.databaseBinding.worldUuid
    override fun execute(request: HostAdapterRequest): HostAdapterResponse {
        check(session.state == ManagedSession.State.OPEN && session.compatibilityWritable && offline.isAcceptingNew())
        return offline.execute(request)
    }
    override fun reconcile(request: HostAdapterRequest) = offline.reconcile(request)
    override fun close() = offline.close()
    fun canExecuteNew() = session.state == ManagedSession.State.OPEN && session.compatibilityWritable && offline.canExecuteNew()
    fun holdUnconfirmed(request: HostAdapterRequest) = offline.holdUnconfirmed(request)
    fun canReconcileOriginal(request: HostAdapterRequest) = offline.canReconcileOriginal(request)
    fun confirmed(request: HostAdapterRequest) = offline.confirmed(request)
    /** 元IDの保持応答・資源状態を確認するだけで、編集の再送は行いません。 */
    fun checkOriginal(request: HostAdapterRequest) = offline.checkOriginal(request)
    fun attachLookup(request: HostAdapterRequest) {
        if (offline.lookupOnly && offline.canReconcileOriginal(request)) return
        offline.attachLookup(request, reconnect)
    }
}
