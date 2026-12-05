package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*
import java.nio.file.Path

/** 明示選択した正式割当要求の読取結果。PGの独立承認・割当完了はPが別途検査します。 */
internal class ManagedPreparation private constructor(private val file: Path, private val selected: JsonObject) {
    val purpose: String get() = selected.getValue("purpose").jsonPrimitive.content
    val artifactId: String get() = selected.getValue("artifactId").jsonPrimitive.content
    val generation: String get() = selected.getValue("generationId").jsonPrimitive.content

    fun verify(profile: ConnectionProfile, instance: String) {
        require(selected == load(profile, file, instance).selected) { "準備ファイルまたは接続先が変わりました。選び直してください。" }
    }

    fun plan(preset: ManagedServerPreset, hasGeneration: Boolean, snapshotId: String): Pair<String, JsonObject> {
        require(selected["artifactId"] == JsonPrimitive(preset.artifactId)) { "準備ファイルと使用するサーバーの版が一致しません。" }
        val command = when (purpose) {
            "NEW_GAME" -> {
                require(!hasGeneration && snapshotId.isEmpty()) { "新しいデータの作成には、空きサーバー用の準備ファイルを選び、復元元は空欄にしてください。" }
                "prepare"
            }
            "RESTORE_EMPTY" -> if (snapshotId.isNotEmpty()) {
                require(snapshotId.matches(Regex("[a-z0-9][a-z0-9-]{0,127}"))) { "復元するバックアップのIDを確認してください。" }
                "restore"
            } else {
                require(preset.templateId.isNotEmpty()) { "詳細設定で初期データまたは復元するバックアップを指定してください。" }
                "reset"
            }
            else -> error("準備用途が一致しません。")
        }
        return command to buildJsonObject {
            put("artifactId", preset.artifactId); put("generationId", generation); put("acceptEula", true)
            when (command) {
                "prepare" -> { put("allocationOperationId", selected.getValue("allocationOperationId")); put("seed", preset.seed) }
                "reset" -> put("templateId", preset.templateId)
                "restore" -> put("snapshotId", snapshotId)
            }
        }
    }

    companion object {
        fun load(profile: ConnectionProfile, file: Path, instance: String): ManagedPreparation =
            ManagedPreparation(file.toAbsolutePath().normalize(), profile.bridge("preparation-input", buildJsonObject {
                put("record", file.toAbsolutePath().normalize().toString()); put("instanceId", instance)
            }))
    }
}
