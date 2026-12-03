package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*
import java.nio.file.Path

/** 明示選択した正式割当要求の読取結果。PGの独立承認・割当完了はPが別途検査します。 */
internal class ManagedPreparation private constructor(private val file: Path, private val selected: JsonObject) {
    val purpose: String get() = selected.getValue("purpose").jsonPrimitive.content
    val generation: String get() = selected.getValue("generationId").jsonPrimitive.content

    fun verify(profile: ConnectionProfile, instance: String) {
        require(selected == load(profile, file, instance).selected) { "選択した承認記録または環境が変わりました。選び直してください。" }
    }

    fun plan(preset: ManagedServerPreset, hasGeneration: Boolean, snapshotId: String): Pair<String, JsonObject> {
        require(selected["artifactId"] == JsonPrimitive(preset.artifactId)) { "承認記録と初回設定のartifactが一致しません。" }
        val command = when (purpose) {
            "NEW_GAME" -> {
                require(!hasGeneration && snapshotId.isEmpty()) { "NEW_GAMEは空枠の同じ貸出へ正式割当した記録を選択してください。" }
                "prepare"
            }
            "RESTORE_EMPTY" -> if (snapshotId.isNotEmpty()) {
                require(snapshotId.matches(Regex("[a-z0-9][a-z0-9-]{0,127}"))) { "復元元snapshot IDを確認してください。" }
                "restore"
            } else {
                require(preset.templateId.isNotEmpty()) { "承認済みtemplateまたは復元元snapshot IDを明示してください。" }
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
