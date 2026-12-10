package io.github.sushiericworkspace.sushiericservermanager.editor.store

import io.github.sushiericworkspace.sushiericservermanager.editor.shop.ShopEditorStore
import io.github.sushiericworkspace.sushiericservermanager.feature.moneyhistory.HistorySource
import io.github.sushiericworkspace.sushiericdatamodel.data.core.ManagedData
import io.github.sushiericworkspace.sushiericdatamodel.database.host.HostAdapterRequest
import io.github.sushiericworkspace.sushiericdatamodel.database.host.HostDirectoryScope
import io.github.sushiericworkspace.sushiericdatamodel.database.run.PostgresRunBinding
import io.github.sushiericworkspace.sushiericservermanager.editor.service.EditorDocumentSource
import io.github.sushiericworkspace.sushiericservermanager.communication.database.PostgresHostReference

interface EditorDataStore {
    /** 通常Local/SSHの非秘密v2 context。Management/managedは各契約の確定後に接続します。 */
    val databaseReference: PostgresHostReference? get() = null
    /** 接続のI/O workerで受理済みDB操作をdrainした後に呼び、Hostの正常終了を確認します。 */
    fun closeDatabase() = Unit
    val kind: EditorDataStoreKind
    val shopProducts: ShopEditorStore? get() = null
    /** world結合済みDBの読取元。nullのローカルストアはコピー済みオフライン文書です。 */
    val historySource: HistorySource? get() = null
    val identity: String
    /** 文書保存元の固定識別。通信接続の可用性やrun識別とは独立します。 */
    val documentSource: EditorDocumentSource
        get() = when (kind) {
            EditorDataStoreKind.REMOTE -> error("リモートStoreには安定した論理保存元が必要です。")
            else -> EditorDocumentSource.Local
        }
    /** 既存ローカル原本のrootです。LOCAL Storeは取込元を明示します。 */
    val offlineDirectory: java.io.File? get() = null
    /** 画面のI/O結果を認証済み接続へ固定する識別子。再接続時には別の実体を返します。 */
    val connectionIdentity: Any get() = this
    /** 明示読戻しで、保存済み元商品要求だけをlookup接続へattachします。既定の接続は何もしません。 */
    fun prepareProductReconcile(request: HostAdapterRequest,
        binding: PostgresRunBinding?) = Unit
    /** 通信可用性を偽装せず、managedの元商品要求だけに許す照合能力です。 */
    fun canReconcileProduct(request: HostAdapterRequest,
        binding: PostgresRunBinding?): Boolean = false
    /** 書込後に未確定となった商品要求の元記録を保持し、新規操作を閉鎖します。既定の接続は何もしません。 */
    fun holdUnconfirmedProduct(request: HostAdapterRequest,
        binding: PostgresRunBinding?) = Unit
    val isAvailable: Boolean
    /** 接続生存の表示用状態です。新規I/Oの受付にはisAvailable/isWritableを使います。 */
    val isConnected: Boolean get() = isAvailable
    /** 接続と互換性の既存書込制限です。サーバーの比較書込能力は表しません。 */
    val isWritable: Boolean get() = isAvailable
    /** 選択した元記録とバックアップを書き換えずに照合結果だけを確認する接続です。 */
    val isLookupOnly: Boolean get() = false

    fun <T : ManagedData<T, *>> list(
        descriptor: EditorDataDescriptor<T>
    ): StoreResult<List<StoreResource>>

    fun <T : ManagedData<T, *>> load(
        descriptor: EditorDataDescriptor<T>,
        id: String
    ): StoreResult<T>

    fun <T : ManagedData<T, *>> save(
        descriptor: EditorDataDescriptor<T>,
        id: String,
        data: T
    ): StoreResult<Unit>

    /** 完全IDを維持したまま、同じディレクトリ内で葉名だけを変更します。 */
    fun <T : ManagedData<T, *>> rename(
        descriptor: EditorDataDescriptor<T>,
        oldId: String,
        newName: String
    ): StoreResult<Unit>

    fun <T : ManagedData<T, *>> delete(
        descriptor: EditorDataDescriptor<T>,
        id: String
    ): StoreResult<Unit>

    /** 空ディレクトリを含め、指定したディレクトリと不足している親を作成します。 */
    fun <T : ManagedData<T, *>> createDirectory(
        descriptor: EditorDataDescriptor<T>,
        directory: String
    ): StoreResult<Unit>

    /** 指定ディレクトリと配下のデータ・子ディレクトリを削除します。 */
    fun <T : ManagedData<T, *>> deleteDirectory(
        descriptor: EditorDataDescriptor<T>,
        directory: String
    ): StoreResult<Unit>

    /** 直下を表す空文字を除き、存在するディレクトリを完全ディレクトリIDで返します。 */
    fun <T : ManagedData<T, *>> listDirectories(
        descriptor: EditorDataDescriptor<T>
    ): StoreResult<List<String>>

    /** 明示全取得で指定ディレクトリの型付きmanifestを読み取ります。非対応Storeは空一覧を返します。 */
    fun <T : ManagedData<T, *>> readDirectoryManifests(
        descriptor: EditorDataDescriptor<T>,
        directories: List<String>
    ): StoreResult<List<HostDirectoryScope>> =
        if (descriptor.readProduct != null) shopProducts?.directoryManifests(directories) ?: StoreResult.Success(emptyList())
        else StoreResult.Success(emptyList())

    /** データの葉名を維持したまま別ディレクトリへ移動し、変更後の完全IDを返します。 */
    fun <T : ManagedData<T, *>> move(
        descriptor: EditorDataDescriptor<T>,
        id: String,
        targetDirectory: String
    ): StoreResult<String>

    /**
     * 基準ディレクトリからの相対パスにあるファイルを、テキストとして読み込みます。
     *
     * 解析や変換は行わず、UTF-8の文字列として返します。
     *
     * @param relativePath 基準ディレクトリからの相対パス（区切りは`/`）。
     */
    fun readText(relativePath: String): StoreResult<String>

    /**
     * サーバー実行ディレクトリからの相対パスをUTF-8で読み込みます。
     * ローカルストアでは、オフラインデータの基準ディレクトリに置いたコピーを読み込みます。
     */
    fun readServerText(relativePath: String): StoreResult<String> = readText(relativePath)

    /**
     * 基準ディレクトリからの相対パスへ、テキストをそのまま保存します。
     *
     * 整形や変換は行わず、UTF-8で書き込みます。親ディレクトリがなければ作成します。
     *
     * @param relativePath 基準ディレクトリからの相対パス（区切りは`/`）。
     * @param text 保存する内容。
     */
    fun writeText(relativePath: String, text: String): StoreResult<Unit>

    /** 相対パス直下の項目を列挙します。存在しないディレクトリは空一覧として返します。 */
    fun listPath(relativePath: String): StoreResult<List<StorePathEntry>> =
        StoreResult.Failure(StoreError(StoreErrorCode.UNSUPPORTED_FORMAT, relativePath))
}
