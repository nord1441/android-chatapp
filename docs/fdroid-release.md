# F-Droid 公開までの課題

2026-12-30 時点。F-Droid の実際のビルドとスキャナは走らせていないため、ビルドまわりは見込みです。

## 対応済み（`e826199`）

- [x] 本体のライセンスを追加（`GPL-3.0-only`、`LICENSE` と README）
- [x] `dependenciesInfo` を無効化（署名した release APK に依存関係ブロックが無いことを確認）
- [x] ストア掲載情報を追加（`fastlane/metadata/android/{en-US,ja}/`: タイトル、説明、変更履歴、アイコン）
- [x] 履歴の確認: シークレット、モデル、モーションは含まれていない（パターン照合とファイル一覧による確認）

## 残っている課題

### 申請の前提

- [ ] GitHub リポジトリを Public にする（現在の公開状態は未確認）
- [ ] 公開開発の期間: ポリシーでは 6 か月以上（例外あり）。最初のコミット 2026-10-23 から公開扱いになる場合で 2027-04-23 頃。Public 化がそれより後の扱いになる可能性もある

### ビルドと検証

- [x] Android SDK を `~/Android/Sdk` に用意
- [x] JDK 17 を `~/.jdks/temurin-17` に用意（ターミナルからのビルドは `JAVA_HOME` に指定。Android Studio 同梱の JDK 25 は Gradle 8.9 が非対応）
- [x] `./gradlew :app:assembleRelease` が通り、APK に依存関係ブロック（ID `0x504b4453`）が無いことを確認
- [ ] 実機確認（`docs/superpowers/manual-checks.md`）を済ませ、README の「未実施」の記述を更新

### 掲載内容

- [x] スクリーンショットを追加（`fastlane/metadata/android/{ja,en-US}/images/phoneScreenshots/`、素材なしの4画面）
- [ ] `v0.1` タグを打つ（ビルドと実機確認の後）

### F-Droid のビルドレシピ（`fdroiddata`）

- [ ] `metadata/uk.nordtek.characterchat.yml` を作成（`submodules: true`、NDK `27.0.12077973`）
- [ ] bullet3 内のバイナリ（`.exe`、`.bin` など）を `scandelete` で除去
- [ ] Saba の入れ子サブモジュール（glfw、glslang。ビルドには未使用）がスキャナに掛かる場合は同様に除去
- [ ] `fdroid lint` / `fdroid build` で確認してからマージリクエストを出す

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
