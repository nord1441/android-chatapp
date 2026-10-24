# CharacterChat（MMDキャラクターとおしゃべり）

**English summary:** CharacterChat is an Android app (minSdk 29, arm64-v8a) for chatting with MMD (MikuMikuDance, PMX/VMD) characters you import yourself. You bring your own LLM API key (OpenAI-compatible, Anthropic, Gemini, Sakana). Replies stream in with emotion tags that drive the character's morphs and motions. Optionally, short summaries of conversations are written to one dedicated Notion database via Notion's MCP server, and the AI can search/read/write only inside that database. There is no developer server: keys and tokens are encrypted on the device and requests go straight from your phone to the providers you choose. Version 0.1 is a release candidate: automated tests pass, but device checks are still pending (see "既知の制限" and `docs/superpowers/manual-checks.md`). Build: JDK 17, Android SDK 34, NDK 27.0.12077973, `git submodule update --init --recursive`, `./gradlew :app:assembleDebug`.

---

## これは何か

自分で用意した MMD モデル（PMX）と待機モーション（VMD）をアプリに取り込み、そのキャラクターと会話するAndroidアプリです。返事の感情に合わせて表情（モーフ）と動きが変わり、背景には画像または動画を使えます。会話の要約を Notion の専用データベースに記録して「記憶」にできます（任意）。

アプリには **MMDのモデル・モーション・テクスチャなどの素材は一切同梱していません**。素材はあなたの端末から取り込み、利用規約の確認はあなたの責任で行ってください。

## 主な機能

- キャラクター管理: PMXフォルダと待機VMD、性格・口調、感情ごとのモーフ/アクション、表示位置
- チャット: ストリーミング表示、感情タグによる表情・動作、会話履歴の一覧と再開、返事のコピー/報告
- LLM: OpenAI互換 / Anthropic / Gemini / Sakana。会話中にも切り替え可能
- 背景: 画像・動画・標準グラデーション
- 記憶（任意）: Notion の専用DBに1セッション1ページで要約を追記。AIが過去の記録を検索して使える
- MCP: Notion 以外の MCP サーバーも追加でき、ツールごとにオン/オフできる
- オンボーディング: キャラ取り込み → LLMキー → Notion（任意）の順に案内

## プライバシーの概要

- **開発者のサーバーはありません。** データはあなたの端末と、あなたが選んだ外部サービスの間だけを流れます。
- **LLMプロバイダーに送られるもの**: 会話の内容（性格設定、履歴、あなたの発言、ツール結果）が、あなたが選んだプロバイダー（OpenAI / Anthropic / Google / Sakana など）に送信されます。各社のプライバシーポリシーに従って扱われます。
- **Notion に送られるもの**（接続した場合のみ）: 会話の**要約**と、セッションのタイトル・日時・キャラ名・LLM名が、あなたが指定した専用データベースに書き込まれます。AIが検索・閲覧するときは、専用DBの内容がLLMプロバイダーにも渡ります。
- **APIキーとトークン**: Android Keystore の鍵で暗号化して端末内に保存します。ログには出しません。端末のバックアップ（クラウド/端末間転送）の対象外です（`allowBackup=false`）。
- 会話履歴・キャラクター・背景は端末内（アプリ専用領域）にのみ保存されます。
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
4. 設定の「はじめに（ガイド）」から、いつでも同じ手順を見直せます。

## Notion の安全モデル（やさしい説明）

- AIがNotionでできるのは、**あなたが指定した専用データベースの中だけ**です。外のページは見えず、書けず、存在を確かめることもできません。
- 許可される操作は「検索」「ページを見る」「ページを作る」「ページのプロパティ変更/追記」だけ。移動・削除・DB構造の変更・コメントなどは、AIにはそもそも見せません（ツール定義を渡さない）。
- 毎回アプリ側が引数を審査します。検索は専用DBに絞り込む指定を強制し、作成は親が専用DBのときだけ、閲覧と更新は対象ページの親が専用DBのときだけ通します。違反は実行せず「この操作は許可されていません」と返します。判断に迷う場合や読み取れない場合は**拒否**する（安全側）作りです。
- 人物・ファイル・リレーション・ロールアップ型の列にはAIは書き込めません。外部URLやIDを含む本文（画像・メンション等）も拒否されます。
- 会話の要約を書くのはアプリ自身で、AIを経由しません。通信できないときは端末内のキューに溜まり、後で自動再送されます。
- 記録は設定でいつでも解除できます（Notion側のページは消えません）。

## 既知の制限（0.1）

- **Sakana のツール呼び出し（記憶の検索）は未確認**のため、Sakana では無効です。ストリーミングも実機検証が必要です。
- **Notion の応答形式（notion-fetch / create-pages / search）は実際のNotionでの検証が未実施**です。形式が想定と違うと、安全側に倒れて記録や閲覧が拒否されます。出荷前の最優先確認項目です。
- **本文中の通常のリンクは情報漏えい経路になり得ます**: 要約にはリンクが書けるため、悪意ある内容でLLMが外部URLを含むリンクを書く可能性が理論上あります。画像・埋め込み・メンションなどの自動取得されるものは拒否しています。
- 本文の部分置換（`update_content`）は無効にしています（挿入 `insert_content` とプロパティ更新のみ）。
- 実機確認がまだ全て未実施です（アバター描画・Keystore・OAuth・各画面の見た目など）。
- Gemini の thought signature の往復、UNREADABLE をブロック状態として扱うこと、プロパティ拒否リストの6時間キャッシュ（許可リスト化）、リレーション列のLLM書き込みの追加制限、`targetSdk` の引き上げは今後の課題です。
- 対応ABIは arm64-v8a のみです。

## リリース前チェックリスト

`docs/superpowers/manual-checks.md` の「必須（出荷前）」を上から順に実施し、結果記入欄に記録してください。自動検証の範囲とリリースの内訳は `docs/superpowers/RELEASE-NOTES-0.1.md` にあります。

## ライセンス

アプリ内の「設定 → ライセンス」と `THIRD_PARTY_LICENSES.md` を参照してください（Saba, Bullet3, glm, spdlog, stb_image, AndroidX, Kotlin, kotlinx, OkHttp/Okio）。
