# F-Droid 公開までの課題

2026-12-30 時点。`fdroidserver` 2.4.6 での lint、スキャン、ビルドはローカル（Fedora）で成功しています。F-Droid 本家のビルドサーバーでは未実行です。

## 対応済み（`e826199`）

- [x] 本体のライセンスを追加（`GPL-3.0-only`、`LICENSE` と README）
- [x] `dependenciesInfo` を無効化（署名した release APK に依存関係ブロックが無いことを確認）
- [x] ストア掲載情報を追加（`fastlane/metadata/android/{en-US,ja}/`: タイトル、説明、変更履歴、アイコン）
- [x] 履歴の確認: シークレット、モデル、モーションは含まれていない（パターン照合とファイル一覧による確認）

## 残っている課題

### 申請の前提

- [x] GitHub リポジトリを Public にする（認証なしで取得できることを確認）
- [ ] 公開開発の期間: [Inclusion Policy](https://f-droid.org/docs/Inclusion_Policy/) の「Quality Control」6 項に「公開で 6 か月以上活発に開発されていること」とある。例外は、利用者がいると示せる、作者が F-Droid で他のアプリを保守している、イベント専用アプリ、のいずれか。最初のコミット 2026-10-23 から公開扱いになる場合で 2027-04-23 頃。Public 化がそれより後の扱いになる可能性もある

### ビルドと検証

- [x] Android SDK を `~/Android/Sdk` に用意
- [x] JDK 17 を `~/.jdks/temurin-17` に用意（ターミナルからのビルドは `JAVA_HOME` に指定。Android Studio 同梱の JDK 25 は Gradle 8.9 が非対応）
- [x] `./gradlew :app:assembleRelease` が通り、APK に依存関係ブロック（ID `0x504b4453`）が無いことを確認
- [x] 実機確認（`docs/superpowers/manual-checks.md`）
- [ ] README の「実機確認が未実施」の記述を更新

### 掲載内容

- [x] スクリーンショットを追加（`fastlane/metadata/android/{ja,en-US}/images/phoneScreenshots/`、素材なしの4画面）
- [ ] `v0.1` タグを打つ（ビルドと実機確認の後）

### F-Droid のビルドレシピ（`fdroiddata`）

レシピは [`fdroid/uk.nordtek.characterchat.yml`](fdroid/uk.nordtek.characterchat.yml) にあります。

- [x] レシピを作成（`submodules: true`、NDK `27.0.12077973`）
- [x] bullet3 の `build3/`、`data/`、`examples/` 内のバイナリ（スキャナのエラー 36 件）を `scandelete` で除去。`data/` などの `.stl` は警告のみ残る
- [x] Saba の入れ子サブモジュールはスキャナに掛からなかった
- [x] `fdroid lint` と `fdroid build` が成功（コミット `67575e7`）
- [ ] `v0.1` タグを打った後、レシピの `commit` をタグのコミット（40 桁）に差し替える
- [ ] GitLab で `fdroiddata` をフォークし、`metadata/` にレシピを追加してマージリクエストを出す

## 公開前に決めること

後から変えにくい項目です。

- [x] **アプリ ID**: `uk.nordtek.characterchat`。`nordtek.uk` は自己所有（公開後は変更できない）
- [ ] **再現可能ビルド**: 自分の署名で配布するか。後から署名を切り替えると利用者は再インストールになる。ネイティブの build-id と baseline profile が差分の原因になりやすい

## 掲載時に付きそうな Anti-Feature（掲載自体は可能）

| Anti-Feature | 理由 | 対策 |
|---|---|---|
| NonFreeNet | 会話機能が OpenAI / Anthropic / Gemini / Sakana / FastMetal に依存。Notion 連携も独自サービス | OpenAI 互換の接続先 URL を設定できるようにすると、外せる可能性がある |
| TetheredNet（可能性、推測） | 接続先 URL がコードに固定されている | 同上 |

- [x] 接続先 URL の設定は、今は追加しない（掲載時に上の Anti-Feature が付くことは受け入れる）。リリース版は https のみなので、LAN 内の http サーバーには接続できない

## 補足

- `targetSdk 34` は Google Play 向けの課題で、F-Droid の障害ではない
- 音声入力は端末の音声認識サービスに依存する（説明文に記載済み）

## 参照

- [Inclusion Policy](https://f-droid.org/docs/Inclusion_Policy/)
- [Anti-Features](https://f-droid.org/docs/Anti-Features/)
- [Inclusion How-To](https://f-droid.org/docs/Inclusion_How-To/)
- [Reproducible Builds](https://f-droid.org/en/docs/Reproducible_Builds/)
