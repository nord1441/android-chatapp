# CharacterChat（MMDキャラクターとおしゃべり）

**English summary:** CharacterChat is an Android app (minSdk 29, arm64-v8a) for chatting with MMD (MikuMikuDance, PMX/VMD) characters you import yourself. You bring your own LLM API key (OpenAI-compatible, Anthropic, Gemini, Sakana). Replies stream in with emotion tags that drive the character's morphs and motions. Optionally, short summaries of conversations are written to one dedicated Notion database via Notion's MCP server, and the AI can search/read/write only inside that database. Optionally (off by default), the full text of your conversations can also be backed up to a separate Notion database you choose and restored on another device as a new conversation; this backup is stored as plain text in Notion, the AI cannot read it, and photos and character assets are not included. There is no developer server: keys and tokens are encrypted on the device and requests go straight from your phone to the providers you choose. Version 0.1 is a release candidate: automated tests pass, but device checks are still pending (see "既知の制限" and `docs/superpowers/manual-checks.md`). Build: JDK 17, Android SDK 34, NDK 27.0.12077973, `git submodule update --init --recursive`, `./gradlew :app:assembleDebug`.

---

## これは何か

自分で用意した MMD モデル（PMX）と待機モーション（VMD）をアプリに取り込み、そのキャラクターと会話するAndroidアプリです。返事の感情に合わせて表情（モーフ）と動きが変わり、背景には画像または動画を使えます。会話の要約を Notion の専用データベースに記録して「記憶」にできます（任意）。

アプリには **MMDのモデル・モーション・テクスチャなどの素材は一切同梱していません**。素材はあなたの端末から取り込み、利用規約の確認はあなたの責任で行ってください。

## 主な機能

- キャラクター管理: PMXフォルダと待機VMD、性格・口調、感情ごとのモーフ/アクション、表示位置
- キャラクターカード: キャラクターの設定とモデル・モーションを1枚のPNG画像（背景なしのキャラクター画像）に埋め込んで書き出し（編集・追加画面）、画像を選ぶだけで新しいキャラクターとして取り込み（キャラクター一覧）。APIキー・会話履歴・背景は入りません
- チャット: ストリーミング表示、感情タグによる表情・動作、会話履歴の一覧と再開、返事のコピー/報告
- LLM: OpenAI互換 / Anthropic / Gemini / Sakana。会話中にも切り替え可能
- 背景: 画像・動画・標準グラデーション
- 記憶（任意）: Notion の専用DBに1セッション1ページで要約を追記。AIが過去の記録を検索して使える
- 会話のバックアップと復元（任意・初期オフ）: 会話の全文を、記憶とは別の Notion のバックアップ用データベースに1セッション1ページで保存し、別の端末で「バックアップから復元」で新しい会話として取り込める。AIはこのデータベースを読めない
- MCP: Notion 以外の MCP サーバーも追加でき、ツールごとにオン/オフできる
- オンボーディング: キャラ取り込み → LLMキー → Notion（任意）の順に案内

## プライバシーの概要

- **開発者のサーバーはありません。** データはあなたの端末と、あなたが選んだ外部サービスの間だけを流れます。
- **LLMプロバイダーに送られるもの**: 会話の内容（性格設定、履歴、あなたの発言、ツール結果）が、あなたが選んだプロバイダー（OpenAI / Anthropic / Google / Sakana など）に送信されます。各社のプライバシーポリシーに従って扱われます。
- **Notion に送られるもの**（接続した場合のみ）: 会話の**要約**と、セッションのタイトル・日時・キャラ名・LLM名が、あなたが指定した専用データベースに書き込まれます。AIが検索・閲覧するときは、専用DBの内容がLLMプロバイダーにも渡ります。
- **APIキーとトークン**: Android Keystore の鍵で暗号化して端末内に保存します。ログには出しません。端末のバックアップ（クラウド/端末間転送）の対象外です（`allowBackup=false`）。
- **会話の保存先**: 会話履歴・キャラクター・背景は端末内（アプリ専用領域）に保存されます。加えて、設定で「会話のバックアップ」をオンにした場合（任意・初期オフ）のみ、会話の**全文**があなたの Notion のバックアップ用データベースにも保存されます。
- **バックアップで Notion に送られるもの**（オンにした場合のみ）: 発言の全文（あなたとキャラクターの発言、時刻、役割）、セッションのタイトル・日時・キャラ名・LLM名。Notion には**平文**で置かれます（アプリ側で暗号化はしません）。**AI（LLM）はこのバックアップ用データベースを読めません**し、バックアップの内容がLLMプロバイダーに渡ることもありません。**写真は同期されず**（「写真」という印の文字だけ）、キャラクターのモデル・モーション・背景も含まれません（キャラクターカードを使ってください）。
- 分析・広告・クラッシュ送信のSDKは含みません。

## ビルド方法

必要なもの: JDK 17、Android SDK（compileSdk 34）、NDK `27.0.12077973`、CMake。

```sh
git clone <このリポジトリ>
cd android-chatapp
git submodule update --init --recursive      # Saba / Bullet3 / glm / spdlog
echo "sdk.dir=/path/to/Android/sdk" > local.properties   # git管理外
./gradlew :app:assembleDebug                 # app/build/outputs/apk/debug/
```

リリースビルド（R8による圧縮・難読化あり）:

```sh
./gradlew :app:assembleRelease
```

`RELEASE_STORE_FILE` は `app/` ディレクトリからの相対パスとして解決されるため、絶対パスで指定してください。4つのうち一部だけ設定した場合は警告を出して未署名のままビルドします。リリースしたビルドごとに `app/build/outputs/mapping/release/mapping.txt` を保管してください（クラッシュログの難読化解除に必要です）。

署名設定が無いと **未署名APK**（`app-release-unsigned.apk`）ができます。署名するには、Gradleプロパティまたは環境変数で次の4つをすべて渡します（鍵ファイルやパスワードはリポジトリに入れないでください）。

```sh
RELEASE_STORE_FILE=/path/to/release.jks RELEASE_STORE_PASSWORD=... \
RELEASE_KEY_ALIAS=... RELEASE_KEY_PASSWORD=... ./gradlew :app:assembleRelease
```

## テスト方法

```sh
./gradlew :app:testDebugUnitTest      # JVM / Robolectric のユニットテスト
./gradlew :app:lintRelease            # Lint
```

実機が必要な確認項目は `docs/superpowers/manual-checks.md` にまとめています。

## 使い始める（ユーザー向け手順）

1. **キャラクターを取り込む**: 設定 → キャラクター → 新しいキャラクター。表示名と性格・口調を入力し、「PMXフォルダを選ぶ」でモデルのフォルダ（テクスチャ込み）を選びます。待機VMDを追加（任意。無ければサンプル待機モーションを使用）。感情ごとのモーフ/アクションも設定できます。
2. **APIキーを入力する**: 設定 → LLM。使うプロバイダーで「キーを設定」し、「接続テスト」→モデルを選んで「使用する」。
3. **Notion を接続する（任意）**: 設定 → Notion。
   1. 「Notionに接続」でブラウザ（Custom Tab）が開くので、許可してアプリに戻ります。
   2. Notion側で**記録専用のデータベース**を作り（既存の大事なDBは使わないでください）、接続に共有します。そのDBのURLまたはIDを貼り付けて保存します。アプリが必要な列（日時・キャラ・LLM）を追加します。
   3. **AIにできること**: 専用DBの中だけ検索・閲覧・ページ作成・ページ更新（下記）。それ以外は何もできません。
4. **会話をバックアップ・復元する（任意）**: 設定 → Notion → 「会話のバックアップ」。
   - Notion側で、記憶用とは**別の**データベースを作って接続に共有し、そのURLまたはIDを「バックアップ用データベース」に貼って保存します（アプリが必要な6つの列を追加します）。
   - スイッチをオンにすると、会話の全文がNotionに保存される旨の確認が出ます。「過去の会話もバックアップする」を選ぶと、端末内の既存の会話すべてを順に保存します。選ばない場合は、オンにした後に**始まった**会話だけが対象です（古い会話にあとから続きを送っても、バックアップされません）。
   - 別の端末（またはアプリのデータを消した後）では、同じ Notion に接続し、同じバックアップ用データベースを設定して「バックアップから復元」を開き、会話を選んで取り込みます。キャラクターを選びます（同じ名前のキャラクターがちょうど1体あれば自動で選ばれます）。取り込んだ会話は、会話履歴の画面から開きます。
5. 設定の「はじめに（ガイド）」から、いつでも同じ手順を見直せます。

## Notion の安全モデル（やさしい説明）

- AIがNotionでできるのは、**あなたが指定した専用データベースの中だけ**です。外のページは読めず、書けません。範囲外のページと「範囲内か確認できなかった」ページには**同じ文言**の拒否メッセージを返すので、拒否の文言から存在の有無は分かりません（ただし、検索結果や応答時間など他の経路まで完全に遮断できるとは主張しません）。
- 許可される操作は「検索」「ページを見る」「ページを作る」「ページのプロパティ変更/追記」だけ。移動・削除・DB構造の変更・コメントなどは、AIにはそもそも見せません（ツール定義を渡さない）。
- 毎回アプリ側が引数を審査します。検索は専用DBに絞り込む指定を強制し、作成は親が専用DBのときだけ、閲覧と更新は対象ページの親が専用DBのときだけ通します。違反は実行せず「この操作は許可されていません」と返します。判断に迷う場合や読み取れない場合は**拒否**する（安全側）作りです。
- 人物・ファイル・リレーション・ロールアップ型の列にはAIは書き込めません。外部URLやIDを含む本文（画像・メンション等）も拒否されます。
- 要約の**文章は、選択中のLLMがSummarizer経由で生成**します（会話内容はこの時点でもそのLLMプロバイダーに送られます）。**書き込み自体**はアプリが直接行い、チャットLLMのツール呼び出しを経由しません（同じ範囲チェックを通ります）。通信できないときは端末内のキューに溜まり、後で自動再送されます。
- 記録は設定でいつでも解除できます（Notion側のページは消えません）。

### 会話のバックアップ用データベースの扱い

- バックアップ用データベースは、記憶用とは**別のデータベース**です。記憶用と同じIDは、どちらの設定画面でも保存できません（同じIDを拒否します）。
- バックアップ用データベースは**AIの範囲の外**です。AIの範囲チェック（記憶用DBだけを許可）はバックアップ用DBを拒否し、AIにはバックアップ関連のツールも見せません。AIはバックアップを検索も閲覧もできません。
- バックアップはアプリ自身が書き込みます。使うNotionのツールは固定で、`notion-create-pages` / `notion-update-page` / `notion-fetch` / `notion-query-data-sources`（一覧、閲覧モード）/ `notion-update-data-source`（列を6つ追加）だけです。`notion-search` は使いません。書き込み・閲覧の前にアプリ側で対象がバックアップ用DBの中であることを確認し、確認できなければ実行しません。
- 復元は、改ざんや破損のあるページを丸ごと取り込まない（途中までのセッションを残さない）作りです。

## 既知の制限（0.1）

- **キャラクターカードは「ファイルとして」渡してください**: SNSやチャットアプリが画像を再圧縮すると、画像の末尾に付けたデータが失われ、取り込み時に「キャラクターカードではありません」と出ます。カードに入るモデル・モーションの利用規約の確認は、書き出す人の責任です。

- **会話のバックアップ・復元の制限**:
  - Notion には平文で保存されます。Notion側の共有設定・アクセス権の管理はあなたの責任です。
  - 復元は一方向で、**新しい会話**として取り込みます（新しい会話ID、開始時刻は取り込んだ時刻、発言ごとの元の時刻は保持）。2台の端末のリアルタイム同期や、元の会話への合流はしません。取り込んだ会話は次の同期で新しいページとして全文がバックアップされ、元のページは変更されません。
  - 写真は同期されず、印の文字だけが残ります。キャラクターのモデル・モーション・背景は含まれません（キャラクターカードを使ってください）。
  - 「過去の会話もバックアップする」をオフにしてオンにした場合、オンにする前に始まった会話は、あとから続けてもバックアップされません。
  - バックアップ用データベースを変更しても、すでに全文の同期が済んでいる会話は、新しい発言があるまで新しいデータベースにはコピーされません。
  - 長時間の通信不能で、会話が「失敗」になることがあります。その場合は設定の再試行を押すまで再送されません。バックアップ先ページをNotionで消した場合も「失敗」と表示するだけで、ページは再作成しません。
  - 重複（at-least-once の再送）は、復元時に発言の通し番号で取り除きます。
  - Notion本文での改行コード（CRLF）の挙動は未検証ですが、アプリは生のCR/LFを書き込みません。
  - `notion-query-data-sources` などバックアップで使うツールは、2026-11-21 に Notion MCP のツールで確認しましたが、アプリ自身の `mcp.notion.com` OAuth 接続を使った実機での確認はまだです。
- Sakana のツール呼び出し（記憶の検索）は `sakana-namazu` と `fugu` の両方で実機確認済みです。
- **Notion の応答形式（notion-fetch / create-pages / search）は実際のNotionでの検証が未実施**です。形式が想定と違うと、安全側に倒れて記録や閲覧が拒否されます。出荷前の最優先確認項目です。
- **本文中の通常のリンクは情報漏えい経路になり得ます**: 要約にはリンクが書けるため、悪意ある内容でLLMが外部URLを含むリンクを書く可能性が理論上あります。画像・埋め込み・メンションなどの自動取得されるものは拒否しています。
- 本文の部分置換（`update_content`）は無効にしています（挿入 `insert_content` とプロパティ更新のみ）。
- 実機確認がまだ全て未実施です（アバター描画・Keystore・OAuth・各画面の見た目など）。
- 今後の課題（0.1では対応しない）:
  - SSE の複数行 `data:` とストリーム途中のエラーイベントの扱い
  - 専用DB設定を解除すると、キューに残った記録は恒久的に失敗扱いになる
  - SELECT 型の値に含まれるカンマ
  - Notion ツールの説明文（LLMに見せる文言）を許可する用途に絞り込んでいない
  - アバター破棄時（`surfaceDestroyed`）のスレッド join に上限時間が無い
  - スキーマが読めない（UNREADABLE）場合は恒久的な失敗として扱い、バナー＋再試行で対応する（BLOCKED 状態は未実装）
  - プロパティ拒否リストの6時間キャッシュ（許可リスト化は未実施）、リレーション列のLLM書き込みの追加制限
  - 背景ファイル掃除の非対称性
- 対応ABIは arm64-v8a のみです。

## リリース前チェックリスト

`docs/superpowers/manual-checks.md` の「必須（出荷前）」を上から順に実施し、結果記入欄に記録してください。自動検証の範囲とリリースの内訳は `docs/superpowers/RELEASE-NOTES-0.1.md` にあります。

## デバッグビルドについて

デバッグビルドだけ、`localhost` / `127.0.0.1` / `10.0.2.2` への平文HTTP（開発用MCPサーバー）を許可する `network_security_config` を含みます（`app/src/debug`）。リリースビルドは https のみです。

## Google Play 公開前に（Before publishing to Google Play）

- `targetSdk` / `compileSdk` を、Play Console が現在要求する API レベルまで引き上げる（要確認。AGP のアップグレードが必要。エッジtoエッジ表示を再検証する）。
- 16 KB ページサイズの検証: ネイティブライブラリは 16 KB 境界（`-Wl,-z,max-page-size=16384`、LOAD セグメントの align `0x4000` を確認済み）でビルドしているが、16 KB ページの端末/エミュレータで実際に起動して確認する。
- `ReportConfig.RECIPIENT`（「報告」メールの宛先）を設定する。
- データセーフティ フォームを見直す（LLMプロバイダー、Notion へ送信されるデータ）。
- 署名（上記 `RELEASE_*`。Play アプリ署名の利用を含む）。

## ライセンス

アプリ内の「設定 → ライセンス」と `THIRD_PARTY_LICENSES.md` を参照してください（Saba, Bullet3, glm, spdlog, stb_image, AndroidX, Kotlin, kotlinx, OkHttp/Okio）。
