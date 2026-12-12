package io.github.sushiericworkspace.sushiericservermanager.icon

import io.github.rs0325.mcicon.CancellationToken
import io.github.rs0325.mcicon.ExportResult
import io.github.rs0325.mcicon.ManagedOptions
import io.github.rs0325.mcicon.McIconException
import io.github.rs0325.mcicon.ProgressListener
import io.github.rs0325.mcicon.RenderRequest
import io.github.sushiericworkspace.sushiericdatamodel.data.core.identity.VanillaBlockId
import io.github.sushiericworkspace.sushiericdatamodel.data.core.identity.VanillaItemId
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.HeadSkinData
import io.github.sushiericworkspace.sushiericdatamodel.data.item.model.ItemBaseDataView
import io.github.sushiericworkspace.sushiericservermanager.editor.render.PreviewResources
import io.github.sushiericworkspace.sushiericservermanager.icon.head.HeadSkinCacheRepository
import javafx.scene.image.Image
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.IdentityHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * [ItemIconService] の稼働フェーズ。
 */
enum class IconServicePhase {
    /** キャッシュ未生成の待機状態。 */
    IDLE,

    /** 起動時の既存キャッシュ読込中。 */
    LOADING_CACHE,

    /** `doctorManaged` による端末事前診断を実行中。 */
    DIAGNOSING,

    /** `renderManaged` によるバニラアイコン一括生成を実行中。 */
    GENERATING,

    /** 有効な生成済みアイコンキャッシュを利用可能な状態。 */
    READY,

    /** 端末前提条件を満たしていないため生成を中断した状態。 */
    PREREQUISITE_NOT_MET,

    /** 生成がエラーにより失敗した状態（有効世代が存在しない場合）。 */
    FAILED,

    /** サービスが終了済みである状態。 */
    CLOSED
}

/**
 * アイコン生成ジョブの進捗スナップショット。
 *
 * @property phase `MCIconGenerator` のフェーズ名（`prepare`, `startup-ready`, `render` 等）
 * @property currentId 現在処理中のリソース ID（該当なし時は `null`）
 * @property completed 完了件数
 * @property total 総件数（不確定時は 0 以下）
 */
data class IconGenerationProgress(
    val phase: String,
    val currentId: String?,
    val completed: Int,
    val total: Int
)

/**
 * UI や通知層へ購読配信する [ItemIconService] の公開状態。
 *
 * @property phase 現在の稼働フェーズ
 * @property activeGenerationId 現在有効なキャッシュ世代 ID（未生成時は `null`）
 * @property activeIconCount 有効世代に収録されている成功アイコン件数
 * @property hasIncompleteGeneration 再開可能な未完了世代が存在する場合に `true`
 * @property progress 生成・診断中の進捗情報（待機中や完了後は `null`）
 * @property diagnostic 直近の事前診断解析結果（未実行時は `null`）
 * @property lastError 直近のエラー要約メッセージ（正常時は `null`）
 */
data class IconServiceState(
    val phase: IconServicePhase,
    val activeGenerationId: String?,
    val activeIconCount: Int,
    val hasIncompleteGeneration: Boolean,
    val progress: IconGenerationProgress? = null,
    val diagnostic: DiagnosticAnalysis? = null,
    val lastError: String? = null
)

/**
 * [ItemIconService.generateOrResume] の完了結果。
 */
sealed interface GenerationOutcome {
    /**
     * 全件生成および世代切替が完了した。
     *
     * @property generationId 有効化された世代 ID
     * @property succeededCount 生成成功件数
     * @property failedCount 個別失敗件数
     * @property resumed 未完了世代の再開または自動 Resume を経て完了した場合に `true`
     */
    data class Succeeded(
        val generationId: String,
        val succeededCount: Int,
        val failedCount: Int,
        val resumed: Boolean
    ) : GenerationOutcome

    /**
     * 事前診断（`doctorManaged`）で前提不足が検出された。
     *
     * @property analysis OS 別の原因区分と対処案内を含む解析結果
     */
    data class PrerequisiteNotMet(val analysis: DiagnosticAnalysis) : GenerationOutcome

    /**
     * ユーザー操作またはアプリ終了によりキャンセルされた。
     *
     * @property generationId 中断時点の対象世代 ID（診断中キャンセル時は `null`）
     */
    data class Cancelled(val generationId: String?) : GenerationOutcome

    /**
     * 生成処理が失敗または未完了で終了した。
     *
     * @property code 取得できた `McIconException.code()`（存在しない場合は `null`）
     * @property message 失敗原因の要約メッセージ
     * @property generationId 対象だった世代 ID（診断中失敗時は `null`）
     */
    data class Failed(
        val code: String?,
        val message: String,
        val generationId: String?
    ) : GenerationOutcome

    /** 別の生成ジョブが既に実行中であるため開始しなかった。 */
    data object AlreadyRunning : GenerationOutcome

    /** オフライン設定のため生成を実行できない。 */
    data object Offline : GenerationOutcome

    /** サービスが既に終了済みである。 */
    data object Closed : GenerationOutcome
}

/**
 * [ItemIconService.deleteCache] の実行結果。
 */
enum class CacheDeleteResult {
    /** キャッシュを安全に削除した。 */
    DELETED,

    /** 生成ジョブが稼働中のため削除を拒否した。 */
    BUSY_GENERATING,

    /** サービス終了済みまたはファイル操作エラーにより削除できなかった。 */
    FAILED
}

/**
 * Minecraft `1.21.11` のバニラアイテム・ブロック画像を端末内で一括生成・世代管理・キャッシュし、
 * [VanillaItemId] / [VanillaBlockId] から [ItemIconResolution] を供給するバックエンドサービス。
 */
class ItemIconService internal constructor(
    private val paths: IconCachePaths,
    private val engine: McIconEngine,
    private val hostEnvironment: HostEnvironment,
    private val managedOptionsProvider: (HostEnvironment) -> ManagedOptions,
    private val offline: Boolean,
    private val minecraftVersion: String,
    private val iconSize: Int,
    private val maxCacheEntries: Int,
    private val maxCacheBytes: Long,
    private val imageLoader: (Path) -> Image,
    private val bundledImageLoader: (String) -> Image,
    private val generationIdSupplier: () -> String,
    private val progressThrottleMillis: Long,
    private val headSkinRepository: HeadSkinCacheRepository = HeadSkinCacheRepository(
        headSkinsDir = paths.headSkinsDir,
        offline = offline,
        size = iconSize,
        imageLoader = imageLoader
    ),
    private val headSkinDebounceMillis: Long = DEFAULT_HEAD_SKIN_DEBOUNCE_MILLIS
) : AutoCloseable {

    /**
     * 標準設定で [ItemIconService] を生成する。
     *
     * @param paths アイコンキャッシュ保存先と削除保護境界
     * @param engine `MCIconGenerator` の実行エンジン
     * @param hostEnvironment 事前診断・メモリ予算調整に用いるホスト環境情報
     * @param offline オフラインモードとして動作する場合に `true`
     * @param minecraftVersion 対象の Minecraft バージョン（既定: `"1.21.11"`）
     * @param iconSize 生成アイコンサイズ（既定: `64`）
     */
    constructor(
        paths: IconCachePaths = IconCachePaths(),
        engine: McIconEngine = McIconGeneratorEngine(paths.mcAssetsDir),
        hostEnvironment: HostEnvironment = HostEnvironment.detect(),
        offline: Boolean = false,
        minecraftVersion: String = TARGET_MINECRAFT_VERSION,
        iconSize: Int = DEFAULT_ICON_SIZE
    ) : this(
        paths = paths,
        engine = engine,
        hostEnvironment = hostEnvironment,
        managedOptionsProvider = { env ->
            IconDiagnosticGuide.createManagedOptions(
                env = env,
                defaults = defaultManagedOptionsWithRuntimeRoot(paths.runtimeRoot)
            )
        },
        offline = offline,
        minecraftVersion = minecraftVersion,
        iconSize = iconSize,
        maxCacheEntries = DEFAULT_MAX_CACHE_ENTRIES,
        maxCacheBytes = DEFAULT_MAX_CACHE_BYTES,
        imageLoader = ::loadImageFromPath,
        bundledImageLoader = ::loadBundledImage,
        generationIdSupplier = { UUID.randomUUID().toString() },
        progressThrottleMillis = DEFAULT_PROGRESS_THROTTLE_MILLIS
    )

    private val operationLock = Any()
    private val stateLock = Any()
    private val cacheLock = Any()
    private val listeners = CopyOnWriteArrayList<(IconServiceState) -> Unit>()
    private val closed = AtomicBoolean(false)
    private val activeIndexRef = AtomicReference<IconManifestIndex?>(null)
    private val stateRef = AtomicReference(
        IconServiceState(
            phase = IconServicePhase.IDLE,
            activeGenerationId = null,
            activeIconCount = 0,
            hasIncompleteGeneration = false
        )
    )

    private val imageCache = LinkedHashMap<ImageCacheKey, CachedImage>(64, 0.75f, true)
    private var cachedBytes: Long = 0L

    private var runningJob: CompletableFuture<GenerationOutcome>? = null
    private var activeCancellation: CancellationToken? = null

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "item-icon-service").apply { isDaemon = true }
    }
    private val headSkinScheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { runnable ->
        Thread(runnable, "head-skin-worker").apply { isDaemon = true }
    }
    private val pendingHeadSkinTasks = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val inFlightHeadSkinKeys = ConcurrentHashMap.newKeySet<String>()

    private val placeholderItemImage: Image by lazy { bundledImageLoader(PreviewResources.ITEM) }
    private val missingSymbolImage: Image by lazy { bundledImageLoader(PreviewResources.MISSING) }
    private val placeholderRevision: String by lazy { "placeholder:${PreviewResources.imageRevision}" }
    private val missingRevision: String by lazy { "missing:${PreviewResources.imageRevision}" }

    /** 現在の公開状態スナップショットを返す。 */
    val state: IconServiceState
        get() = stateRef.get()

    /**
     * 状態変化リスナーを登録する。
     *
     * **スレッド・再入契約**:
     * - リスナーは呼出元スレッドまたはバックグラウンドスレッド（`item-icon-service` / `mcicon-job`）上で同期実行される。
     * - JavaFX の UI ノードを更新する場合は、リスナー内で必ず `Platform.runLater` を使用すること。
     * - リスナー内での長時間ブロッキング処理は行わないこと。
     * - `render` フェーズの連続進捗は既定 100 ms 間隔でスロットリング配信される。
     * - リスナー内の例外はログ出力して吸収し、後続リスナーへの配信を継続する。
     *
     * @param listener 状態スナップショットを受け取るコールバック
     * @return 登録解除用の [AutoCloseable]
     */
    fun addListener(listener: (IconServiceState) -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    /**
     * 起動時のローカルキャッシュ読込を行う。
     *
     * 有効な `active-generation.json` と完了済み `manifest.json`（対象版一致）が存在する場合、
     * VM/WSL や外部通信を一切起動せずメモリ索引のみを構築して `true` を返す。
     */
    fun loadCachedGeneration(): Boolean {
        val transitionToNotify: Pair<Boolean, IconServiceState?> = synchronized(operationLock) {
            if (closed.get()) return false
            if (runningJob != null) return activeIndexRef.get() != null

            val hasIncomplete = findResumableStagingGeneration() != null
            val activeRecord = readGenerationRecord(paths.activeGenerationFile)
            val loadedIndex = activeRecord
                ?.takeIf { it.minecraftVersion == minecraftVersion }
                ?.let { record ->
                    runCatching { paths.generationDir(record.generationId) }.getOrNull()?.let { dir ->
                        IconManifestIndex.load(
                            manifestFile = paths.manifestFile(dir, minecraftVersion),
                            generationId = record.generationId,
                            expectedVersion = minecraftVersion
                        )?.takeIf { it.complete }
                    }
                }

            if (loadedIndex != null) {
                activeIndexRef.set(loadedIndex)
                clearMemoryCache()
                val next = commitState(
                    IconServiceState(
                        phase = IconServicePhase.READY,
                        activeGenerationId = loadedIndex.generationId,
                        activeIconCount = loadedIndex.succeededEntries.size,
                        hasIncompleteGeneration = hasIncomplete
                    )
                )
                true to next
            } else {
                activeIndexRef.set(null)
                clearMemoryCache()
                val next = commitState(
                    IconServiceState(
                        phase = IconServicePhase.IDLE,
                        activeGenerationId = null,
                        activeIconCount = 0,
                        hasIncompleteGeneration = hasIncomplete
                    )
                )
                false to next
            }
        }
        transitionToNotify.second?.let(::notifyListeners)
        return transitionToNotify.first
    }

    /**
     * [ItemBaseDataView] からアイコンを解決する。
     *
     * `vanillaId` が `player_head` かつ有効な [HeadSkinData] が指定されている場合は、
     * キャッシュ済みの等角 3 面ヘッド画像を優先して返す。未キャッシュかつオンライン時は
     * デバウンス付きでバックグラウンド取得・合成を開始し、完了まではバニラ `player_head` 画像
     * （`isFallbackSkin = true`）または共通記号を即座に返す。
     */
    fun resolveItem(item: ItemBaseDataView): ItemIconResolution {
        val vanillaId = item.itemDetail.vanillaId
        val headSkin = item.itemDetail.headSkin
        if (IconManifestIndex.canonicalize(vanillaId.value) == "minecraft:$PLAYER_HEAD_VANILLA_ID" &&
            headSkin != null &&
            headSkin.value.isNotBlank()
        ) {
            return resolvePlayerHead(headSkin, debounceKey = item.internalId.value)
        }
        return resolveItem(vanillaId)
    }

    private fun resolvePlayerHead(headSkin: HeadSkinData, debounceKey: String): ItemIconResolution {
        if (!closed.get()) {
            val cached = runCatching { headSkinRepository.resolveCached(headSkin) }.getOrNull()
            if (cached != null) return cached

            if (!offline) {
                scheduleHeadSkinFetch(headSkin, debounceKey)
            }
        }

        return when (val fallback = resolve(PLAYER_HEAD_VANILLA_ID)) {
            is ItemIconResolution.Ready -> fallback.copy(isFallbackSkin = true)
            else -> fallback
        }
    }

    private fun scheduleHeadSkinFetch(headSkin: HeadSkinData, debounceKey: String) {
        val canonicalKey = headSkinRepository.canonicalRequestKey(headSkin) ?: return
        if (inFlightHeadSkinKeys.contains(canonicalKey)) return

        val task = headSkinScheduler.schedule({
            pendingHeadSkinTasks.remove(debounceKey)
            if (closed.get()) return@schedule
            if (!inFlightHeadSkinKeys.add(canonicalKey)) return@schedule
            try {
                val resolved = runCatching { headSkinRepository.fetchAndRender(headSkin) }
                    .onFailure { logger.warn("ヘッドスキンの取得・合成に失敗しました: {}", canonicalKey, it) }
                    .getOrNull()
                if (resolved != null && !closed.get()) {
                    notifyListeners(stateRef.get())
                }
            } finally {
                inFlightHeadSkinKeys.remove(canonicalKey)
            }
        }, headSkinDebounceMillis, TimeUnit.MILLISECONDS)

        val previous = pendingHeadSkinTasks.put(debounceKey, task)
        previous?.cancel(false)
    }

    /**
     * [VanillaItemId] からアイコンを解決する。例外は送出せず、常に安全な [ItemIconResolution] を返す。
     */
    fun resolveItem(vanillaItemId: VanillaItemId): ItemIconResolution = resolve(vanillaItemId.value)

    /**
     * [VanillaBlockId] からアイコンを解決する。例外は送出せず、常に安全な [ItemIconResolution] を返す。
     */
    fun resolveBlock(vanillaBlockId: VanillaBlockId): ItemIconResolution = resolve(vanillaBlockId.value)

    /**
     * 生のバニラ ID 文字列（`minecraft:` 省略形可）からアイコンを解決する。
     * 例外は送出せず、未生成・前提不足時は [ItemIconResolution.Placeholder]、
     * 無効 ID やモデル欠損時は [ItemIconResolution.Missing] を返す。
     */
    fun resolve(rawId: String): ItemIconResolution {
        return try {
            val canonicalId = IconManifestIndex.canonicalize(rawId)
                ?: return ItemIconResolution.Missing(
                    image = missingSymbolImage,
                    detail = "無効なアイテム/ブロックIDです: $rawId",
                    revision = missingRevision
                )

            if (closed.get()) {
                return ItemIconResolution.Placeholder(
                    image = placeholderItemImage,
                    reason = PlaceholderReason.NOT_GENERATED,
                    revision = placeholderRevision
                )
            }

            resolveFromActiveIndex(canonicalId, allowGenerationRetry = true)
        } catch (error: Throwable) {
            logger.warn("アイコン解決中に予期しないエラーが発生しました: {}", rawId, error)
            ItemIconResolution.Missing(
                image = missingSymbolImage,
                detail = "アイコン解決エラー: ${error.message ?: error.javaClass.simpleName}",
                revision = missingRevision
            )
        }
    }

    private fun resolveFromActiveIndex(canonicalId: String, allowGenerationRetry: Boolean): ItemIconResolution {
        val index = activeIndexRef.get()
            ?: return ItemIconResolution.Placeholder(
                image = placeholderItemImage,
                reason = currentPlaceholderReason(),
                revision = placeholderRevision
            )

        val entry = index.findEntry(canonicalId)
        if (entry != null) {
            val image = loadCachedOrDiskImage(index, entry)
            if (image != null) {
                return ItemIconResolution.Ready(
                    image = image,
                    revision = "mcicon:${entry.sha256}",
                    isFallbackSkin = false
                )
            }
            // 読込直前に世代切替やキャッシュ削除が走った場合は最新状態へ 1 回だけ再解決する
            if (allowGenerationRetry && activeIndexRef.get() !== index) {
                return resolveFromActiveIndex(canonicalId, allowGenerationRetry = false)
            }
            return ItemIconResolution.Missing(
                image = missingSymbolImage,
                detail = "アイコン画像ファイルを読み込めませんでした: $canonicalId",
                revision = missingRevision
            )
        }

        val failure = index.findFailure(canonicalId)
        if (failure != null) {
            val reasonText = listOfNotNull(
                failure.code?.takeIf { it.isNotBlank() },
                failure.message?.takeIf { it.isNotBlank() }
            ).joinToString(": ").ifBlank { "モデル欠損または描画失敗 ($canonicalId)" }
            return ItemIconResolution.Missing(
                image = missingSymbolImage,
                detail = reasonText,
                revision = missingRevision
            )
        }

        return ItemIconResolution.Missing(
            image = missingSymbolImage,
            detail = "存在しないIDまたはモデル未収録です: $canonicalId",
            revision = missingRevision
        )
    }

    /**
     * 事前診断（`doctorManaged`）を実行し、前提を満たす場合に全バニラアイコンを一括生成または再開する。
     *
     * @param regenerate `true` の場合は未完了世代を引き継がず新規世代ディレクトリへ出力して原子的に切り替える。
     *   `false` かつ未完了世代が存在する場合は、同一世代ディレクトリへ `overwrite = false` で再開する。
     * @return 生成結果（[GenerationOutcome]）の非同期ハンドル
     */
    fun generateOrResume(regenerate: Boolean = false): CompletableFuture<GenerationOutcome> {
        val cancellation = CancellationToken()
        synchronized(operationLock) {
            if (closed.get()) return CompletableFuture.completedFuture(GenerationOutcome.Closed)
            if (offline) return CompletableFuture.completedFuture(GenerationOutcome.Offline)
            if (runningJob != null) return CompletableFuture.completedFuture(GenerationOutcome.AlreadyRunning)

            activeCancellation = cancellation
            val future = CompletableFuture<GenerationOutcome>()
            runningJob = future

            executor.execute {
                val outcome = try {
                    runGenerationPipeline(regenerate, cancellation)
                } catch (t: Throwable) {
                    logger.warn("アイコン生成パイプラインで予期しない例外が発生しました", t)
                    val message = extractMeaningfulMessage(t)
                    restoreFailureState(message = message, diagnostic = stateRef.get().diagnostic)
                    GenerationOutcome.Failed(
                        code = findMcIconErrorCode(t),
                        message = message,
                        generationId = null
                    )
                } finally {
                    synchronized(operationLock) {
                        if (activeCancellation === cancellation) {
                            activeCancellation = null
                        }
                        if (runningJob === future) {
                            runningJob = null
                        }
                    }
                }
                future.complete(outcome)
            }
            return future
        }
    }

    /**
     * 現在実行中のアイコン生成ジョブへキャンセルを要求する。
     */
    fun cancelCurrentGeneration() {
        val token = synchronized(operationLock) { activeCancellation }
        token?.cancel()
    }

    /**
     * ローカルのアイコンキャッシュを安全に削除する。
     *
     * - サービス終了済み（[IconServicePhase.CLOSED]）の場合は [CacheDeleteResult.FAILED] を返す。
     * - 生成ジョブ稼働中は [CacheDeleteResult.BUSY_GENERATING] を返して削除を行わない。
     * - 削除開始前にメモリ索引と LRU キャッシュを無効化し、削除中の不整合参照を防ぐ。
     * - `runtimeRoot`（専用 WSL2 ディストリビューション登録先等）は絶対に削除しない。
     *
     * @param includeMcAssets `mc-assets/`（Minecraft 公式入力キャッシュ）も併せて削除する場合に `true`
     * @return 削除結果
     */
    fun deleteCache(includeMcAssets: Boolean = false): CacheDeleteResult {
        val (result, stateToNotify) = synchronized(operationLock) {
            if (closed.get()) {
                return CacheDeleteResult.FAILED
            }
            if (runningJob != null) {
                return CacheDeleteResult.BUSY_GENERATING
            }

            // 先にメモリ索引と LRU キャッシュを無効化してからディスク削除する
            activeIndexRef.set(null)
            clearMemoryCache()
            pendingHeadSkinTasks.values.forEach { it.cancel(false) }
            pendingHeadSkinTasks.clear()
            headSkinRepository.clearMemoryCache()

            val deleteSucceeded = try {
                paths.deleteSafely(paths.activeGenerationFile)
                paths.deleteSafely(paths.stagingGenerationFile)
                paths.deleteSafely(paths.outputsDir)
                paths.deleteSafely(paths.headSkinsDir)
                if (includeMcAssets) {
                    paths.deleteSafely(paths.mcAssetsDir)
                }
                true
            } catch (error: Exception) {
                logger.warn("アイコンキャッシュの削除に失敗しました", error)
                false
            }

            val nextState = commitState(
                IconServiceState(
                    phase = if (deleteSucceeded) IconServicePhase.IDLE else IconServicePhase.FAILED,
                    activeGenerationId = null,
                    activeIconCount = 0,
                    hasIncompleteGeneration = false,
                    lastError = if (deleteSucceeded) null else "アイコンキャッシュの一部を削除できませんでした"
                )
            )
            (if (deleteSucceeded) CacheDeleteResult.DELETED else CacheDeleteResult.FAILED) to nextState
        }
        stateToNotify?.let(::notifyListeners)
        return result
    }

    /**
     * 実行中ジョブをキャンセルし、コンテナ・VM/WSL リースの自然解放完了を待機してから資源を回収する。
     *
     * `MCIconGenerator.close()` は実行中スレッドの終了を待たずに `Future` を即座にキャンセルするため、
     * 先に `CancellationToken.cancel()` のみを発行して `job.get()` で `WorkerClient.close()`・
     * `ManagedRuntime.close()` の完了を待機し、完了後またはタイムアウト後に `engine.close()` を呼ぶ。
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return

        activeIndexRef.set(null)
        clearMemoryCache()
        pendingHeadSkinTasks.values.forEach { it.cancel(false) }
        pendingHeadSkinTasks.clear()
        headSkinRepository.clearMemoryCache()

        val (job, token) = synchronized(operationLock) {
            runningJob to activeCancellation
        }

        try {
            runCatching { token?.cancel() }
            if (job != null) {
                runCatching { job.get(CLOSE_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    .onFailure {
                        logger.warn(
                            "アイコン生成ジョブの終了待機が {} 秒以内に完了しなかったため強制回収へ移ります",
                            CLOSE_WAIT_TIMEOUT_SECONDS,
                            it
                        )
                    }
            }
        } finally {
            runCatching { engine.close() }
            headSkinScheduler.shutdown()
            runCatching {
                if (!headSkinScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    headSkinScheduler.shutdownNow()
                }
            }
            executor.shutdown()
            runCatching {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow()
                }
            }
        }

        clearMemoryCache()
        val closedState = commitState(
            stateRef.get().copy(
                phase = IconServicePhase.CLOSED,
                activeGenerationId = null,
                activeIconCount = 0,
                progress = null
            ),
            allowWhenClosed = true
        )
        closedState?.let(::notifyListeners)
    }

    private fun runGenerationPipeline(
        regenerate: Boolean,
        cancellation: CancellationToken
    ): GenerationOutcome {
        val options = managedOptionsProvider(hostEnvironment)
        val throttleNanos = TimeUnit.MILLISECONDS.toNanos(progressThrottleMillis)
        val lastProgressSentNanos = AtomicLong(System.nanoTime() - throttleNanos)
        val progressListener = ProgressListener { event ->
            if (closed.get()) return@ProgressListener
            val isRenderLoop = event.phase() == "render" && event.total() > 0 && event.completed() < event.total()
            if (isRenderLoop && throttleNanos > 0L) {
                val now = System.nanoTime()
                val prev = lastProgressSentNanos.get()
                if (now - prev < throttleNanos || !lastProgressSentNanos.compareAndSet(prev, now)) {
                    return@ProgressListener
                }
            }
            updateState { current ->
                current.copy(
                    progress = IconGenerationProgress(
                        phase = event.phase(),
                        currentId = event.id(),
                        completed = event.completed(),
                        total = event.total()
                    )
                )
            }
        }

        updateState { current ->
            current.copy(
                phase = IconServicePhase.DIAGNOSING,
                progress = IconGenerationProgress("prepare", null, 0, 0),
                diagnostic = null,
                lastError = null
            )
        }

        val report = try {
            engine.doctorManaged(minecraftVersion, options, progressListener, cancellation).join()
        } catch (error: Throwable) {
            val root = unwrapException(error)
            if (cancellation.isCancelled || closed.get() || isCancelledException(root)) {
                restoreIdleOrReadyState(lastError = null)
                return GenerationOutcome.Cancelled(generationId = null)
            }
            val exceptionAnalysis = IconDiagnosticGuide.analyzeException(minecraftVersion, root, hostEnvironment)
            if (exceptionAnalysis != null) {
                recordPrerequisiteNotMet(exceptionAnalysis)
                return GenerationOutcome.PrerequisiteNotMet(exceptionAnalysis)
            }
            val message = extractMeaningfulMessage(root)
            restoreFailureState(message = message, diagnostic = null)
            return GenerationOutcome.Failed(
                code = findMcIconErrorCode(root),
                message = message,
                generationId = null
            )
        }

        val analysis = IconDiagnosticGuide.analyze(report, hostEnvironment)
        if (!analysis.healthy) {
            recordPrerequisiteNotMet(analysis)
            return GenerationOutcome.PrerequisiteNotMet(analysis)
        }

        val (targetGenerationId, targetDir, resumedInitial) = try {
            prepareTargetGeneration(regenerate)
        } catch (error: Throwable) {
            val message = extractMeaningfulMessage(error)
            restoreFailureState(message = message, diagnostic = analysis)
            return GenerationOutcome.Failed(
                code = findMcIconErrorCode(error),
                message = message,
                generationId = null
            )
        }

        updateState { current ->
            current.copy(
                phase = IconServicePhase.GENERATING,
                hasIncompleteGeneration = true,
                diagnostic = analysis,
                lastError = null
            )
        }

        var resumed = resumedInitial
        var completedResult: ExportResult? = null
        var lastResult: ExportResult? = null
        var lastException: Throwable? = null

        for (attempt in 0..MAX_AUTO_RESUME_ATTEMPTS) {
            if (cancellation.isCancelled || closed.get()) {
                restoreIdleOrReadyState(lastError = null)
                return GenerationOutcome.Cancelled(targetGenerationId)
            }

            val request = RenderRequest(
                minecraftVersion,
                emptyList(),
                true,
                "all",
                iconSize,
                targetDir,
                false,
                false,
                false
            )

            try {
                val result = engine.renderManaged(request, options, progressListener, cancellation).join()
                lastResult = result
                lastException = null
                if (result.complete()) {
                    completedResult = result
                    break
                }
                if (cancellation.isCancelled || closed.get()) {
                    restoreIdleOrReadyState(lastError = null)
                    return GenerationOutcome.Cancelled(targetGenerationId)
                }
                if (attempt < MAX_AUTO_RESUME_ATTEMPTS) {
                    resumed = true
                    logger.info(
                        "アイコン生成が未完了（succeeded={}, failed={}）のため同一世代で自動 Resume を 1 回実行します: {}",
                        result.succeeded(),
                        result.failed(),
                        targetGenerationId
                    )
                    continue
                }
            } catch (error: Throwable) {
                val root = unwrapException(error)
                lastException = root
                lastResult = null
                if (cancellation.isCancelled || closed.get() || isCancelledException(root)) {
                    restoreIdleOrReadyState(lastError = null)
                    return GenerationOutcome.Cancelled(targetGenerationId)
                }
                if (attempt < MAX_AUTO_RESUME_ATTEMPTS && isAutoResumableFailure(root)) {
                    resumed = true
                    logger.info(
                        "一時的なエラーのため同一世代で自動 Resume を 1 回実行します: {}",
                        targetGenerationId,
                        root
                    )
                    continue
                }
                break
            }
        }

        if (completedResult != null) {
            return promoteCompletedGeneration(targetGenerationId, targetDir, completedResult, resumed, analysis)
        }

        val errorCode = lastException?.let(::findMcIconErrorCode)
        // 再開対象ステージング世代で OUTPUT_MISMATCH が起きた場合は古いステージングを破棄し次回開始可能にする
        if (resumedInitial && errorCode == "OUTPUT_MISMATCH") {
            runCatching { paths.deleteSafely(paths.stagingGenerationFile) }
            runCatching { paths.deleteSafely(targetDir) }
        }

        val errorMessage = when {
            lastException != null -> extractMeaningfulMessage(lastException)
            lastResult != null -> "アイコン生成が完了しませんでした（成功: ${lastResult.succeeded()} 件、失敗: ${lastResult.failed()} 件）"
            else -> "アイコン生成に失敗しました"
        }
        restoreFailureState(message = errorMessage, diagnostic = analysis)
        return GenerationOutcome.Failed(
            code = errorCode,
            message = errorMessage,
            generationId = targetGenerationId
        )
    }

    private fun recordPrerequisiteNotMet(analysis: DiagnosticAnalysis) {
        val active = activeIndexRef.get()
        val hasIncomplete = findResumableStagingGeneration() != null
        updateState {
            IconServiceState(
                phase = IconServicePhase.PREREQUISITE_NOT_MET,
                activeGenerationId = active?.generationId,
                activeIconCount = active?.succeededEntries?.size ?: 0,
                hasIncompleteGeneration = hasIncomplete,
                progress = null,
                diagnostic = analysis,
                lastError = analysis.issues.firstOrNull()?.summary
            )
        }
    }

    private fun prepareTargetGeneration(regenerate: Boolean): Triple<String, Path, Boolean> {
        if (!regenerate) {
            val resumable = findResumableStagingGeneration()
            if (resumable != null) {
                return Triple(resumable.first, resumable.second, true)
            }
        }
        val newGenerationId = generationIdSupplier()
        val newDir = paths.generationDir(newGenerationId)
        Files.createDirectories(newDir)
        writeGenerationRecordAtomically(
            paths.stagingGenerationFile,
            GenerationRecord(
                generationId = newGenerationId,
                minecraftVersion = minecraftVersion,
                updatedAt = Instant.now().toString()
            )
        )
        return Triple(newGenerationId, newDir, false)
    }

    private fun promoteCompletedGeneration(
        generationId: String,
        generationDir: Path,
        result: ExportResult,
        resumed: Boolean,
        analysis: DiagnosticAnalysis
    ): GenerationOutcome {
        val manifestFile = paths.manifestFile(generationDir, minecraftVersion)
        val newIndex = IconManifestIndex.load(
            manifestFile = manifestFile,
            generationId = generationId,
            expectedVersion = minecraftVersion
        )
        if (newIndex == null || !newIndex.complete) {
            val message = "生成完了後の manifest.json を検証できませんでした: $generationId"
            restoreFailureState(message = message, diagnostic = analysis)
            return GenerationOutcome.Failed(
                code = "MANIFEST_INVALID",
                message = message,
                generationId = generationId
            )
        }

        try {
            writeGenerationRecordAtomically(
                paths.activeGenerationFile,
                GenerationRecord(
                    generationId = generationId,
                    minecraftVersion = minecraftVersion,
                    updatedAt = Instant.now().toString()
                )
            )
        } catch (error: Throwable) {
            val message = extractMeaningfulMessage(error)
            restoreFailureState(message = message, diagnostic = analysis)
            return GenerationOutcome.Failed(
                code = findMcIconErrorCode(error),
                message = message,
                generationId = generationId
            )
        }

        runCatching { paths.deleteSafely(paths.stagingGenerationFile) }

        if (closed.get()) {
            return GenerationOutcome.Cancelled(generationId)
        }

        activeIndexRef.set(newIndex)
        clearMemoryCache()
        cleanupOrphanGenerations(keepGenerationId = generationId)

        updateState {
            IconServiceState(
                phase = IconServicePhase.READY,
                activeGenerationId = generationId,
                activeIconCount = newIndex.succeededEntries.size,
                hasIncompleteGeneration = false,
                progress = null,
                diagnostic = analysis,
                lastError = null
            )
        }
        return GenerationOutcome.Succeeded(
            generationId = generationId,
            succeededCount = result.succeeded(),
            failedCount = result.failed(),
            resumed = resumed
        )
    }

    private fun cleanupOrphanGenerations(keepGenerationId: String) {
        if (!Files.isDirectory(paths.outputsDir)) return
        val keepDirName = "gen-$keepGenerationId"
        runCatching {
            Files.list(paths.outputsDir).use { stream ->
                stream.filter { it.fileName.toString().startsWith("gen-") && it.fileName.toString() != keepDirName }
                    .forEach { orphan ->
                        runCatching { paths.deleteSafely(orphan) }
                            .onFailure { logger.warn("不要世代アイコンキャッシュの削除に失敗しました: {}", orphan, it) }
                    }
            }
        }.onFailure { logger.warn("不要世代ディレクトリの列挙に失敗しました", it) }
    }

    private fun findResumableStagingGeneration(): Pair<String, Path>? {
        val record = readGenerationRecord(paths.stagingGenerationFile) ?: return null
        if (record.minecraftVersion != minecraftVersion) return null
        val dir = runCatching { paths.generationDir(record.generationId) }.getOrNull() ?: return null
        if (!Files.isDirectory(dir)) return null
        val manifest = IconManifestIndex.load(
            manifestFile = paths.manifestFile(dir, minecraftVersion),
            generationId = record.generationId,
            expectedVersion = minecraftVersion
        )
        if (manifest != null && manifest.complete) return null
        return record.generationId to dir
    }

    private fun restoreIdleOrReadyState(lastError: String?) {
        val active = activeIndexRef.get()
        val hasIncomplete = findResumableStagingGeneration() != null
        updateState { current ->
            IconServiceState(
                phase = if (active != null) IconServicePhase.READY else IconServicePhase.IDLE,
                activeGenerationId = active?.generationId,
                activeIconCount = active?.succeededEntries?.size ?: 0,
                hasIncompleteGeneration = hasIncomplete,
                progress = null,
                diagnostic = current.diagnostic,
                lastError = lastError
            )
        }
    }

    private fun restoreFailureState(message: String, diagnostic: DiagnosticAnalysis?) {
        val active = activeIndexRef.get()
        val hasIncomplete = findResumableStagingGeneration() != null
        updateState {
            IconServiceState(
                phase = if (active != null) IconServicePhase.READY else IconServicePhase.FAILED,
                activeGenerationId = active?.generationId,
                activeIconCount = active?.succeededEntries?.size ?: 0,
                hasIncompleteGeneration = hasIncomplete,
                progress = null,
                diagnostic = diagnostic,
                lastError = message
            )
        }
    }

    private fun currentPlaceholderReason(): PlaceholderReason = when (stateRef.get().phase) {
        IconServicePhase.DIAGNOSING, IconServicePhase.GENERATING -> PlaceholderReason.GENERATING
        IconServicePhase.PREREQUISITE_NOT_MET -> PlaceholderReason.PREREQUISITE_NOT_MET
        IconServicePhase.FAILED -> PlaceholderReason.FAILED
        else -> if (offline) PlaceholderReason.OFFLINE_UNAVAILABLE else PlaceholderReason.NOT_GENERATED
    }

    private fun loadCachedOrDiskImage(index: IconManifestIndex, entry: ManifestIconEntry): Image? {
        val cacheKey = ImageCacheKey(
            minecraftVersion = index.minecraftVersion,
            canonicalId = entry.canonicalId,
            size = iconSize,
            sha256 = entry.sha256
        )
        synchronized(cacheLock) {
            if (closed.get() || activeIndexRef.get() !== index) return null
            imageCache[cacheKey]?.let { return it.image }
        }

        val pngPath = index.resolvePngPath(entry) ?: return null
        val loaded = runCatching { imageLoader(pngPath) }
            .onFailure { logger.warn("アイコン PNG の読込に失敗しました: {}", pngPath, it) }
            .getOrNull()
            ?.takeIf { !it.isError }
            ?: return null

        val weight = estimateImageBytes(loaded)
        synchronized(cacheLock) {
            if (closed.get() || activeIndexRef.get() !== index) {
                return null
            }
            if (weight <= maxCacheBytes) {
                imageCache.remove(cacheKey)?.let { cachedBytes -= it.weight }
                imageCache[cacheKey] = CachedImage(loaded, weight)
                cachedBytes += weight
                while (imageCache.size > maxCacheEntries || cachedBytes > maxCacheBytes) {
                    val oldest = imageCache.entries.iterator()
                    if (!oldest.hasNext()) break
                    cachedBytes -= oldest.next().value.weight
                    oldest.remove()
                }
            }
        }
        return loaded
    }

    private fun clearMemoryCache() {
        synchronized(cacheLock) {
            imageCache.clear()
            cachedBytes = 0L
        }
    }

    private fun commitState(newState: IconServiceState, allowWhenClosed: Boolean = false): IconServiceState? {
        return synchronized(stateLock) {
            if (closed.get() && !allowWhenClosed) {
                return@synchronized null
            }
            stateRef.set(newState)
            newState
        }
    }

    private fun updateState(transform: (IconServiceState) -> IconServiceState) {
        val committed = synchronized(stateLock) {
            if (closed.get()) return@synchronized null
            val next = transform(stateRef.get())
            stateRef.set(next)
            next
        }
        committed?.let(::notifyListeners)
    }

    private fun notifyListeners(state: IconServiceState) {
        listeners.forEach { listener ->
            runCatching { listener(state) }
                .onFailure { logger.warn("ItemIconService リスナー通知で例外が発生しました", it) }
        }
    }

    private fun readGenerationRecord(file: Path): GenerationRecord? {
        if (!Files.isRegularFile(file)) return null
        return runCatching {
            json.decodeFromString<GenerationRecord>(Files.readString(file))
        }.onFailure { error ->
            logger.warn("世代メタデータの読込に失敗しました: {}", file, error)
        }.getOrNull()
    }

    private fun writeGenerationRecordAtomically(file: Path, record: GenerationRecord) {
        val parent = file.toAbsolutePath().normalize().parent
            ?: throw IOException("親ディレクトリを解決できません: $file")
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, file.fileName.toString(), ".tmp")
        try {
            val bytes = json.encodeToString(record).toByteArray(Charsets.UTF_8)
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    channel.write(buffer)
                }
                channel.force(true)
            }
            moveWithRetry(tmp, file)
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private fun moveWithRetry(source: Path, target: Path) {
        var lastError: IOException? = null
        for (attempt in 0 until ATOMIC_MOVE_MAX_ATTEMPTS) {
            try {
                try {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (e: AccessDeniedException) {
                lastError = e
                if (attempt + 1 < ATOMIC_MOVE_MAX_ATTEMPTS) {
                    Thread.sleep(25L * (attempt + 1))
                }
            }
        }
        throw lastError ?: IOException("ファイルの原子的移動に失敗しました: $target")
    }

    private data class ImageCacheKey(
        val minecraftVersion: String,
        val canonicalId: String,
        val size: Int,
        val sha256: String
    )

    private data class CachedImage(val image: Image, val weight: Long)

    @Serializable
    private data class GenerationRecord(
        val generationId: String,
        val minecraftVersion: String,
        val updatedAt: String
    )

    companion object {
        /** 対象の Minecraft バージョン。 */
        const val TARGET_MINECRAFT_VERSION: String = "1.21.11"

        /** 生成するバニラアイコンの既定サイズ（px）。 */
        const val DEFAULT_ICON_SIZE: Int = 64

        /** 部分失敗・間欠失敗時の自動 Resume 上限回数。 */
        const val MAX_AUTO_RESUME_ATTEMPTS: Int = 1

        private const val DEFAULT_MAX_CACHE_ENTRIES: Int = 512
        private const val DEFAULT_MAX_CACHE_BYTES: Long = 32L * 1024L * 1024L
        private const val DEFAULT_PROGRESS_THROTTLE_MILLIS: Long = 100L
        private const val DEFAULT_HEAD_SKIN_DEBOUNCE_MILLIS: Long = 500L
        private const val PLAYER_HEAD_VANILLA_ID: String = "player_head"
        private const val CLOSE_WAIT_TIMEOUT_SECONDS: Long = 45L
        private const val ATOMIC_MOVE_MAX_ATTEMPTS: Int = 3

        private val logger = LoggerFactory.getLogger(ItemIconService::class.java)
        private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

        private val sharedLock = Any()
        @Volatile
        private var sharedInstance: ItemIconService? = null

        /**
         * アプリケーション寿命で共有する [ItemIconService] インスタンスを返す。
         */
        fun shared(): ItemIconService {
            sharedInstance?.let { return it }
            return synchronized(sharedLock) {
                sharedInstance ?: ItemIconService().also { sharedInstance = it }
            }
        }

        /**
         * 共有 [ItemIconService] が初期化済みであれば終了し、参照を解放する。
         * `MainApp.stop()` から呼び出して孤児コンテナ・VM/WSL リースを残さない。
         */
        fun closeSharedIfInitialized() {
            val instance = synchronized(sharedLock) {
                val current = sharedInstance
                sharedInstance = null
                current
            }
            instance?.close()
        }

        internal fun replaceSharedForTest(instance: ItemIconService?): ItemIconService? {
            return synchronized(sharedLock) {
                val previous = sharedInstance
                sharedInstance = instance
                previous
            }
        }

        internal fun isAutoResumableFailure(error: Throwable): Boolean {
            val chain = collectErrorChain(error)
            for (cause in chain) {
                if (isCancelledException(cause)) return false
                if (cause.javaClass.simpleName == "ManagedBusyFailure") return false
                val code = (cause as? McIconException)?.code()?.uppercase(Locale.ROOT).orEmpty()
                if (code in NON_RETRYABLE_CODES) return false
                val message = (cause.message ?: "").lowercase(Locale.ROOT)
                if (NON_RETRYABLE_KEYWORDS.any { message.contains(it) }) return false
            }
            return true
        }

        internal fun extractMeaningfulMessage(error: Throwable): String {
            val chain = collectErrorChain(error)
            val specific = chain.lastOrNull { cause ->
                val msg = cause.message?.trim().orEmpty()
                msg.isNotEmpty() && msg != "Input/output operation failed"
            }
            return specific?.message?.trim()
                ?: error.message?.trim()?.takeIf { it.isNotEmpty() }
                ?: error.javaClass.simpleName
        }

        internal fun findMcIconErrorCode(error: Throwable): String? =
            collectErrorChain(error).firstNotNullOfOrNull { (it as? McIconException)?.code() }

        private fun collectErrorChain(root: Throwable): List<Throwable> {
            val visited = IdentityHashMap<Throwable, Boolean>()
            val result = mutableListOf<Throwable>()
            fun visit(t: Throwable?) {
                if (t == null || visited.put(t, true) != null) return
                result.add(t)
                visit(t.cause)
                t.suppressed.forEach(::visit)
            }
            visit(root)
            return result
        }

        // mcicon-core:1.1.3 に実在する非再試行エラーコードのみを列挙する
        private val NON_RETRYABLE_CODES = setOf(
            "MANAGED_SETUP_REQUIRED",
            "MANAGED_RUNTIME_INVALID",
            "MANAGED_OWNERSHIP_MISMATCH",
            "MANAGED_BUSY",
            "CANCELLED",
            "OUTPUT_MISMATCH",
            "OUTPUT_EXISTS",
            "OUTPUT_BUSY",
            "OFFLINE_CACHE_MISS",
            "UNSUPPORTED_VERSION",
            "UNVERIFIED_VERSION",
            "ADAPTER_UNAVAILABLE",
            "WORKER_NOT_FOUND",
            "WORKER_INVALID",
            "WORKER_CONTEXT_MISMATCH",
            "UNSAFE_PATH",
            "GENERATOR_CLOSED",
            "DOCKER_UNAVAILABLE",
            "DOCKER_IMAGE_UNAVAILABLE"
        )

        private val NON_RETRYABLE_KEYWORDS = listOf(
            "managed_setup_required",
            "cancelled",
            "canceled",
            "no space left",
            "not enough space",
            "insufficient space",
            "disk space",
            "空き容量",
            "容量不足",
            "signature",
            "署名",
            "trust-set",
            "checksum",
            "sha-256",
            "hash mismatch",
            "guest実容量",
            "hostのjob memory予算"
        )

        private fun isCancelledException(error: Throwable): Boolean {
            if (error is InterruptedException || error is CancellationException) return true
            if (error is McIconException && error.code().equals("CANCELLED", ignoreCase = true)) return true
            return false
        }

        private fun unwrapException(error: Throwable): Throwable {
            var current = error
            while (current is CompletionException && current.cause != null) {
                current = current.cause!!
            }
            return current
        }

        private fun estimateImageBytes(image: Image): Long {
            val width = image.width.toLong().coerceAtLeast(1L)
            val height = image.height.toLong().coerceAtLeast(1L)
            return width * height * 4L
        }

        private fun defaultManagedOptionsWithRuntimeRoot(runtimeRoot: Path): ManagedOptions {
            val defaults = ManagedOptions.defaults()
            if (defaults.runtimeRoot().toAbsolutePath().normalize() == runtimeRoot.toAbsolutePath().normalize()) {
                return defaults
            }
            return ManagedOptions(
                runtimeRoot,
                defaults.preparationTimeout(),
                defaults.startupTimeout(),
                defaults.itemTimeout(),
                defaults.containerMemoryMiB(),
                defaults.heapMemoryMiB()
            )
        }

        private fun loadImageFromPath(path: Path): Image =
            Files.newInputStream(path).use { Image(it) }

        private fun loadBundledImage(resourcePath: String): Image {
            PreviewResources.ensureVerified()
            val stream = ItemIconService::class.java.classLoader.getResourceAsStream(resourcePath)
                ?: error("同梱アイコン記号が見つかりません: $resourcePath")
            return stream.use { Image(it) }.also { image ->
                check(!image.isError) { "同梱アイコン記号を読み込めませんでした: $resourcePath" }
            }
        }
    }
}
