package io.github.sushiericworkspace.sushiericservermanager.editor.service

import io.github.sushiericworkspace.sushiericdatamodel.data.core.ManagedData
import io.github.sushiericworkspace.sushiericdatamodel.database.host.HostDirectoryScope
import io.github.sushiericworkspace.sushiericservermanager.editor.store.StoreResult
import io.github.sushiericworkspace.sushiericservermanager.editor.store.StoreResource

/** 明示取得で受け取ったデータとサーバー側の一覧です。 */
data class EditorSyncSnapshot<T>(
    val resources: List<StoreResource>,
    val directories: List<String>,
    val data: Map<String, T>,
    val directoryManifests: List<HostDirectoryScope> = emptyList()
)

class EditorSyncService<T : ManagedData<T, *>>(
    private val dataAccess: EditorDataService.DataAccess<T>
) {
    fun fetchOne(id: String): StoreResult<T> = dataAccess.fetchSource(id)

    /**
     * データ一覧、ディレクトリ、各データを順に取得します。
     * [onProgress]はI/O実行スレッドから、一覧確定時と各データ取得成功後に呼び出します。
     */
    fun fetchAll(onProgress: (completed: Int, total: Int, id: String?) -> Unit = { _, _, _ -> }): StoreResult<EditorSyncSnapshot<T>> {
        val resources = when (val listed = dataAccess.listSourceResources()) {
            is StoreResult.Success -> listed.value
            is StoreResult.Failure -> return listed
        }
        val directories = when (val listed = dataAccess.listSourceDirectories()) {
            is StoreResult.Success -> listed.value
            is StoreResult.Failure -> return listed
        }
        val directoryManifests = when (val manifests = dataAccess.readSourceDirectoryManifests(directories)) {
            is StoreResult.Success -> manifests.value
            is StoreResult.Failure -> return manifests
        }
        onProgress(0, resources.size, null)
        val loaded = linkedMapOf<String, T>()
        resources.forEach { resource ->
            when (val result = dataAccess.fetchSource(resource.id)) {
                is StoreResult.Success -> {
                    loaded[resource.id] = result.value
                    onProgress(loaded.size, resources.size, resource.id)
                }
                is StoreResult.Failure -> return result
            }
        }
        return StoreResult.Success(EditorSyncSnapshot(resources, directories, loaded, directoryManifests))
    }
}
