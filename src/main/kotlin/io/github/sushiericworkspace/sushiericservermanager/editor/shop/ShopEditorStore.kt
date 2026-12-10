package io.github.sushiericworkspace.sushiericservermanager.editor.shop

import io.github.sushiericworkspace.sushiericdatamodel.data.core.identity.PublicId
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.ItemInternalId
import io.github.sushiericworkspace.sushiericdatamodel.data.shop.model.ShopProductStock
import io.github.sushiericworkspace.sushiericdatamodel.data.shop.model.mutable.MutableShopProductData
import io.github.sushiericworkspace.sushiericdatamodel.database.host.*
import io.github.sushiericworkspace.sushiericdatamodel.database.run.PostgresRunBinding
import io.github.sushiericworkspace.sushiericservermanager.editor.store.*

/** 接続のI/Oキューで使用し、画面確認に使った最新の定義hashを保存要求まで保持します。 */
class ShopEditorStore(private val session: ShopSaveSession, private val writable: () -> Boolean = { true },
    private val canReconcileOriginal: ((HostAdapterRequest) -> Boolean)? = null,
    private val completeOriginal: (HostAdapterRequest) -> Boolean = { false },
    private val lookupReconcile: ((HostAdapterRequest) -> HostAdapterResponse)? = null) {
    fun close() = session.close()
    internal fun historySource() = session.historySource()
    internal val databaseBinding get() = session.databaseBinding()
    private val snapshots = mutableMapOf<String, HostProductRead>()

    internal fun prepareUpload(edit: HostAdapterAction.Edit): HostAdapterRequest {
        check(writable()) { "この接続は読取専用です。" }
        return session.prepare(edit)
    }

    internal fun upload(request: HostAdapterRequest, reconcile: Boolean = false,
        binding: PostgresRunBinding? = null): StoreResult<Unit> = try {
        check(if (reconcile) canReconcileOriginal?.invoke(request) ?: writable() else writable()) { "この接続は読取専用です。" }
        require(binding == databaseBinding) { "商品要求のDB/world/generationが接続先と一致しません。再確認してください。" }
        val response = if (reconcile) {
            lookupReconcile?.let { direct ->
                direct(request).also {
                    require(it.requestId == request.requestId && it.version == 1)
                    require(it.status != HostAdapterStatus.SUCCESS || it.result is HostAdapterResult.Edited)
                    require(it.status != HostAdapterStatus.SUCCESS || !it.rejectedBeforeEffect)
                }
            } ?: session.reconcile(request)
        } else session.execute(request)
        if (response.status == HostAdapterStatus.SUCCESS && response.result is HostAdapterResult.Edited)
            StoreResult.Success(Unit)
        else failure(request.requestId, response)
    } catch (error: Exception) {
        StoreResult.Failure(StoreError(StoreErrorCode.PENDING_REVIEW, request.requestId, error.message, error))
    }

    /** managedの正式COMPLETEに限る元要求の確認証拠。通常読込のSUCCESSには付与しません。 */
    fun confirmedOriginal(request: HostAdapterRequest, binding: PostgresRunBinding?): Boolean =
        binding == databaseBinding && completeOriginal(request)

    fun load(id: String): StoreResult<HostProductRead> = try {
        val response = session.read(listOf(id))
        val products = response.result as? HostAdapterResult.Products
        if (response.status != HostAdapterStatus.SUCCESS || products == null) failure(id, response)
        else {
            val product = products.products.single { it.id == id }
            snapshots[id] = product
            StoreResult.Success(product)
        }
    } catch (failure: Exception) {
        StoreResult.Failure(StoreError(StoreErrorCode.IO_ERROR, id, cause = failure))
    }

    /** 同じI/O工程で読んだ不変snapshotを保存確認へ渡します。 */
    fun snapshot(id: String): HostProductRead? = snapshots[id]

    /** 指定ディレクトリの型付きmanifestを読み取り、応答のscopeとSHA-256の相関を検証します。 */
    fun directoryManifests(ids: List<String>): StoreResult<List<HostDirectoryScope>> {
        val requested = ids.distinct().sorted()
        if (requested.isEmpty()) return StoreResult.Success(emptyList())
        requested.firstOrNull { it.length > 256 || !PublicId.isValidFull(it) }?.let { invalid ->
            return StoreResult.Failure(StoreError(StoreErrorCode.INVALID_ID, invalid))
        }
        return try {
            val collected = mutableListOf<HostDirectoryScope>()
            for (chunk in requested.chunked(32)) {
                val response = session.readDirectoryManifests(chunk)
                val result = response.result as? HostAdapterResult.DirectoryManifests
                if (response.status != HostAdapterStatus.SUCCESS || result == null) {
                    return failure(chunk.joinToString(","), response)
                }
                val scopes = result.scopes
                require(scopes.size == chunk.size && scopes.map { it.id }.toSet() == chunk.toSet() &&
                    scopes.all { SHA256.matches(it.manifestSha256) }) {
                    "ディレクトリmanifest応答の相関が一致しません。"
                }
                collected += scopes.sortedBy { it.id }
            }
            StoreResult.Success(collected)
        } catch (failure: Exception) {
            StoreResult.Failure(StoreError(StoreErrorCode.IO_ERROR, requested.joinToString(","), failure.message, failure))
        }
    }

    /** 新規登録と複製は編集値を初期在庫として明示します。既存商品には読取baselineが必須です。 */
    fun save(data: MutableShopProductData, baseline: HostProductRead?): StoreResult<Unit> {
        return edit(data.id) {
            requireValid(data)
            val change = if (baseline == null) ShopSavePlan.register(data, null)
            else {
                requireBaseline(data, baseline)
                ShopSavePlan.save(baseline, data)
            }
            HostAdapterAction.Edit(listOf(change))
        }
    }

    fun delete(baseline: HostProductRead): StoreResult<Unit> = edit(baseline.id) {
        HostAdapterAction.Edit(listOf(ShopSavePlan.delete(baseline)))
    }

    /** 改名後の保存失敗をSFTPの逆改名で補償せず、Save+DeleteをD3の一つの親要求にします。 */
    fun relocate(baseline: HostProductRead, data: MutableShopProductData): StoreResult<Unit> = edit(baseline.id) {
        requireValid(data)
        requireBaseline(data, baseline)
        ShopSavePlan.relocate(baseline, data, null)
    }

    fun move(baseline: HostProductRead, targetId: String): StoreResult<Unit> = edit(baseline.id) {
        HostAdapterAction.Edit(listOf(ShopSavePlan.move(baseline, targetId, null)))
    }

    /** UIで元要求を確認してから呼びます。新IDの再試行には変換しません。 */
    fun reconcile(): HostAdapterResponse {
        check(lookupReconcile == null) { "照合専用接続では保存待ち記録の照合ではなく元要求を指定して照合してください。" }
        val originalGuard = canReconcileOriginal
        check(if (originalGuard == null) writable() else originalGuard(requireNotNull(session.pending()))) {
            "元要求を照合できません。"
        }
        return session.reconcile()
    }

    private fun requireValid(data: MutableShopProductData) {
        require(EditorDataDescriptors.shop.isValidId(data.id)) { "商品IDが不正です。" }
        require(EditorDataDescriptors.shop.validate(data, emptySet()).none { it.isError }) { "商品入力を確認してください。" }
    }

    private fun requireBaseline(data: MutableShopProductData, baseline: HostProductRead) {
        val expected = baseline.stock?.let { ShopProductStock.Current(it.quantity, it.revision) }
            ?: ShopProductStock.Uninitialized
        require(data.stockBaseline == expected) { "在庫の読取基準が変わりました。再読込して競合を確認してください。" }
    }

    private fun edit(id: String, plan: () -> HostAdapterAction.Edit): StoreResult<Unit> = try {
        check(writable()) { "この接続は読取専用です。" }
        val edit = plan()
        val response = session.execute(edit)
        if (response.status == HostAdapterStatus.SUCCESS && response.result is HostAdapterResult.Edited) {
            edit.products.forEach { change ->
                when (change) {
                    is HostProductChange.Save -> snapshots.remove(change.id)
                    is HostProductChange.Delete -> snapshots.remove(change.id)
                    is HostProductChange.Move -> { snapshots.remove(change.sourceId); snapshots.remove(change.targetId) }
                    is HostProductChange.Copy -> snapshots.remove(change.targetId)
                }
            }
            StoreResult.Success(Unit)
        } else failure(id, response)
    } catch (failure: Exception) {
        StoreResult.Failure(StoreError(
            if (session.hasPending()) StoreErrorCode.PENDING_REVIEW else StoreErrorCode.CONFLICT,
            id, failure.message, failure))
    }

    private fun failure(id: String, response: HostAdapterResponse): StoreResult.Failure =
        StoreResult.Failure(StoreError(
            if (response.status == HostAdapterStatus.REJECTED && response.rejectedBeforeEffect)
                StoreErrorCode.CONFLICT else StoreErrorCode.PENDING_REVIEW,
            id, response.message ?: response.code))

    companion object {
        private val SHA256 = Regex("[0-9a-f]{64}")

        fun mutable(product: HostProductRead): MutableShopProductData = MutableShopProductData(
            product.id, ItemInternalId(product.definition.itemInternalId), product.definition.purchasePrice,
            product.definition.salePrice, product.stock?.quantity, product.definition.increaseStockOnSale,
            product.definition.displayOrder,
            stockBaseline = product.stock?.let { ShopProductStock.Current(it.quantity, it.revision) }
                ?: ShopProductStock.Uninitialized
        )
    }
}
