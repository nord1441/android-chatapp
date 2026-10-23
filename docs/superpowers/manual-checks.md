# 手動確認チェックリスト（実機・APIキーが必要な項目）

- [ ] Task 2: SakanaのAPIキーで spike 手順を実行し、streaming/tools の結果を spikes/2026-10-23-sakana-notion.md に追記。tools=true なら ProviderRegistry の Sakana capabilities を更新
- [ ] Task 3: 実機で PMX＋待機VMDを読み込み、デバッグボタンから `nativeSetMorphOverride(h, "笑い", 1f, 0.3f)` → 約0.3秒で笑顔に補間されること、`nativeClearMorphOverrides(h, 0.3f)` → 約0.3秒で元（VMDの値）に戻ること、`nativePlayAction(h, <アクションVMD>, 0.3f)` が 0 を返し（再生中に別アクションを呼んでも全身が待機へ瞬間的に戻らず滑らかに切り替わること）、待機から約0.3秒でクロスフェードして1回だけ再生され、最終フレームに向けて待機へフェードバックしてそのまま待機ループが続くこと。存在しないパスで負の値が返りクラッシュしないこと、未知のモーフ名が無視されることも確認
