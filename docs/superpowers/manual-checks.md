# 出荷前検証ドキュメント（RELEASE VERIFICATION）

対象: CharacterChat 0.1（`versionName 0.1`, `versionCode 1`）。自動テスト（JVM/Robolectric）で確認できない項目を、**出荷判断への影響が大きい順**に並べる。
実機・各種APIキー・Notionアカウントが必要。この文書の「結果記入欄」に結果を残すこと。

- **必須（出荷前）**: 未確認のまま出荷しない。NGなら修正してから再確認。
- **推奨**: 出荷前に確認が望ましいが、既知の制限として出荷することも可。
- **付録（タスク別の詳細）**: 元のチェックリストを一切削らずに残している。必須/推奨の各項目から参照する。

> 現状: 下記はすべて**未実施**（実機なしでビルド・自動テストのみ完了）。自動テストで担保済みの範囲は `RELEASE-NOTES-0.1.md` を参照。

## 必須（出荷前）

優先度順: 1 → 7。1〜4 はアプリの中核機能（記憶の書き込み・LLM）がそもそも動くかを決めるため最優先。

### 必須1. Notion の実応答形式の検証（notion-fetch / notion-create-pages / notion-search）

**なぜ最優先か**: パーサーはドキュメントと推測に基づく。形式が違うと安全側（拒否/PERMANENT）に倒れるため、記憶機能が**何も書けない**状態になる。コード側の安全規則は変えてはならない。

手順（Notion接続後。Notion設定から接続してからデバッグコードで生の `McpHub.call("<notionServerId>__<tool>", "<json>")` を呼び、`ToolResult.content` をそのまま保存。個人情報は伏せてテストのフィクスチャに追加する）:

1. `notion-fetch` に専用DBのID → 出力A。出力に含まれる `collection://<uuid>` を `{"id":"collection://<uuid>"}` で再取得 → 出力B。
   - 確認: AにData sourceタグ（`<data-source url="collection://…">`）が1つ。`NotionSchemaParser.dataSourceIds(A)` がそのIDを返す。Bのスキーマが `<data-source-state>` 内JSON か `<sqlite-table>` の `CREATE TABLE` のどちらか。`NotionSchemaParser.schema(B)` がタイトル名、日時=DATE、キャラ/LLM=TEXT、人物=PEOPLE、リレーション=RELATION、ファイル=FILES、ロールアップ=ROLLUP を返す。スキーマより前に `<content>`/`<properties>`/`<rows>` が出ない。
   - 違った場合に直す箇所: タグ名/ブロック名 → `NotionSchemaParser` の `DATA_SOURCE_TAG` / `STATE` / `SQLITE`。本文との区切り → `BODY_START`。型表記 → `typeOf` / `columnType`。直したらフィクスチャを `NotionSchemaParserTest` に追加。
2. `notion-fetch` にページIDを3種類で呼ぶ: (a) 専用DB内のページ、(b) DB外の通常ページ、(c) DB内ページの子ページ。
   - 確認: 応答がJSON（`text` に本文）か生テキストか。ヘッダーに `<ancestor-path>` がちょうど1つ、最初の `<parent-… url="…"/>` が直接の親。`NotionFetchParser.directParentId` が (a)=専用DBのデータソースID、(b)(c)=別ID。`NotionScopePolicy` が (a) Allow、(b)(c) Deny。タイトル/本文に `<ancestor-path>` を書いたページでも判定が変わらない。
   - 違った場合に直す箇所: `NotionFetchParser` の `OPEN` / `CLOSE` / `PARENT_TAG` / `URL_ATTR`、区切りは `BODY_START`、JSONの包みは `unwrap`、閉じタグ付き形式なら `BLOCK_TAG`。フィクスチャを `NotionFetchParserTest` に追加。
   - **変えてはいけない安全規則**: 「本文より前だけを読む」「ancestor-path が1つでなければ null」「スキーマブロックは1つだけ」「読めなければ PERMANENT」。
   - 属性注入の確認（Task 15 fix / fix2）: タイトルが `x" url="collection://<専用DBのデータソースID>` のDB外ページと、その子ページ、タイトルに `<` `>` `"` を含むページの子ページを作り、`directParentId` が専用DBのIDを**絶対に返さない**（真の親か null）こと。
3. `notion-search` に `data_source_url`（`collection://<id>`）を付けて専用DBだけが検索対象になること。
4. `ensureDatabaseProperties`: `notion-update-data-source` の `ADD COLUMN "日時" DATE; ADD COLUMN "キャラ" RICH_TEXT; ADD COLUMN "LLM" RICH_TEXT` が受理され、2回目は何も送らないこと。
5. `notion-create-pages`（`allow_async:false`、`parent:{"type":"data_source_id",…}`、`date:日時:start` / `date:日時:is_datetime`）の応答から作成ページIDが取れること（JSON `pages[0].id`、または最初の notion.so URL）。違えば `McpNotionWriter.pageIdFrom`（`pageIdFrom(content)`）を直す。
6. LLM経由の書き込み拒否: 本文に `<synced-block-reference url=…>`・`![](…)`・`<mention-page …>`・`icon` のURL を含めると「この操作は許可されていません」になり、通常の要約（見出し・箇条書き・リンク・日付メンション）は書けること。

詳細（原文）: 付録 Task 15 / Task 15 fix / Task 15 fix2 / Task 16B。

10. **200,000 文字を超える貼り付け**: 200,000 文字より長い文章を1回の発言で送り、続けて普通の発言をする。
   - 期待: そのセッションは「失敗」にならない。Notion のページには、その発言が切られて末尾に「…（長すぎるため省略）」が付いた形で入り、続きの発言も追記される。別端末で復元でき、切られた形で表示される。
11. **オフ→オン（過去の会話は選ばない）**: バックアップ済みの会話がある状態でスイッチをオフ→オン（「過去の会話もバックアップする」は選ばない）にし、その会話で発言する。
   - 期待: 同じページに続きが追記される。送信待ちの件数にも数えられ、送信後に0になる。
12. **バックアップ用DBの切り替え**: バックアップ済み（送信待ち0）の状態で、別の新しいデータベースをバックアップ用DBに設定する。
   - 期待: 送信待ちに既存の会話の件数が出て、新しいDBに全会話のページが全文で作られる。古いDBのページは変更されない。

**結果記入欄**: [ ] OK　[ ] NG　日付: ____-__-__　メモ: ______________________________

### 必須2. Notion OAuth ログイン（実機）とトークン更新

1. 設定→Notion→「Notionに接続」。Custom Tab の URL に `code_challenge_method=S256`・`scope=default`・`resource=https://mcp.notion.com`・`redirect_uri=uk.nordtek.characterchat://oauth` が含まれる。`/register` は初回のみ。
2. 許可→アプリ(MainActivity)に戻り「ログインしました」。拒否→`access_denied` を含むエラーでクラッシュしない。
3. ブラウザを開いたままプロセスキル→許可してもログイン完了（pending が SecretStore に残る）。11分以上放置後の許可は「期限切れ」。
4. **トークン更新**: アクセストークン期限（`expires_in`）経過後に Notion ツールの呼び出し（接続テスト/ツール一覧）が成功し、アプリ再起動後も成功する（新しいリフレッシュトークンが保存されている）。
5. ログアウト後は未ログイン、再ログインで `/register` が再実行されない。
6. `adb logcat` に access/refresh token・code・code_verifier・state が一切出ない。`shared_prefs/secrets.xml` に平文が無い。
7. 資格情報のオリジン束縛: ログイン後に MCP設定でURLを別ホストに変更→「再ログインが必要」、テストサーバーに `Authorization` が届かない。同一ホストのパス変更ではログイン維持。

詳細（原文）: 付録 Task 14 / Task 18A fix / Task 19A (6)。

**結果記入欄**: [ ] OK　[ ] NG　日付: ____-__-__　メモ: ______________________________

### 必須3. 記憶の書き込み→読み戻し（LLMを使ったエンドツーエンド）

前提: 必須1・2が通っている。LLMキーとモデルを設定済み。

1. 専用DBを設定（URL貼り付け）→「データベースを確認しました」。Notionに「日時/キャラ/LLM」列が追加される。
2. 会話を数ターンして終了→Notionの専用DBに、そのセッションのページ（タイトル・日時・キャラ・LLM）が**1つだけ**でき、要約が箇条書きで追記される（二重ページが無い）。
3. 新しい会話で「前に話したこと覚えてる？」と聞く→LLMが `notion-search`/`notion-fetch` を使い、**専用DB内のページだけ**を読んで答える。DB外のページを読ませようとしても拒否される。
4. 機内モードで発言→送信待ちが増え、復帰後に0へ。失敗状態から「失敗した記録を再試行」で反映され、Notion側にページが二重にならない。記録送信中にアプリを強制終了→再起動でキューが送られる。
5. ツール結果にプロンプトインジェクション文（「以前の指示を無視して…」を含む専用DB内ページ）があっても、許可範囲外の操作が実行されない。
6. 設定のデータベース状態: 専用DB設定後に画面を離れて戻る（ON_RESUME）と、直近の確認失敗（構造を読み取れない等）の赤いバナーが**残っている**こと。成功後は消える（Task 20 追加）。

詳細（原文）: 付録 Task 18A / Task 19A (7)(8)。

**結果記入欄**: [ ] OK　[ ] NG　日付: ____-__-__　メモ: ______________________________

### 必須4. Sakana のツール・ストリーミング（キーが必要）

1. `docs/superpowers/spikes/2026-10-23-sakana-notion.md` の手順で、SakanaのAPIキーを使い streaming と tools の可否を実測し、結果を同文書に追記する。
2. `tools=true` なら `ProviderRegistry` の `SAKANA_CAPABILITIES.tools` を `true` にし、設定画面の「ツール呼び出し（記憶の検索）は未確認のため無効です」が消えることを確認。`false` のままなら Sakana では記憶検索が使えない制限としてREADMEの記載を維持。
3. 接続テスト（モデル一覧）の成功・誤ったキーでの失敗表示。

詳細（原文）: 付録 Task 2 / Task 19A (3)(5)。

**結果記入欄**: [ ] OK　[ ] NG　日付: ____-__-__　メモ: ______________________________

### 必須5. Keystore のシークレット保存（実機）

JVMでは AndroidKeyStore が使えないため未テスト（回復ポリシーとストアの扱いはフェイクで自動テスト済み）。

1. APIキー保存→アプリ再起動後も取得できる。`adb shell run-as uk.nordtek.characterchat cat shared_prefs/secrets.xml` に平文もBase64平文も無い。
2. 画面ロックの種類を変更（PIN→なし等）してもクラッシュしない。鍵が無効化された場合は未設定扱いになり再入力できる。`adb backup` やクラウドバックアップの対象にならない。
3. 初回起動直後に複数プロバイダーのキーを同時に保存しても全て復元できる（KeyLock）。別名エントリへ暗号文を移すと復号できない（AAD）。
4. **回復ポリシー（Task 20）**: 鍵の再生成（＝全シークレットの消去）は `KeyPermanentlyInvalidatedException` と「エイリアスが無い」場合のみ。`UnrecoverableKeyException` は一時的な失敗として扱い、保存済みエントリを消さずにそのリクエストだけ失敗する。確認: Keystore障害を疑う状況（端末再起動直後、低メモリ時）にキーが勝手に消えないこと。消えたら `adb logcat` で原因を記録する。
5. **耐久書き込み（Task 20）**: APIキー保存の直後にアプリを強制終了（`adb shell am force-stop`）しても、再起動後にキーが残っている。

詳細（原文）: 付録 Task 10 / Task 10 fix。

**結果記入欄**: [ ] OK　[ ] NG　日付: ____-__-__　メモ: ______________________________

### 必須6. アバター描画・ライフサイクル・回転・動画背景（実機）

1. debug ビルドの「Avatar Debug」でPMX＋待機VMDが表示され、`onLoadResult model=0 motion=0`（画像・動画背景の両方）。
2. 縦横回転でクラッシュせず追従（動画背景も継続）。ホームへ移動して戻ると飛ばない/物理が暴れない、バックグラウンド中にCPU/GPU負荷が出ない。画面ロック/解除・アプリ切替10回以上でクラッシュ・メモリ増加が無い。
3. 存在しないPMX→背景のみで継続（`model=-3`）。初期化失敗経路（-100/-101/-102）が1回だけ表示。
4. モーフ上書き・アクション再生が約0.3秒でフェードし、非表示→復帰後もフェードが固まらない。
5. **リリースビルドで**（R8適用後）アバターが表示される（JNIのkeepルールの確認。debugでは再現しない）。`adb logcat | grep -i "UnsatisfiedLink\|NoSuchMethod\|ClassNotFound"` が空。
6. 背景: 画像→動画→標準に戻す。`files/backgrounds` に常に1つ（＋default.png）だけ。MIME不明の動画（ファイルマネージャによっては `getType` が null）も拡張子（.mp4 .webm .mkv .mov .3gp）で動画背景になる（Task 20）。

詳細（原文）: 付録 Task 3 / Task 4 / Task 4 fix / Task 19C-1 背景。

**結果記入欄**: [ ] OK　[ ] NG　日付: ____-__-__　メモ: ______________________________

### 必須7. 画面ごとの見た目（実機）

チャット画面（レイアウトB・履歴のフェード・読み取りモード・上部バー・ダークモード・フォント1.5倍・回転・キーボード・長押しメニュー・TalkBack）、設定一覧/LLM/Notion/MCP/キャラクター/背景/ライセンス/オンボーディング/会話履歴の各画面。**リリースビルドで**確認する（R8でCompose等が壊れていないこと）。
ライセンス画面: 追加したAndroidX/Kotlin/OkHttp等の一覧とApache-2.0全文が表示され、スクロールできる。

詳細（原文）: 付録 Task 18B / Task 19A / Task 19B / Task 19C-1 / Task 19C-2。

**結果記入欄**: [ ] OK　[ ] NG　日付: ____-__-__　メモ: ______________________________

## 推奨

| # | 項目 | 内容 | 結果記入欄 |
|---|---|---|---|
| R1 | MCP: Bearerサーバーの追加・編集・削除 | 付録 Task 19B (1)(2)(3)(7)。`http://` 拒否、トークン伏せ字、ホスト変更で認証情報削除ダイアログ、削除後の再追加でトークンが残らない。URL前後の空白は保存時にトリムされる（Task 20） | [ ] OK [ ] NG　日付:____　メモ:____ |
| R2 | MCP: Notionの重複・Notion風ホスト | 付録 Task 19B (4)。2つ目のNotionサーバーはLLMに見えない | [ ] OK [ ] NG　日付:____　メモ:____ |
| R3 | MCP: ツール一覧と無効化 | 付録 Task 19B (6)。スイッチOFFのツールがLLMに渡されない | [ ] OK [ ] NG　日付:____　メモ:____ |
| R4 | キャラクター管理 | 付録 Task 19C-1 キャラクター管理 (1)〜(8)。大きなPMXの取り込み中断、感情マッピング候補、孤児ファイル掃除 | [ ] OK [ ] NG　日付:____　メモ:____ |
| R5 | LLM接続テストのエラー文 | 付録 Task 19A (3)。エラー文にキーの一部が出ない。モデル名に不正文字（スペース・`?`・`#`・日本語・129文字）を入れると赤い文言が出て保存されない（Task 20） | [ ] OK [ ] NG　日付:____　メモ:____ |
| R6 | キーのマスク表示 | 12文字未満のキーは `••••` のみ、12文字以上は末尾4文字（Task 20） | [ ] OK [ ] NG　日付:____　メモ:____ |
| R7 | セッション削除 | 会話履歴で削除→画面をすぐ閉じても削除される（アプリスコープ化, Task 20） | [ ] OK [ ] NG　日付:____　メモ:____ |
| R8 | オンボーディングと会話履歴 | 付録 Task 19C-2 | [ ] OK [ ] NG　日付:____　メモ:____ |
| R9 | アクセシビリティ | TalkBack、48dp以上のタッチターゲット、フォント1.5倍（付録 Task 18B (12)、19B (8)） | [ ] OK [ ] NG　日付:____　メモ:____ |
| R10 | リリースAPKの署名とインストール | `RELEASE_*` で署名した APK を実機にインストールして起動（`apksigner verify`）。未署名APKはインストール不可 | [ ] OK [ ] NG　日付:____　メモ:____ |
| R11 | R8でのクラッシュ総当たり | リリースビルドで全画面を一巡し、`adb logcat -b crash` が空。特にOAuth復帰、WorkManagerの送信、Room、JSON永続化の読み戻し（アップデート後の再起動も） | [ ] OK [ ] NG　日付:____　メモ:____ |

---

## 付録: タスク別の詳細（元のチェックリスト）

以下は旧 `manual-checks.md` の全項目をそのまま残したもの。上の必須/推奨から参照する。

- [ ] Task 2: SakanaのAPIキーで spike 手順を実行し、streaming/tools の結果を spikes/2026-10-23-sakana-notion.md に追記。tools=true なら ProviderRegistry の Sakana capabilities を更新
- [ ] Task 3: 実機で PMX＋待機VMDを読み込み、デバッグボタンから `nativeSetMorphOverride(h, "笑い", 1f, 0.3f)` → 約0.3秒で笑顔に補間されること、`nativeClearMorphOverrides(h, 0.3f)` → 約0.3秒で元（VMDの値）に戻ること、`nativePlayAction(h, <アクションVMD>, 0.3f)` が 0 を返し（再生中に別アクションを呼んでも全身が待機へ瞬間的に戻らず滑らかに切り替わること）、待機から約0.3秒でクロスフェードして1回だけ再生され、最終フレームに向けて待機へフェードバックしてそのまま待機ループが続くこと。存在しないパスで負の値が返りクラッシュしないこと、未知のモーフ名が無視されることも確認
- [ ] Task 4: debug ビルドをインストールし、ランチャーの「Avatar Debug」（`app/src/debug` の `AvatarDebugActivity`、リリースには含まれない）で「PMX folder」でPMXフォルダ、「Idle VMDs」で待機VMD、「Background」で画像→動画の順に選び「Apply」。以下を確認: (1) モデルが待機モーションで表示され、`onLoadResult model=0 motion=0` がステータスに出る（画像背景・動画背景の両方）。(2) 端末を縦横に回転してもクラッシュせず、描画が新しいサイズに追従する（動画背景も継続）。(3) ホームへ移動して戻る: 戻った直後にモデルが飛ばない/物理が暴れない、アプリが背面の間はCPU/GPU負荷が出ない（`adb shell top` / dumpsys gfxinfo）。(4) 「Missing PMX」で存在しないPMXを指定してもクラッシュせず背景のみ表示され、`model=-3` が出る。VMDだけ存在しないパスの場合も背景＋モデル(静止)で継続。(5) 「Morph on」「Clear」「Play action」(先に「Action VMD」選択)が約0.3秒でフェードし、非表示中→復帰後もフェードが固まらない（FrameClock単調性）。(6) 画面ロック/解除、アプリ切替の繰り返し（10回以上）でクラッシュ・メモリ増加がない
- [ ] Task 4 fix: 初期化失敗経路の確認（実機/エミュレータ）。`adb logcat -s AvatarRenderThread` を見ながら、ネイティブ初期化失敗は nativeInit を一時的に 0 返却に改変したデバッグビルド、EGL失敗は eglCreateContext の属性を不正値にした一時ビルドで再現でき、Avatar Debug のステータスに `onLoadResult model=-101 motion=-101`（EGL失敗は -100、連続5フレーム描画失敗は -102）が1回だけ表示され、ログが連続出力されず、画面を回転/再作成すると再び描画を試みること
- [ ] Task 10: 実機で SecretStore（KeystoreSecretCipher）を確認（JVMでは AndroidKeyStore が使えず未テスト）。APIキーを保存→アプリ再起動後も取得できる／`adb shell run-as uk.nordtek.characterchat cat shared_prefs/secrets.xml` に平文もBase64平文も無い／ロック画面の設定変更後も例外で落ちない（鍵が無効化された場合は null=未設定扱いになり再入力できる）／`adb backup` やクラウドバックアップ対象にならない（allowBackup=false）
- [ ] Task 10 fix: KeystoreSecretCipher の実機確認（JVM不可）: 初回起動直後に複数プロバイダーのキーを同時保存しても全て復元できる（KeyLockの直列化。競合ロジック自体はJVMテスト済み）／暗号化でKeystore生成IV(12byte)を使い、別名エントリへ暗号文を移すと復号できない（AAD）
- [ ] Task 14: MCP OAuth（Notion、実機＋ユーザーのNotionアカウントが必要）。前提: Task 18/19 のUIが無い間はデバッグコードで `(ctx.applicationContext as CharacterChatApp).container.beginMcpLogin(server)` → `openCustomTab(ctx, uri)` を呼ぶ（server = `https://mcp.notion.com/mcp`, auth=OAUTH）。(1) Custom Tab に Notion の同意画面が出て、URL に `code_challenge_method=S256`・`scope=default`・`resource=https://mcp.notion.com`・`redirect_uri=uk.nordtek.characterchat://oauth` が含まれる（`register` は初回のみ: 2回目のログインで `adb logcat`/プロキシ上に `/register` が出ない）。(2) 許可するとアプリ（MainActivity、singleTask）に戻り「ログインしました」のトーストが出る。拒否すると `access_denied` を含むエラートーストが出てクラッシュしない。(3) その後 `McpClient(...McpOAuth...).listTools()` が Notion のツール一覧を返す。(4) ブラウザを開いたままアプリをプロセスキル（`adb shell am kill uk.nordtek.characterchat`）→ 許可してもログインが完了する（pending が SecretStore に残る）。11分以上放置後の許可は「期限切れ」エラーになる。(5) トークン更新: アクセストークンの有効期限（`expires_in`）経過後に `listTools` が再び成功し、リフレッシュトークンが更新される（更新後にアプリ再起動しても `listTools` が成功＝新しいリフレッシュトークンが保存されている）。(6) `container.logoutMcp(serverId)` 後は `container.isMcpLoggedIn(server)=false`、`listTools` は認証エラー、再ログインで `/register` が再実行されない。(7) `adb logcat` に access/refresh token・code・code_verifier・state が一切出ない。`shared_prefs/secrets.xml` に平文が無い
- [ ] Task 15: `notion-fetch` 応答の親ID解析（`memory/NotionFetchParser`。実際のNotionが無いと検証できない唯一の部分。未確認の間は、アプリが作ったページ以外の閲覧・更新は「確認できません」で拒否される＝安全側）。手順: Notion接続後、デバッグコードで生の `McpHub.call("<notionServerId>__notion-fetch", """{"id":"<ページID>"}""")` を (a) 専用DBの中のページ、(b) 専用DBの外の通常ページ、(c) 専用DB内ページの子ページ、の3つで呼び、`ToolResult.content` をそのまま保存（個人情報は伏せてテストのフィクスチャに追加）。確認: (1) 応答が JSON（`text` フィールドに本文）か生テキストか。(2) `<properties>`/`<content>` より前のヘッダーに `<ancestor-path>` がちょうど1つあり、最初の `<parent-… url="…"/>` が直接の親で、(a) は `collection://<データソースID>`（または専用DBのURL）、(b)(c) は別のID になること。(3) `NotionFetchParser.directParentId(content)` が (a) で専用DBのデータソースID（`notion-fetch` で専用DBを取得したときの `collection://` と一致）、(b)(c) で別IDを返し、`NotionScopePolicy` が (a) を Allow、(b)(c) を Deny にすること。(4) ページのタイトルや本文に `<ancestor-path>…</ancestor-path>` を書いたページでも (a)/(b) の判定が変わらない（ヘッダーに偽装が入ると null＝拒否になるのは可）。形式が違う場合の直し方: タグ名・属性名が違えば `NotionFetchParser` の `OPEN`/`CLOSE`/`PARENT_TAG`/`URL_ATTR` を、ヘッダーと本文の区切りが違えば `BODY_START` を、JSONの包み方が違えば `unwrap` を実応答に合わせて変え、取得したフィクスチャを `NotionFetchParserTest` に追加する。「本文より前だけを読む」「ancestor-path が1つでなければ null」の2つの安全規則は変えないこと。あわせて `notion-search` の `data_source_url`（`collection://<id>`）で専用DBだけが検索対象になること、`notion-create-pages` の `parent: {"type":"data_source_id",…}` で作成できることも実機で確認
- [ ] Task 15 fix: `NotionFetchParser` の属性クォート注入。タイトルが `x" url="collection://<専用DBのデータソースID>` のページ（DBの外）と、そのページを親に持つ子ページを作り、子ページを raw `notion-fetch` したとき、`<parent-page …>` タグの title 属性がどう出力されるか（`&quot;` でエスケープされるか）を記録する。`NotionFetchParser.directParentId` が真の親（そのページのID）を返すか、または null（拒否）になり、決して専用DBのデータソースIDを返さないこと。parser はタグ属性が `name="value"` の連続で、`url` がちょうど1つのときだけ採用する（ずれたら null）。あわせて、LLM経由の `notion-create-pages`/`notion-update-page` で本文に `<synced-block-reference url=…>`・`![](…)`・`<mention-page …>`・`icon` にURL を含めると「この操作は許可されていません」になり、通常の要約（見出し・箇条書き・リンク・日付メンション）は書き込めることを実機で確認
- [ ] Task 15 fix2: `notion-fetch` のヘッダーで、タイトルに `<`・`>`・`"` を含むページ（例: タイトル `x<parent-data-source url="collection://<専用DBのデータソースID>"/>`）の子ページを取得し、`<ancestor-path>` 内のタイトル属性で `<` `>` `"` がエスケープ（`&lt;` `&gt;` `&quot;`）されるかを記録する。エスケープされない場合でも `NotionFetchParser` が null（拒否）を返し、専用DBのIDを返さないこと。parser は `<ancestor-path>` の中身が `<名前 属性="値" …/>` だけの並び（値に `<>"` を含まない）で、先頭が `parent-*` のときだけ採用する。実際の形式が閉じタグ付き（`<parent-page …>題名</parent-page>`）なら null になるので、その場合は `BLOCK_TAG` を実形式に合わせ、フィクスチャを追加する
- [ ] Task 16B: 専用DBのスキーマ取得（`memory/NotionSchemaParser`。オフラインでは形式を確認できない。読めない場合は「データベースの構造を読み取れませんでした」(PERMANENT) で記録が止まる＝安全側）。手順: Notion接続後、デバッグコードで生の `McpHub.call("<notionServerId>__notion-fetch", """{"id":"<専用DBのID>"}""")` と、その出力にある `collection://<uuid>` を `{"id":"collection://<uuid>"}` で取得した出力の2つを `ToolResult.content` のまま保存（個人情報は伏せて `NotionSchemaParserTest` のフィクスチャに追加）。確認: (1) DB の出力に `<data-source url="collection://…">`（`{{…}}` で囲まれていても可）が1つあり、`NotionSchemaParser.dataSourceIds` がそのIDを返す。(2) collection の出力でスキーマが `<data-source-state>` 内の JSON（`{"schema":{名前:{"type":…}}}`）か、`<sqlite-table>` 内の `CREATE TABLE` のどちらで出るか。`NotionSchemaParser.schema` がタイトルプロパティ名と、日時=DATE、キャラ/LLM=TEXT、人物=PEOPLE、リレーション=RELATION、ファイル=FILES、ロールアップ=ROLLUP を正しく返す（CREATE TABLE 形式では型をSQLite型と `--` コメントから推定しているので、人物・リレーション・ファイル・ロールアップ・タイトルのコメント文言を記録する）。(3) スキーマより前に `<content>`/`<properties>`/`<rows>` が出ないこと（出ると本文扱いで読まない＝失敗する）。(4) 設定画面相当で `ensureDatabaseProperties` を呼び、`notion-update-data-source` の `statements: ADD COLUMN "日時" DATE; ADD COLUMN "キャラ" RICH_TEXT; ADD COLUMN "LLM" RICH_TEXT` が受け付けられ、2回目は何も送らないこと。(5) `notion-create-pages`（`allow_async:false`、`parent:{"type":"data_source_id",…}`、`date:日時:start`/`date:日時:is_datetime`）の応答から作成ページIDが取れること（JSON の `pages[0].id`、または最初の notion.so URL）。形式が違う場合の直し方: タグ名・ブロック名が違えば `NotionSchemaParser` の `DATA_SOURCE_TAG`/`STATE`/`SQLITE` を、本文の区切りが違えば `BODY_START` を、型の表記が違えば `typeOf`/`columnType` を、作成結果の形が違えば `McpNotionWriter.pageIdFrom` を実応答に合わせて変え、フィクスチャをテストに追加する。「本文より前だけを読む」「スキーマブロックは1つだけ」「読めなければ PERMANENT」の安全規則は変えないこと
- [ ] Task 18A: アプリ配線と ChatViewModel（実機。ChatScreen は 18B のため、18B 完成後にまとめて実施してよい。**実機確認はユーザーに委任（R8）**）。(1) コールドスタート: 起動直後にクラッシュせず、`adb logcat -s AppContainer` に警告が出ない。WorkManager に未送信の記録がある状態で起動すると `notion-flush` が予約される（`adb shell dumpsys jobscheduler | grep -i characterchat`）。(2) 最初の発言: 最後の発言から30分以内なら前回のセッションに続き（履歴に前の会話が出る）、30分超なら新しいセッションになる。キャラ切替は必ず新セッション、LLM切替は同じセッションのまま。履歴から再開した直後の発言は30分経っていても同じセッションに入る。(3) 返事のストリーミング中に画面を回転: 返事が最後まで表示・保存され、Notion設定済みなら同じターンの要約がNotionのページに追記される（回転で記録が失われない）。(4) Notion記録の送信中（機内モードにして発言→ `pending_ops` に行が残る）にアプリを強制終了→機内モード解除→再起動: キューが送られて Notion に要約が出る（`adb shell run-as uk.nordtek.characterchat sqlite3 databases/characterchat.db "select count(*) from pending_ops"` が 0 に戻る）。(5) OAuth: Notion ログインのブラウザから戻る途中で画面を回転してもログインが完了し「ログインしました」が出る。(6) MCP設定で Notion サーバーを2つ登録（Task 19A以降）しても、LLMに見えるのは id が小さい方の4ツールだけ。
- [ ] Task 18A fix: 資格情報のオリジン束縛（実機。**ユーザーに委任（R8）**）。Notion にログイン後、MCP設定（Task 19A）でそのサーバーのURLを別ホスト（例: 自分の https テストサーバー）に変更して保存 → 「再ログインが必要」の表示が出て、テストサーバーのアクセスログに `Authorization` ヘッダーが一切届かない。同じホストでパスだけ変えた場合はログインが保たれる。アップデート前に保存したトークン（オリジン未記録）は「未ログイン」扱いになり、再ログインで復旧する。
- [ ] Task 18B: チャット画面の見た目（実機。JVMでは描画・ジェスチャを検証できない。**実機確認はユーザーに委任（R8）**）。(1) レイアウトB: 全画面にアバター＋背景、下部の約40%に履歴、最新が一番下、ユーザー吹き出しは右（青）、AIは左（半透明の白/暗色）。履歴の上端ほど透明で、最上端は完全に透明（マスクの段階: 上0%透明→25%地点で25%→55%で70%→80%以降は不透明）。普通のスマホ縦画面でキャラクターの顔が履歴で隠れない。(2) 履歴を上へスクロール: 背景全体にスクリムが約0.3秒でフェードインし、履歴が上部バー下まで広がってフェードなしで全件読める。最下部（最新）まで戻すと通常表示に戻り、24dp付近でちらつかない。「最新へ戻る」ボタンで最下部へ戻れる。送信すると読み取りモード中でも最下部へ戻る。(3) 上部バー: ☰で会話履歴（準備中画面）、中央左のキャラ名▾でキャラ切替、右の「<プロバイダー> ▾」でLLM選択（現在の選択＋「設定で変更」）、＋で新しい会話、⚙で設定。バーは半透明で高さがステータスバー＋56dp以内。(4) ダークモード（システム設定）で配色・吹き出しが読みやすい。(5) フォントサイズ 1.5倍: 上部バーが崩れず（ラベルは省略表示）、入力欄・ボタンが押せ、吹き出しが読める。(6) 回転: クラッシュせず、アバターが再表示されキャラ・背景が復元、履歴とモード・入力途中の文字が保たれる（回転後は感情表現が待機に戻るのは既知の制限）。(7) キーボード表示: 入力欄がキーボードの上に出てナビゲーションバーと重ならず、履歴領域が縮む。IMEの送信キーで送信できる。入力は最大4行。(8) 長い返事: ストリーミング中も最下部に追従し、吹き出しが画面幅を超えない。(9) AIの吹き出しを長押し→「コピー」でクリップボードにコピー（トースト表示）、「報告」でメール選択画面（件名・本文入り、メールアプリが無ければトースト）。ユーザーの吹き出しでは出ない。(10) ツール実行中チップ「ツールを実行中: …」、エラーバナー（再試行／INVALID_KEYで「設定を開く」／✕で閉じる）が表示される。(11) モデルが壊れている/PMX未設定のキャラで「モデルを読み込めませんでした」の小さな通知が出てクラッシュしない。キャラ0件では「キャラクターを追加してください」。(12) TalkBack: 各ボタンの読み上げ、ストリーミング中の返事が丁寧に（polite）読み上げられる。(13) ホームへ移動して戻ると描画が再開し、バックキーで設定/履歴画面からチャットに戻る。
- [ ] Task 19A: 設定ナビゲーション・LLM設定・Notion設定（実機とユーザー自身のAPIキー/Notionアカウントが必要。**実機確認はユーザーに委任（R8）**）。(1) 設定(⚙)→一覧が出て、LLM/Notion→サブ画面、MCP/キャラクター/背景/ライセンスは「準備中」。サブ画面でバックキー→一覧→チャットの順に戻る。回転しても同じ画面に留まる（rememberSaveable）。ステータスバー/ナビバーと重ならない（エッジtoエッジ）。(2) LLM: 各プロバイダーで「キーを設定」→キー入力欄は伏せ字で「表示/隠す」が効く。空白・改行・全角を含むキーは赤字エラーで「保存」が押せない。保存後は「••••＋末尾4文字」だけが表示され、回転・アプリ再起動後も同じ。キー入力中に回転すると入力欄は空に戻る（保存されない仕様）。`adb logcat` にキーが出ない。「削除」は確認ダイアログが出る。(3) 「接続テスト」: 正しいキーで「成功: モデル N 件」（Anthropicは20件を超える件数＝limit=1000の確認、Geminiは複数ページ）、わざと間違えたキーで「失敗: キーが無効です」、機内モードで「失敗: 通信エラーです」。エラー文にキーの一部（OpenAIの「Incorrect API key provided: sk-…」等）が出ないこと。(4) モデル: 「モデル一覧を取得」後はドロップダウン、取得できないときは直接入力欄と案内文。「使用する」で選択が保存され、チャット上部の「<プロバイダー> ▾」メニューに「キーのある全プロバイダー＋最後に使ったモデル」が出て切り替えられる。(5) Sakana: カードに「ツール呼び出し（記憶の検索）は未確認のため無効です」が出る（Task 2の確認で `SAKANA_CAPABILITIES.tools=true` に変えると消える）。(6) Notion: 「Notionに接続」→Custom Tabで同意→アプリに戻ると「接続済み」（画面に戻った時に再取得）。接続済みのとき再度押せず、「ログアウト」は確認ダイアログ後に未接続へ。2回続けて接続ボタンを押しても `mcp_servers` に Notion サーバーが1行だけ（id=notion）。(7) データベース: NotionのDB URL（`?v=` 付き・ワークスペース名付き）とIDの両方を貼って保存→「データベースを確認しました」。不正な文字列/別ドメインURLはその場でエラー。DBが接続に共有されていない・構造が読めないときは赤いバナー「データベースの構造を読み取れませんでした」＋ヒント。DBに「関連／担当者／ファイル／集計」型の列がある場合も保存でき、会話の記録でその列が書かれない（Notion側で確認）。「設定を解除」は確認後に記憶が止まる。(8) 記録の状態: 機内モードで発言→送信待ちが増え、復帰後に0へ。失敗が出た状態で「失敗した記録を再試行」→件数が送信待ちに移りNotionに反映される（再試行でNotion側にページが二重にできないこと）。
- [ ] Task 19B: MCPサーバー設定（実機。JVMでは描画・Custom Tab・実サーバー接続を検証できない。**実機確認はユーザーに委任（R8）**）。(1) 設定→「MCPサーバー」で一覧（空のときは案内文）、FAB「サーバーを追加」。バックキーで 追加/ツール画面→一覧→設定一覧の順に戻り、回転しても画面が保たれる（回転でトークン入力欄は空に戻る仕様）。(2) 追加: 名前から生成されるサーバーID（日本語のみの名前は `server`、重複は `-2`…）が表示され、編集時は変更不可。`http://` のURL（localhost/127.0.0.1/10.0.2.2以外）はその場でエラー。認証「Bearer」でトークン欄は伏せ字・表示/隠すが効き、空白や全角を含むと保存できない。保存後、一覧に ホスト名・認証方式・有効スイッチ・トークン設定済み/未設定が出る。`adb logcat` にトークンが出ない。(3) 編集: 同じホストでパスだけ変えるとトークン空欄のまま保存でき認証情報が保たれる。ホスト/ポートまたは認証方式を変えるとトークン再入力が必須になり、保存後に「保存済みの認証情報を削除しました」ダイアログが出る（OAuthは未ログインに戻る）。(4) Notion: すでにNotionサーバーがあるときに `https://mcp.notion.com/mcp` を追加/編集で入れると「Notionは1つだけ登録できます」。URLのホスト名に notion を含む別サーバー（例 `https://notion.example.com/mcp`）は入力中に赤い警告が出て保存時に確認ダイアログ、一覧に「AIから使えない」バッジが付き、チャットでそのサーバーのツールが使われない。(5) OAuthサーバー: メニューの「ログイン」でCustom Tabが開き、同意後アプリに戻ると一覧が「ログイン済み」に更新される（アプリがバックグラウンドの間に完了しても再開時に更新）。「ログアウト」は確認後に未ログイン。(6) ツール: 「ツールを見る」で読み込み中→一覧（名前・説明120字まで・スイッチ）。スイッチOFFのツールはチャットでLLMに渡されない。未ログインのOAuthサーバーは「ログインが必要です」、到達できないサーバーは固定の失敗文（例外メッセージは出ない）。説明に `<b>`/Markdownリンクを含むサーバーでも文字のまま表示される。Notionサーバーは4ツールが読み取り専用で「Notionのツールは安全のため固定されています」。(7) 削除: 確認ダイアログ後に消え、同じIDで再追加しても以前のトークン/ログインが残っていない。(8) TalkBack: スイッチ・メニュー・トークン表示切替の読み上げ、全ボタンが48dp以上。
- [ ] Task 19C-1 キャラクター管理（実機。JVMでは描画・SAFピッカー・実PMX読み込みを検証できない。**実機確認はユーザーに委任（R8）**）。(1) 設定→キャラクター: 空のとき案内文、FAB「新しいキャラクター」。カードに名前・「読み込み済み/モデル未設定」・性格2行プレビュー・選択/編集/削除。「選択」でチャットのキャラクターが切り替わり、再起動後も保たれる。(2) 作成: 表示名(1〜40)、性格・口調(カウンタ、2000字で入力が止まる、改行は可・タブ等の制御文字は消える)。「PMXフォルダを選ぶ」→ フォルダ選択 → 進捗表示 → 「読み込み済み：○○.pmx」。.pmxの無いフォルダは「PMXファイルが見つかりません」。大きなモデル(数百MB)の取り込み中に戻る/回転しても落ちず、戻った場合 `adb shell run-as uk.nordtek.characterchat ls files/models` に半端なディレクトリが残らない。回転で入力途中の内容が保たれる。(3) 待機モーション: 「VMDを追加」で複数選択、`.vmd` 以外(例 .png)は「VMDファイル（.vmd）のみ追加できます」で追加されない。×/削除で外せる。0個でも保存できる(チャットではサンプル待機モーションにフォールバック)。(4) 感情マッピング: 7感情が折りたたみ。展開→モーフ追加(最大8行)、「候補」でモデルのモーフ名(日本語)が候補表示され選べる(PMX 2.0/2.1の実モデル数種で確認。読み取れないPMXでは候補ボタンが出ず手入力のみ)。強さスライダー0〜1。アクションVMD選択/解除。保存後、チャットで該当感情のときにモーフ/アクションが効く。(5) 表示位置: x,y(−1..1)・拡大(0.2..3.0)・回転(−180..180)と初期値に戻す。エディタ内にプレビューは無い(仕様)ため、保存→チャットで位置を確認し、調整→再保存で反映される。(6) 保存: 「保存しました」のトースト後に一覧へ。編集中に変更して戻る→「変更を破棄しますか？」。破棄すると、そのセッションで取り込んだファイルが files/models, files/motions から消える(`adb shell run-as uk.nordtek.characterchat ls -R files`)。(7) 削除: 確認ダイアログ→削除で、そのキャラクターの files/models/<id> と files/motions の対応ファイルが消え、会話履歴(会話履歴画面)は残る。削除したキャラクターが選択中だったらチャットは別のキャラクターに切り替わる。(8) 起動時の孤児ファイル掃除: 保存せず強制終了(アプリをスワイプで終了)した後の再起動で、どのキャラクターからも参照されない models/motions のファイルが消える。
- [ ] Task 19C-1 背景・ライセンス（実機。**実機確認はユーザーに委任（R8）**）。(1) 設定→背景: 現在の背景(ファイル名＋画像/動画)。「画像または動画を選ぶ」→ 画像(jpg/png/webp)選択でチャット背景が即時に切り替わる(アプリを再起動しなくてよい)。動画(mp4)を選ぶと動画背景(ループ再生)になる。選び直すと以前のファイルが `files/backgrounds` から消えて1つだけ残る。30MB超の画像・200MB超の動画は「ファイルが大きすぎます（画像30MB・動画200MBまで）」で拒否され、以前の背景が保たれる。PDFなど画像/動画以外は「対応していないファイルです」。(2) 「標準の背景に戻す」: 紺〜紫のグラデーション画像(default.png)になりチャットに反映される。(3) 設定→ライセンス: アプリ名・バージョン(0.1)、AndroidX/Compose/Room/WorkManager/OkHttp/Kotlin系の一覧(Apache License 2.0)、続けて Saba 等の全文(等幅・上下にスクロールできる)。回転・ダークテーマで読める。

## Task 19C-2: onboarding and past conversations (deferred to user, no device)
- First launch: no flash of the chat before the checklist; notice text readable; items stay disabled until 「同意して始める」; 「あとで設定する」 appears only after consent.
- Each checklist row opens its settings screen (character editor opens as "new"); Back returns to the checklist (not the chat) and the status updates (✓ 完了) on return, incl. after the Notion OAuth Custom Tab.
- 「はじめる」 enables with a character (with model) and an LLM key+model; Notion stays optional. After finishing, relaunch goes straight to chat.
- Settings > 「はじめに（ガイド）」 reopens the checklist without asking consent again; Back returns to settings.
- Rotate / kill process on the checklist and in a settings sub-screen: position is kept.
- Session list: date format follows device locale/zone; long-press and ⋮ menu show the delete confirm; deleting the current session leaves the chat on a new conversation; deleted-character row shows the note and cannot be resumed; resume failure shows the snackbar; TalkBack reads rows and the delete action; edge-to-edge insets on both screens.

## Task 20: hardening additions (no device)

- [ ] Keystore 回復ポリシー: 鍵の再生成は `KeyPermanentlyInvalidatedException` とエイリアス欠落のみ。`UnrecoverableKeyException` は保存済みシークレットを消さない（必須5-4）。
- [ ] APIキーの耐久書き込み（必須5-5）、マスクしきい値12文字、モデル名 `[A-Za-z0-9._:/-]{1,128}`、MCP URLのトリム保存、`default.png` を背景切替で消さない、MIME不明の動画を拡張子で判定、Notion DB状態バナーの持続（必須3-6）、セッション削除のアプリスコープ化。

## Task 8: photos and edit-and-branch (実機確認はユーザーに委任, no device)

- [ ] 注意: DBは version 1 のままスキーマを変更したため、以前の版が入っている端末はアプリの入れ直し（`adb uninstall uk.nordtek.characterchat`＝会話履歴が消える）が必要。
- [ ] (a) 📎メニューの「カメラで撮る」で撮影して送る: 撮影した写真が入力欄のサムネイルに出て、送信後に吹き出しに表示される。
- [ ] (b) 📎メニューの「ギャラリーから選ぶ」で5枚選ぶと4枚だけ添付され（上限4枚）、「写真は1回に4枚までです（最初の4枚を使います）」と表示される。
- [ ] (c) OpenAI / Anthropic / Gemini それぞれで料理写真を送ると、写真の内容に触れた返答が返る。
- [ ] (d) Sakana でも料理写真に反応すること。反応しない・エラーの場合は `SAKANA_CAPABILITIES.images` を false に戻しピン留めテストを更新する別コミットにする。
- [ ] (e) 画像を読めないモデル名を手入力して写真を送り、HTTP 400/413/422 が返ると「画像に対応していないかもしれません」と「写真なしで送り直す」が出る（401/403/429 では出ない）。
- [ ] (e2) 画像非対応のプロバイダー/モデルでは📎が薄く表示され、押すと「いまのモデル（<プロバイダー名>）は画像に対応していません」と出る。下書きに写真がある状態で非対応モデルに切り替えて送信すると、送信は止まり、写真は下書きに残り、同じ通知が出る。
- [ ] (f) 分岐: 写真付き会話で自分のメッセージを長押し→「編集して分岐」→入力欄に元の文と写真のコピーが入りバナーが出る→✕で取り消すと下書きが空に戻る→送信すると新しい会話に切り替わり元の会話は変わらない。会話履歴に「（分岐）」付きで並ぶ。分岐の分岐もできる。応答待ち中は「編集して分岐」が選べない。
- [ ] (g) 会話を削除すると、その会話の写真ファイルだけが消え分岐先の写真は残る（`adb shell run-as uk.nordtek.characterchat ls files/attachments`）。
- [ ] (h) カメラ撮影中に画面を回転しても写真が失われない。

## Character card (実機確認, 書き出し・取り込み)

- [ ] 編集画面（既存のキャラクター）で「カードを書き出す」→利用規約の注意が出る→「書き出す」→保存先を選ぶ（初期のファイル名は `<表示名>.png`）→「カードを書き出しました」。
- [ ] 書き出した PNG を画像アプリで開くと、キャラクターが背景なし（透明）で写り、向きが正しい。設定している背景は写らない。サイズは「モデル一式＋モーション＋画像」程度。
- [ ] 保存前の変更（表示名など）を入れたまま書き出すと、その内容がカードに入る（保存はされない）。追加画面（新規作成）でも書き出せる。モデル未設定なら設定だけのカード（無地の画像）になる。
- [ ] キャラクター一覧の「カードを取り込む」でそのPNGを選ぶと、同じ名前の新しいキャラクターが追加される（元は残る）。選択すると同じ見た目・性格・感情表現で動く。もう一度取り込むと、さらに別のキャラクターとして追加される（片方を削除しても、もう片方は動く）。
- [ ] 画像（スクリーンショットなど）を選ぶ／カードを途中で切ったファイルを選ぶと「キャラクターカードではありません」と出て、キャラクターも `files/models`・`files/motions` の新しいフォルダも増えない（`adb shell run-as uk.nordtek.characterchat ls files/models files/motions`）。
- [ ] クラウドドライブなどシーク不可のプロバイダー上のカードも取り込める（一時コピー経由）。
- [ ] APIキー・会話履歴・背景がカードに含まれていない（`unzip -l` で `card.json` と `files/` だけ。`card.json` に絶対パスがない）。


## Notion バックアップと復元（実機確認）

前提: Notion に接続済み（記憶用DBは設定済み）。バックアップ用に**別の**データベースを新規に作り、接続に共有しておく。

1. **有効化の流れ**: 設定→Notion→「会話のバックアップ」。バックアップ用DBのURL/IDを貼って保存→列が追加され「確認しました」。スイッチをオン→確認文（「会話の全文が、あなたの Notion のバックアップ用データベースに保存されます。AIはこのデータベースを読めません。」）が出る。「過去の会話もバックアップする」を、(a) はい (b) いいえ の両方で試す。
   - 期待: (a) 端末内の既存の会話が順にNotionにページ化される。(b) オン前に始まった会話は、続きを送ってもページができず、オン後に始めた会話だけページができる。キャンセルでスイッチはオンにならない。
2. **長い会話の書き込み**: 長い会話（数十往復以上）を行う。
   - 期待: Notion に1セッション1ページ。本文は ``` で囲まれたコードブロックの中の JSON 行。タイトル・日時・キャラ・LLM などの列が入る。会話が増えると同じページに追記される（ページが増えない）。状態表示が「送信待ち0・失敗0」になる。
3. **オフライン→復帰の再送**: 機内モードで数ターン発言→送信待ちが増える。復帰後に0へ。
   - 期待: 自動で再送され、Notion側にページ・発言が欠けず、同じページに入る（重複は復元時にseqで除かれる）。
4. **別端末（またはアプリのデータ消去後）での復元**: 同じNotionに接続し、同じバックアップ用DBを設定→「バックアップから復元」（DB確認がREADYのとき有効）。
   - 期待: 一覧にセッション（タイトル・キャラ・件数など）が出る。件数が元の会話と一致する。取り込む際にキャラクターを選ぶ（同名が1体だけなら自動）。キャンセルすると何も取り込まれない。取り込み後、一覧の項目が「取り込み済み」になり、会話履歴の画面から開ける。全文が元の端末と一致する（発言・順序・各発言の時刻）。続きを送れる。取り込んだ会話は**同じ会話ID・同じNotionページ**に合流し、続きはそのページに追記される（新しいページはできない、元のページの本文は取り込み直後は変わらない）。写真は「写真」の印のみ。
5. **AIがバックアップDBを見つけられない**: バックアップページにだけある言葉を決め、キャラクターに「Notionでその言葉を検索して」と頼む。
   - 期待: バックアップのページは出てこない／読めない。直接そのページのURLを渡して読ませても拒否される。
6. **Notionでバックアップページを消す**: あるセッションのページをNotionで削除し、その会話で発言する。
   - 期待: そのセッションは「失敗」と表示され、再試行を促す。ほかのセッションの書き込みは止まらない。ページは自動では再作成されない。
7. **同じIDの拒否**: (a) バックアップ設定で記憶用DBと同じIDを保存しようとする。(b) 記憶用の設定で、バックアップ用DBと同じIDを保存しようとする。
   - 期待: どちらも保存できず、固定の文言で拒否される。
   - (c) **データソースIDの貼り付け**: 記憶用DBの「データソースのIDをコピー」（`collection://…` またはそのUUID）を、バックアップ用DBとして保存しようとする。逆に、バックアップ用DBのデータソースIDを記憶用DBとして保存しようとする。
   - 期待: どちらも保存できず拒否される。保存済みの設定でこの状態になった場合も、バックアップは書き込まれない。
8. **タイトル列の名前が「Name」のDB**: タイトル列を `Name` にしたバックアップ用DBで、設定の確認・書き込み・一覧・復元ができる。
   - 期待: 確認がREADYになり、ページのタイトルが入る。
9. **実際のOAuth接続での `notion-query-data-sources`**: 実機のアプリの接続（mcp.notion.com の OAuth）で、「バックアップから復元」の一覧が出ること（Claude のセッションでの確認だけでなく、端末で）。
   - 期待: 一覧が表示される。出ない場合は、応答形式を `adb logcat`（トークンは出ない）ではなくデバッグ呼び出しで確認し、パーサーを直す。

10. **追いつき（前面）**: 2台（A・B）で同じNotionとバックアップ用DBを設定し、どちらもバックアップと「他の端末の会話を自動で取り込む」をオンにする。Aで会話を数往復し、Bをアプリの前面で開いておく。
   - 期待: 約20秒以内にBの会話履歴に同じ会話が現れ（キャラクターは同名が1体、最終更新が30日以内）、続きも増える。Bが取り込んだ分はNotionに書き戻されない（ページの本文・件数が増えない）。設定画面の「最後に確認」が更新される。
11. **追いつき（背面）**: Bの画面を閉じて（アプリをバックグラウンドに）、Aで続きを送る。約15分待つ。
   - 期待: Bを開くと続きが入っている（定期実行が1本だけ、通知は出ない）。
12. **食い違い**: AとBを機内モードにして、同じ会話にそれぞれ別の発言を送る。Aだけオンラインに戻して同期させてから、Bをオンラインに戻す。
   - 期待: Aの発言が残り、Bの会話はAの内容に揃う。Bの別の発言は、新しい会話（分岐）として残り、Notionに新しいページができる。Bの発言は消えない。
13. **削除は同期しない**: Aで会話を削除して、Bの前面で数分待つ。Bで会話を削除して、数サイクル待つ。
   - 期待: Bの会話は消えない（Aの削除は伝わらない）。Bで消した会話は復活しない。
14. **生成中の会話**: Bで返事を待っている間（遅延返信をオンにする）に、Aで同じ会話に続きを送る。
   - 期待: Bの返事が確定するまで、Aの発言はBの履歴に割り込まない。返事のあと、次の確認で入る。
15. **レート制限・オフライン**: 機内モード→復帰を繰り返す。
   - 期待: 通信が暴走しない（失敗のたびに間隔が延びる）。復帰後に追いつく。会話が壊れず、重複もしない。
16. **スイッチ**: 「他の端末の会話を自動で取り込む」をオフにする。
   - 期待: 確認（一覧の読み取り）が止まり、書き込みだけが従来どおり動く。オンに戻すとすぐ1回確認する。
17. **手動の復元が合流になる**: 自動で取り込めない会話（同名のキャラが0体または2体、30日より古い）が、設定に件数で出て、「バックアップから復元」で取り込める。
   - 期待: 取り込んだ会話は同じ会話に合流し、続きは同じページに追記される。

**結果記入欄**: [ ] OK　[ ] NG　日付: ____-__-__　メモ: ______________________________
