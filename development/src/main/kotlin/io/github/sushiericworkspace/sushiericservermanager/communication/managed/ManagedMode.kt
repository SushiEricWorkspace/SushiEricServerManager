package io.github.sushiericworkspace.sushiericservermanager.communication.managed

import kotlinx.serialization.json.*

/** 停止中PGは明示選択だけで使用し、RUNNING要求を自動変換しません。 */
enum class ManagedMode(val label: String) {
    RUNNING("稼働中M"), OFFLINE_PG("停止中PG編集");
    override fun toString() = label
}

/** offline-pgだけに適用するPの全工程期限。通常コマンドの期限は変更しません。 */
internal fun offlineTimeout(command: String, payload: JsonObject): Int? {
    val mode = payload["writerMode"]?.jsonPrimitive?.content ?: return null
    require(mode == "offline-pg")
    val maximum = when (command) {
        "writer-open" -> if (payload["intent"]?.jsonPrimitive?.content == "lookup") 30 else 120
        "writer-io" -> if (payload["request"]?.jsonObject?.get("action")?.jsonPrimitive?.content == "host-lookup") 60 else 30
        "writer-check" -> 5
        "writer-close" -> 60
        else -> error("停止中PGの対象外コマンドです。")
    }
    return payload["timeoutSeconds"]?.jsonPrimitive?.let {
        require(!it.isString && it.intOrNull in 1..maximum)
        it.int
    } ?: maximum
}
