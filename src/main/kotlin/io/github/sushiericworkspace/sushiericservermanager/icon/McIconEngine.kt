package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.rs0325.mcicon.CancellationToken
import io.github.rs0325.mcicon.DiagnosticReport
import io.github.rs0325.mcicon.ExportResult
import io.github.rs0325.mcicon.ManagedOptions
import io.github.rs0325.mcicon.ProgressListener
import io.github.rs0325.mcicon.RenderRequest
import java.util.concurrent.CompletableFuture

/**
 * `MCIconGenerator` の managed 診断・描画・終了処理を抽象化するエンジンインターフェース。
 *
 * 自動テストでは WSL2・Lima VM・外部通信を起動せず、スタブ実装へ差し替えて検証できる。
 */
interface McIconEngine : AutoCloseable {
    /**
     * 指定 Minecraft バージョン向けの管理実行環境の事前診断を実行する。
     *
     * @param minecraftVersion 対象の Minecraft バージョン（例: `"1.21.11"`）
     * @param options 管理ランタイム設定
     * @param progress 進捗通知リスナー
     * @param cancellation キャンセル制御トークン
     * @return 診断結果の非同期ハンドル
     */
    fun doctorManaged(
        minecraftVersion: String,
        options: ManagedOptions,
        progress: ProgressListener,
        cancellation: CancellationToken
    ): CompletableFuture<DiagnosticReport>

    /**
     * 指定条件でバニラアイコンを一括描画する。
     *
     * @param request 描画条件（バージョン・出力先・上書き有無など）
     * @param options 管理ランタイム設定
     * @param progress 進捗通知リスナー
     * @param cancellation キャンセル制御トークン
     * @return 出力結果の非同期ハンドル
     */
    fun renderManaged(
        request: RenderRequest,
        options: ManagedOptions,
        progress: ProgressListener,
        cancellation: CancellationToken
    ): CompletableFuture<ExportResult>

    /**
     * 実行中のジョブをキャンセルし、専用コンテナ・VM/WSL リースなどの管理資源を回収する。
     */
    override fun close()
}
