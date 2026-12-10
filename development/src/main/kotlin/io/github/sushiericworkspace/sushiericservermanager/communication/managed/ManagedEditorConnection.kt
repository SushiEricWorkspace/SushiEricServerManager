package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import io.github.sushiericworkspace.sushiericdatamodel.path.SushiEricDataDirectory
import java.io.File
import java.nio.file.Files
import io.github.sushiericworkspace.sushiericservermanager.config.FilePath
import io.github.sushiericworkspace.sushiericservermanager.editor.session.EditorConnection
import io.github.sushiericworkspace.sushiericservermanager.editor.session.EditorSession
import io.github.sushiericworkspace.sushiericservermanager.editor.service.EditorDataService
import io.github.sushiericworkspace.sushiericservermanager.editor.store.ManagedEditorDataStore
import io.github.sushiericworkspace.sushiericservermanager.update.ManagerCompatibility
import io.github.sushiericworkspace.sushiericservermanager.update.evaluateManagerCompatibility
import kotlinx.serialization.json.*
import io.github.sushiericworkspace.sushiericservermanager.editor.service.hasOriginalProductBackup

/** 登録・互換性・監視socketを固定した管理編集接続です。 */
class ManagedEditorConnection(private val profile: ManagedProfile, private val lease: ManagedLease? = null,
    private val lookupBackup: ManagedLookupBackup? = null,
    private val lookupClient: () -> SupervisorClient = { profile.freshClient() }) : EditorConnection {
    private var session: ManagedSession? = null
    private var offlineOpenFailed = false
    override val contextName = "管理：${profile.target.description} / ${profile.instanceId}" + (lease?.let { " / " + it.responsibility } ?: "")
    override var compatibility: ManagerCompatibility = ManagerCompatibility.Unchecked
        private set

    override fun open(): EditorDataService {
        check(!offlineOpenFailed) { "結果不明の停止中PG接続は再利用できません。" }
        lookupBackup?.let { backup ->
            require(backup.documents.isDirectory && (backup.local == null || backup.local.isDirectory))
            val active = ManagedSession.restoreLookup(profile, backup.original, lookupClient)
            session = active
            val store = ManagedEditorDataStore(active, compatibility)
            try {
                require(hasOriginalProductBackup(backup.documents, store)) { "元要求に対応する保存元・宛先の文書バックアップがありません。" }
            } catch (error: Exception) {
                try { active.close {} } catch (closing: Exception) { error.addSuppressed(closing) }
                throw error
            }
            return EditorDataService(store, active.autoSaveDirectory, documentDirectory = backup.documents,
                localDirectory = backup.local ?: active.offlineDirectory, legacyAutoSaveRoots = emptyList())
        }
        val active = try {
            ManagedSession.open(profile, FilePath.dataDirectory().toPath(),
                admissionGuard = { lease?.ensureActive() }, onUnknown = { lease?.holdUnknown() })
        } catch (error: Exception) {
            if (profile.mode == ManagedMode.OFFLINE_PG && (error !is SupervisorFailure || !error.rejectedBeforeEffect))
                offlineOpenFailed = true
            throw error
        }
        session = active
        lease?.watchFailure { active.holdUnknown() }
        compatibility = try {
            val text = active.io(buildJsonObject {
                put("action", "read"); put("path", SushiEricDataDirectory.ManagerCompat().getRawPath())
            }).getValue("text").jsonPrimitive.content
            evaluateManagerCompatibility(text)
        } catch (error: SupervisorFailure) {
            if (error.code == "FILE_NOT_FOUND") ManagerCompatibility.Missing else throw error
        }
        val store = ManagedEditorDataStore(active, compatibility)
        if (profile.mode == ManagedMode.RUNNING) check(EditorSession.managementClient.connect(ManagedManagementTransport(active))) {
            "管理監視接続を確立できません。writer登録は保全されています。"
        }
        val legacyRoots = legacyManagedBackupRoots(FilePath.dataDirectory())
        return EditorDataService(store, active.autoSaveDirectory,
            documentDirectory = FilePath.AUTOSAVE_DIR.toFile().resolve("documents"),
            localDirectory = FilePath.OFFLINE_DIR.toFile(),
            legacyAutoSaveRoots = legacyRoots)
    }

    override fun close() {
        check(!offlineOpenFailed) { "停止中PG接続の終了を確認できません。記録を保全してください。" }
        session?.close { if (profile.mode == ManagedMode.RUNNING) EditorSession.managementClient.disconnect() }
        lease?.writerClosed(session?.offline?.hasUnresolvedOriginal == true)
    }

    override fun abort() { session?.holdUnknown(); lease?.abort() }
}

/** 元保存元/宛先の共通文書領域をそのまま使う、明示選択された照合入力です。 */
data class ManagedLookupBackup(val original: File, val documents: File, val local: File? = null)

/** 既知apphome直下の管理退避だけを候補元にし、別rootへのリンクはたどりません。 */
internal fun legacyManagedBackupRoots(appHome: File): List<File> {
    val common = appHome.resolve("autosave")
    val commonRoots = listOf(common).filter {
        !it.exists() || (!Files.isSymbolicLink(it.toPath()) && it.toPath().toRealPath().parent == appHome.toPath().toRealPath())
    }
    val managed = appHome.resolve("managed")
    if (Files.isSymbolicLink(managed.toPath()) || !managed.isDirectory) return commonRoots
    val homePath = appHome.toPath().toRealPath()
    val managedPath = managed.toPath().toRealPath()
    if (managedPath.parent != homePath) return commonRoots
    return managed.listFiles { file -> !Files.isSymbolicLink(file.toPath()) && file.isDirectory }.orEmpty()
        .filter { it.toPath().toRealPath().parent == managedPath }
        .map { it.resolve("autosave") }
        .filter { !it.exists() || (!Files.isSymbolicLink(it.toPath()) && it.toPath().toRealPath().parent == it.parentFile.toPath().toRealPath()) } + commonRoots
}
