package io.github.sushiericworkspace.sushiericservermanager.app

import io.github.sushiericworkspace.sushiericservermanager.communication.managed.ManagedProfile
import io.github.sushiericworkspace.sushiericservermanager.communication.managed.ManagedEditorConnection
import io.github.sushiericworkspace.sushiericservermanager.communication.managed.SupervisorFailure
import org.slf4j.LoggerFactory
import io.github.sushiericworkspace.sushiericservermanager.editor.session.EditorSession
import io.github.sushiericworkspace.sushiericservermanager.ui.dialog.CustomDialog
import io.github.sushiericworkspace.sushiericservermanager.util.Utility
import javafx.application.Platform
import javafx.stage.Stage
import kotlin.concurrent.thread

internal object ManagedApplicationFlow {
    private val logger = LoggerFactory.getLogger(ManagedApplicationFlow::class.java)
    /** 登録・IPC・socketはバックグラウンドで準備し、失敗をSSH接続へ変換しません。 */
    fun prepareManaged(stage: Stage, selection: ManagedConnectionDialog.Selection) {
        val profile = selection.profile
        ApplicationFlow.showPreparing(stage, "管理writerと起動識別を確認しています...")
        thread(isDaemon = true, name = "managed-connect") {
            try {
                EditorSession.startConnection(ManagedEditorConnection(profile, selection.lease, selection.lookupBackup))
                Platform.runLater { stage.close(); Utility.navigateToHome(profile.instanceId) }
            } catch (error: Exception) {
                logger.warn("管理接続を公開できません。元保存とバックアップを保全します。", error)
                Platform.runLater {
                    CustomDialog.error().header("管理接続に失敗しました")
                        .content((error as? SupervisorFailure)?.code?.let { "$it：" }.orEmpty() +
                            "writer登録が残っている可能性があります。保存記録とバックアップを保全して監督statusと診断を確認してください。")
                        .show()
                    stage.close()
                    ApplicationFlow.showModeSelection()
                }
            }
        }
    }

}
