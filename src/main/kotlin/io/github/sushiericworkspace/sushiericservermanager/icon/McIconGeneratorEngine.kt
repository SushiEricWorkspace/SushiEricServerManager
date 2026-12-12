package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.rs0325.mcicon.CancellationToken
import io.github.rs0325.mcicon.DiagnosticReport
import io.github.rs0325.mcicon.ExportResult
import io.github.rs0325.mcicon.MCIconGenerator
import io.github.rs0325.mcicon.ManagedOptions
import io.github.rs0325.mcicon.ProgressListener
import io.github.rs0325.mcicon.RenderRequest
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `io.github.rs0325.mcicon:mcicon-core` の [MCIconGenerator] を呼び出す [McIconEngine] 実装。
 *
 * - 利用者の既存 `.minecraft` 環境へ無断アクセスしないよう、`minecraftDirectory` には常に `null` を渡す。
 * - キャンセル済みまたは終了済みの `MCIconGenerator` インスタンスを再利用しない契約を守るため、
 *   操作ごとに新規インスタンスを生成し、終了時に必ず `close()` する。
 * - 稼働中の全インスタンスを追跡し、[close] 時に漏れなくキャンセルおよび回収を行う。
 *
 * @property mcAssetsCacheDir Minecraft 公式入力キャッシュの保存先ディレクトリ
 */
class McIconGeneratorEngine(
    private val mcAssetsCacheDir: Path
) : McIconEngine {

    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val activeGenerators = IdentityHashMap<MCIconGenerator, CancellationToken>()

    override fun doctorManaged(
        minecraftVersion: String,
        options: ManagedOptions,
        progress: ProgressListener,
        cancellation: CancellationToken
    ): CompletableFuture<DiagnosticReport> = execute(progress, cancellation) { generator ->
        generator.doctorManaged(minecraftVersion, options)
    }

    override fun renderManaged(
        request: RenderRequest,
        options: ManagedOptions,
        progress: ProgressListener,
        cancellation: CancellationToken
    ): CompletableFuture<ExportResult> = execute(progress, cancellation) { generator ->
        generator.renderManaged(request, options)
    }

    private fun <T> execute(
        progress: ProgressListener,
        cancellation: CancellationToken,
        operation: (MCIconGenerator) -> CompletableFuture<T>
    ): CompletableFuture<T> {
        val generator = synchronized(lock) {
            if (closed.get()) {
                return CompletableFuture.failedFuture(
                    IllegalStateException("McIconGeneratorEngine は既に終了しています")
                )
            }
            // 利用者の既存 .minecraft 環境へアクセスしないよう第5引数 minecraftDirectory には常に null を渡す。
            MCIconGenerator(mcAssetsCacheDir, false, progress, cancellation, null).also {
                activeGenerators[it] = cancellation
            }
        }

        val resultFuture = CompletableFuture<T>()
        val rawFuture = try {
            operation(generator)
        } catch (t: Throwable) {
            releaseGenerator(generator)
            resultFuture.completeExceptionally(t)
            return resultFuture
        }

        rawFuture.whenComplete { value, error ->
            try {
                releaseGenerator(generator)
            } finally {
                if (error != null) {
                    resultFuture.completeExceptionally(error)
                } else {
                    resultFuture.complete(value)
                }
            }
        }
        return resultFuture
    }

    private fun releaseGenerator(generator: MCIconGenerator) {
        synchronized(lock) {
            activeGenerators.remove(generator)
        }
        runCatching { generator.close() }
    }

    override fun close() {
        closed.set(true)
        val snapshot = synchronized(lock) {
            val entries = activeGenerators.entries.map { it.key to it.value }
            activeGenerators.clear()
            entries
        }
        for ((generator, cancellation) in snapshot) {
            runCatching { cancellation.cancel() }
            runCatching { generator.close() }
        }
    }
}
