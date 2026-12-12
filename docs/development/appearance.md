# 外観と共通配色

上部「設定」→「外観」でライト・ダークを選択すると、表示中の画面・確認ダイアログ・Popupへ即時反映し、config.jsonのthemeへLIGHT/DARKを保存します。次の起動でも同じ配色を使用します。
既存設定にthemeがない場合はDARKを使用し、監視間隔・一覧の展開状態・履歴UUID表示の値を保持します。未知のtheme値は既存JSON読込と同様にデコード失敗となり、JsonFileHandlerの既定値処理に従います。

配色はAtlantaFX 3.0.0の`PrimerLight`・`PrimerDark`をユーザーエージェントスタイルシートとしてアプリ全体へ適用し、その上へ`theme.css`（`widgets.css`経由で共通CSS一式）をSceneごとに重ねます。`variables.css`の`.root.theme-light`・`.root.theme-dark`がWorkbench Calmの色トークン（面4段階`-c-bg`・`-c-surface`・`-c-surface-2`・`-c-surface-3`、境界、文字3段階、インディゴの強調色、成功・警告・エラーとその薄色、フォーカスの輪、画像下地、影）を定義し、AtlantaFXの`-color-*`と画面別CSSが参照する従来名（`-fx-text-color`・`-fx-bg-deep`など）をこのトークンへ割り当てます。Minecraftデータの指定文字色、カラープレビュー、ゲーム内表示を再現するプレビュー画像の黒背景はテーマ色へ置き換えません。

文字は同梱のNoto Sans JP（Regular・Bold）を本文13pxで使い、`ThemeManager`の初回参照時に登録します。段階は`.title-1`（26px）、`.title-2`（20px）、`.title-3`（15px）、`.text-small`（12px）、`.text-caption`（11px）、`.text-rail`（10px）で、IDやコードは`.mono`でJavaFXの論理フォント`Monospaced`を使います。入力欄とボタンは高さ30px・角丸6px・枠1pxを基準とし、フォーカスは強調色の枠と外側3pxの半透明の輪（`-c-focus`）で示します。

`Utility.createScene`とAlertの共通スタイルから`ThemeManager.apply`を呼び、表示時のWindow一覧で独自Stage・Dialog・Tooltipも適用します。Scene差替時も反映し、非表示になったWindowのScene監視は解除します。EXTENDED枠の標準ボタン配色にはHeaderBarのsystemColorSchemeを使用し、OS標準の形状・操作は維持します。

スクロールバーはopacityと占有寸法だけを0にし、ScrollPaneやVirtualFlow、値変更、wheel・trackpad・キー操作を維持します。入力欄へフォーカスが移ると、祖先ScrollPaneの表示範囲へ入るように位置を調整します。データ一覧の仮想化と既存選択処理を変更しません。

## 共通部品

`ui.component`の部品は色をCSSクラスとトークンだけで指定し、テーマの切替えへそのまま追従します。

- ボタン: `.btn`（28px）・`.btn-lg`（38px・角丸8px）・`.btn-sm`（24px）で寸法を、`.btn-primary`（強調色の塗り・白文字）・`.btn-ghost`（枠と下地なし）・`.btn-danger`（危険色の文字と枠）・`.btn-danger-solid`（危険色の塗り）で種類を指定します。`.btn`を付けない`.button`は入力欄と同じ30pxです。
- 図柄: `AppIcons.create`でMaterial Design Icons 2の`FontIcon`を作り、寸法はレール20・ツールバーと見出し16・一覧14・チップ12を使います。色はボタン・チップ・通知帯などのCSSが`-fx-icon-color`で文字色に合わせます。図柄だけのボタンは`AppIcons.graphicOnly`で作り、`text`に操作名を残したまま`ContentDisplay.GRAPHIC_ONLY`と同じ文言のツールチップで表示します。
- `StatusChip`: `DocumentStatus`の6種（未保存・このPCに保存済み・サーバー基準と一致・反映基準未取得・結果不明・反映確認中）を、点・チェック・警告図柄・進捗の形と文言で示します。
- `InfoBarView`・`InfoBarStack`: warning・danger・infoの通知帯です。範囲・本文・右端の操作を並べ、`InfoBarStack`は2本を超える分を2本目の「ほか n 件」に畳みます。
- `ToastView`（角丸10px・中の影）、`KeycapLabel`（`.kbd`、等幅11px・下枠2px）、`CardView`（角丸8px・影なし。`collapsible`で見出しのボタンから折りたたみ）を使います。表示位置や表示時間は置く画面が決めます。

`ItemIconSlotView`は`IconSlotSize`の寸法（IDタブ16・ツリー20・プレビュー20・一覧24/32・作業台36（枠52）・結果44（枠68）・概要64）で、`IconSlotState`の5状態を表示します。

- `Ready`: 画像を元の寸法の整数倍（元が大きいときは整数分の1）へ最近傍で変換し、余白で枠に合わせます。変換した画像は`(imageKey, 寸法)`ごとに共有します（最大1024件）。`imageKey`は画像の内容が変わるたびに別の値にします。
- `Generating`: 左から右へ流れる明暗を出します。すべての枠で1つの`Timeline`を共有し、表示中のWindowにない枠・`visible`が`false`の枠は購読を外します。購読がなくなるか、購読するすべての枠のSceneが動きを減らす設定（`Scene.preferences.reducedMotion`）なら`Timeline`を止め、明暗を静止表示にします。祖先ノードの`visible`は監視しません。
- `Ungenerated`・`Failed`: 同梱の`images/preview/item.png`を無彩色にして表示します。短縮ID（先頭8文字）は外寸48px以上の枠か作業台スロットのときだけ重ねます。`Failed`は右上にdangerの点を足し、`message`をツールチップに出します。
- `Missing`: `images/preview/missing.png`とdangerの破線枠を出し、`detail`をツールチップに出します。

## 検証

設定の既定値・既存項目保持・保存形式、開いたScene/Alert/Tooltipへの追従、Window監視の解除/再表示、一万件一覧での非表示bar・wheel/キー・末尾選択/仮想化、表示外のエラー入力欄へのフォーカスを回帰テストで確認します。
実機は専用home/appdataとローカルデータを用い、通常・開発版それぞれで両テーマと再起動、既存Editor・確認画面・hover、HiDPIの見た目と終了を確認します。外部サーバー接続、jpackage、OS設定変更を含めません。

Windowsの通常版は639件（628成功・11skip）、開発版は45件（44成功・1skip）、macOSの通常版は639件（617成功・22skip）、開発版は45件（44成功・1skip）で失敗0です。skipは既存のOS限定・実外部接続等の試験です。追加した設定3件とJavaFX6件は両OSで全件成功しました。両OSで通常・開発版のbuild/installDistと配布内容検査を完了しました。

専用home/appdataの実Stageで外観Dialogからの即時保存、再起動保持、4Editorの両テーマとオフライン編集・保存・再読込、正常終了を確認しました。Windowsは100/150/200%、macOSは実outputScale 2.0で確認し、Scene.snapshotも両テーマで確認しています。確認Dialog・Tooltip・hover・一万件一覧のVirtualFlowへのScrollEventとEndキー・選択/フォーカス可視・表示外入力欄へのスクロールはJavaFX回帰試験で確認しました。

標準OSボタンの配色はHeaderBar.systemColorSchemeの適用値を検証しました。物理トラックパッドの操作感と標準ボタンの実pixel配色は未確認です。OSのドラッグ/Snap popup/システムメニュー開閉/異DPI間移動やstandalone MacのOS表示名は#245から引き継ぐ制約で、本Issueの成功へ置き換えません。

テーマ変更後のCSS反映は次pulseを待って検査します。同一FXコール内で連続切替えした直後のsnapshotを描画完了の証拠にはしません。

通常の本体・developmentのGradle testタスクも、temporaryDir下へuser.home/LOCALAPPDATA/APPDATA/XDG_CONFIG_HOMEを固定します。設定を書き換えるFX試験は保存先が指定の隔離root配下であることを設定読込前に検査し、隔離設定なしのIDE等の起動では保存前に停止します。外部integrationのopt-in値は変更しません。
