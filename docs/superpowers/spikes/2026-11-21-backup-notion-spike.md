# 技術スパイク: Notion MCP の実際の応答（チャット全文バックアップ）

実施日: 2026-11-21。使用: このセッションの Notion MCP（`mcp__claude_ai_Notion__notion-*`、アプリが使う mcp.notion.com と同じツール群）。対象は利用者が指定した検証用DB 1つだけ（データベース `41f7c1f8f3548076828bcb80ba526920`、データソース `collection://41f7c1f8-f354-8057-af6a-000b6d16f4b3`）。テスト用ページ30件は `[spike] ...` の名前で残してある（利用者が削除する）。

見本ファイルは `app/src/test/resources/notion-backup/`。種別:
- 応答をそのまま書き写したもの（行の省略なし）: `create-page.json`, `create-page-edge-cases.json`, `update-page.json`, `search-empty.json`, `search-datasource-highlight.json`, `fetch-database.json`。
- 応答から**行を間引いたもの**（残した行は原文のまま。`results` の一部だけ）: `search-datasource.json`（30件中3件）, `query-view-page1.json`（10件中2件）, `query-view-last-page.json`（10件中末尾2件）, `query-rows.json`（3件中3件。全件）。
- **再シリアライズしたもの**（`text` の本文は応答どおりだが、JSON は Python で書き直し、末尾のスキーマ表を省略）: `fetch-page-roundtrip.json`（`LONG:` の数字列を中略と明記）, `fetch-page-codeblock.json` と `fetch-page-edge-cases.json`（5000文字の行は、応答にあった100文字の単位を50回並べ直したもの。送信値と同一で、応答の末尾 `END5000` まで欠けが無いことは目視確認）。**バイト単位の原本ではない。**

## この計画を変える発見（先に読む）

設計の前提は **条件付きで成り立つ**。次の4点を設計・Task 4 以降に反映する必要がある。

1. **本文は Markdown として解釈され、そのままでは往復しない。** 平文で書くと、行内の ``` が壊れ、`` `x` `` が `<code>x</code>` に、`&amp;` が `&` に、`<`が`\<`に変わり、改行が `<br />` になる（3節）。
   **回避策（検証済み）: 本文は必ず「フェンス付きコードブロック」の中に入れて書く。** コードブロック内は、バッククォート・`<`・`&amp;`・`\`・絵文字・空行・行頭の空白・タブ・行末の空白・5000文字の1行まで、すべて一字も変わらず戻った。ただし:
   - **追加検証（修正ラウンド1）**: 先頭の空行、末尾の空行、空の本文、追記（`insert_content`）で送った5000文字の1行、連続4回の追記ブロックも、すべて送ったとおり戻り、順序も保たれた（8節）。**不一致のケースは無かった。** 例外・未検証: (i) 空の本文（フェンス内に行なし）と空行1つの本文は、どちらも「空行1つ」で戻り区別できない（無害。本文を空にしない）。(ii) **CRLF は未検証**（このセッションのツール経路では CR を送れなかった）。アプリは本文から `\r` を除くか、JSON の `\r\n` エスケープ（生の改行を含まない）で送ること。
   - フェンスは本文中の最長のバッククォート連続より長くする（本文に ``` があれば ```` ` を使う。検証済み）。
   - 言語名は正規化される（`text` で送ると `txt` で戻る）。固定の言語名を使い、戻りの言語名は読み捨てる。
   - 言語名を省くと `javascript` が補われる。必ず言語名を付ける。
2. **1要素2000文字の上限は観測されなかった。** コードブロック内の5000文字の1行は分割も切り詰めもされず、1行で戻った（それ以上は未検証）。設計の「2000超は分割」は、Notion MCP 側の制限としては不要。ただし Notion API 本来の上限は rich_text 1要素2000文字で、MCP が内部で分割して返しているだけの可能性がある。分割しても害は無いので、実装は設計どおり（安全側に）分割して良い。上限の実測値は不明（5000で未到達）。
3. **一覧は `notion-search` では不十分。`notion-query-data-sources` を使う。**
   - `notion-search`（`data_source_url` 付き）は、データソース内のページを返せる（30件すべて返った）が、**続きの取得（カーソル）が無く**、上限は `page_size` の最大50件、順序は関連度で不定、**プロパティ（セッションID・メッセージ数・最終更新）は返さない**（id・title・url・timestamp・highlight だけ）。クエリ語が必須（空クエリは不可）。作成直後は索引に反映されず、`spike` で1件しか返らない時間があった（数十秒以内に解消）。→ 一覧には使えない。
   - `notion-query-data-sources` の `view` モード（ビューURLと `page_size` 最大100、続きは `next_cursor` を `start_cursor` に渡す）が、**プロパティ込み・カーソル付き**で一覧を返す。30件を10件×3回で取得できた。ただし**設計の許可リスト（作成・更新・取得・検索）に無いツール**で、ビューURLが要る（取得: `notion-fetch` でDBを取るとビューURLが返る）。`rows` モード（`data_source_url`＋`filter`＋`sort`、`limit` 最大50）は並べ替え・絞り込みができるが、`has_more` だけで**カーソルを返さない**。`view` モードは並び順を指定できず、順序は一定でない（作成順でも名前順でもなかった）。
   - 決めること: 許可リストに `notion-query-data-sources` を加えるか（推奨。カーソル付き・プロパティ付き）、検索だけで済ませるなら「最大50件・プロパティ無し・都度 `notion-fetch` で補う」設計に変えるか。
4. **日時は UTC に正規化されて戻る。** `2026-11-21T10:00:00+09:00` で書くと `2026-11-21T01:00:00.000Z` で戻る（`fetch-page-roundtrip.json`）。タイトルは `[`・`]` が `\[`・`\]` にエスケープされて戻る（`名前` の値。`fetch-page-roundtrip.json`、`query-view-*.json`）。

その他、設計に影響する小さな点:
- 書き込み系（`create-pages`, `update-page`）の応答は極小（IDとURL、または `page_id` だけ）。更新後の内容は返らない。
- 日付を送らずに作ったページ（`fetch-page-codeblock.json` の `日時`）では、応答に `date:日時:start` が無く、`date:日時:is_datetime:0` だけが残る。日付を送ったページで `is_datetime` を省いた場合の挙動は未検証（送るときは常に `is_datetime` を明示した）。
- 同名の列追加は `notion-update-data-source` の DDL（下記）で、1回で6列追加できた。
- レート制限の兆候は一切出なかった（下記）。

## 1. データベースとスキーマ

### 1.1 `notion-fetch`（データベース）
引数: `{"id":"41f7c1f8f3548076828bcb80ba526920"}`
応答: `fetch-database.json`（全文。データソースURLとビューURL `view://41f7c1f8-f354-8021-802c-000c3f94d624` が返る）。最初は列が「名前」（title）だけだった。

### 1.2 `notion-update-data-source`（列の追加）
引数:
```
{"data_source_id":"collection://41f7c1f8-f354-8057-af6a-000b6d16f4b3",
 "statements":"ADD COLUMN \"日時\" DATE; ADD COLUMN \"キャラ\" RICH_TEXT; ADD COLUMN \"LLM\" RICH_TEXT; ADD COLUMN \"セッションID\" RICH_TEXT; ADD COLUMN \"メッセージ数\" NUMBER; ADD COLUMN \"最終更新\" DATE"}
```
応答（要点。全文は長いので抜粋）: `{"result":"Updated data source: ...` の中に schema として `LLM/キャラ/セッションID` が `"type":"text"`、`メッセージ数` が `"type":"number"`、`日時`/`最終更新` が `"type":"date"`（`querySqlColumns` に `date:日時:start`, `date:日時:end`, `date:日時:is_datetime`）。SQLite 表定義は `"メッセージ数" FLOAT`、`"date:最終更新:start" TEXT` など。

## 2. ページ作成・追記・更新

### 2.1 `notion-create-pages`（(a) 作成の引数と返るID）
引数:
```
{"parent":{"type":"data_source_id","data_source_id":"41f7c1f8-f354-8057-af6a-000b6d16f4b3"},
 "pages":[{"properties":{"名前":"[spike] roundtrip","date:日時:start":"2026-11-21T10:00:00+09:00","date:日時:is_datetime":1,
   "キャラ":"テスト太郎","LLM":"fugu","セッションID":"spike-0001","メッセージ数":3,
   "date:最終更新:start":"2026-11-21T10:05:00+09:00","date:最終更新:is_datetime":1},
  "content":"初期本文 line1"}]}
```
応答: `create-page.json`。返るのは `id`（ダッシュ付きUUID）、`url`、`properties`（送った値のエコー）だけ。`parent` に `{"type":"database_id","database_id":"41f7c1f8f3548076828bcb80ba526920"}` を使っても、このDB（データソースが1つ）では作成できた（`create-page-edge-cases.json`）。ツールの説明では複数データソースのDBでは不可なので、`data_source_id` を使う方が安全（複数データソースでの `database_id` は未検証）。1回の呼び出しで28件を同時に作成できた（上限は schema 上100件）。

### 2.2 `notion-update-page` `insert_content`（(b) 末尾への追記）
引数: `{"page_id":"41f7c1f8-f354-810d-8531-c98e09a3f160","command":"insert_content","position":{"type":"end"},"content":"..."}`（`position` を省いても末尾追記）。3回実行:
1. `append1 single line`
2. 2000文字超の1行（`LONG:` + `0123456789` の繰り返し + `END`、約2650文字）
3. ``` を含む複数行（3.1節の「送った本文」。`kotlin` のフェンスを含み、平文として送った）

上の3回は平文の追記。**コードブロックで包んだ追記**の引数は8節に記録した（単一行、5000文字の長い行、ネストした ``` を含む複数行、空行、連続追記）。

応答（3回とも同じ形）: `update-page.json` = `{"page_id":"..."}`。所要時間は取れず（下記）。
追記は別ブロックとして末尾に付く（段落同士は空行で区切られて戻る）。コードブロックの追記も別のコードブロックとして付いた（`````txt` の後に ```` ```txt ```` が続く。`fetch-page-codeblock.json`）。

### 2.3 `notion-update-page` `update_properties`
引数: `{"page_id":"41f7c1f8-f354-81bb-b1d3-ff11f48f189e","command":"update_properties","properties":{"メッセージ数":5,"date:最終更新:start":"2026-11-21T11:00:00+09:00","date:最終更新:is_datetime":1}}`
応答: `{"page_id":"..."}`。次の `notion-fetch` で `メッセージ数:5`、`最終更新:2026-11-21T02:00:00.000Z` に更新されていた。

## 3. (d) `notion-fetch`（ページ）と本文の往復

引数: `{"id":"41f7c1f8-f354-810d-8531-c98e09a3f160"}`。応答: `fetch-page-roundtrip.json`（`text` 内に `<properties>{...}</properties>` のJSONと `<content>...</content>` がある。末尾のスキーマ表は省略。`LONG:` の数字列は中略し、その旨を行内に記載）。

### 3.1 平文で書いた場合（往復しない）
送った本文（2.2の3回目）:
````
SPECIAL: ```kotlin
val x = "a<b>&amp;" // back\slash \n \\ \` `inline`
```
emoji 😀🎉 <tag> &lt; & * _ # [link](http://x.y) ~~s~~ | table | $math$ {"k":"v\n"}
tail line
````
戻った本文:
```
SPECIAL: \`\`\`kotlin<br />val x = "a\<b>&" // back\\slash \\n \\ \` <code>inline</code>

```javascript
emoji 😀🎉 <tag> &lt; & * _ # [link](http://x.y) ~~s~~ | table | $math$ {"k":"v\n"}
tail line
```
```
規則: (1) 行頭でない ``` は `\`\`\`` にエスケープされ、後続の ``` で囲まれた行は別ブロックとして言語 `javascript` が補われる。(2) 段落内の改行は `<br />`。(3) `&amp;` は `&` になり実体参照が潰れる。(4) `<b>` 等は `\<` にエスケープされる場合とそのままの場合がある。(5) `` `x` `` は `<code>x</code>`。(6) `\` の扱いも一定でない。→ 平文は不可逆。
2000文字超の1行（`LONG:...END`）は、平文でも分割されず1段落で戻った。

### 3.2 コードブロックで書いた場合（往復する）
`notion-create-pages` の `content` に、フェンス4つ + `text` で次を入れた（`fetch-page-codeblock.json` で戻りを確認）:
- 1行目 `line1 with ``` fence inside`、続いて ```` ```kotlin ```` ... ```` ``` ```` の入れ子、空行、絵文字、`<tag> &lt; & * _ # [link](...)`、`{"k":"v\n"}`、行頭の空白、タブ、行末の空白、`LONG5000:`+5000文字の1行（100文字の単位×50、`END5000` で終端）、`last line`。

戻り: 開きフェンスが `````txt`（言語は `text`→`txt`）、本文は送ったとおり**全一致**（5000文字の行は1行のまま、末尾の `END5000` まで欠けなし）、閉じフェンス ``````。追記したコードブロックも一致。`fetch-page-codeblock.json` の5000文字の行は、応答にあった単位の繰り返しを再生成してある（送信値と同一）。

実装への指示（Task 4 以降）: 本文JSONは「フェンス長 = 本文中の最長バッククォート連続 + 1（最小3）、言語名は固定」のコードブロックで包んで書き、読み戻しは「先頭のフェンス行と、同じ長さの最後のフェンス行を取り除く」で解く。連続する複数のコードブロック（追記分割）は、ブロックごとに解いて結合する。ブロック間の空行は区切りで、本文ではない。

## 4. (c) データソース内のページ一覧

作成: 上の2ページ + `notion-create-pages` 1回で28ページ（`[spike] list 01..28`、`セッションID=spike-list-NN`、`メッセージ数=NN`）= 計30ページ。

### 4.1 `notion-search`（`data_source_url` 付き）
引数: `{"query":"spike list","data_source_url":"collection://41f7c1f8-f354-8057-af6a-000b6d16f4b3","page_size":50,"max_highlight_length":0}`
応答: `search-datasource.json`（30件中3件に省略。実際は30件すべて返った）。各件: `id`, `title`, `url`, `type:"page"`, `highlight`, `timestamp`, `path`, `verification`, `parent_data_source_url`。**カーソルも has_more も無い。** プロパティは含まれない。`max_highlight_length:0` で highlight は空文字。
別の引数（`{"query":"spike",...}`）では作成直後に1件だけ返った（`search-datasource-highlight.json`。highlight は `**spike**-**list**-01` のようにセッションIDの一致箇所）。ヒットゼロは `search-empty.json`（`notices` が付く）。

### 4.2 `notion-query-data-sources` view モード（推奨）
引数（1ページ目）: `{"data":{"mode":"view","view_url":"https://app.notion.com/p/41f7c1f8f3548076828bcb80ba526920?v=41f7c1f8f3548021802c000c3f94d624","page_size":10}}`
応答: `query-view-page1.json`（10件中2件に省略。省略部分は同形）。末尾に `"has_more":true,"next_cursor":"s:mcp_non_archived_9da26d3e-a305-4e82-b644-9a37cb29db0b:41f7c1f8-f354-814a-8b06-dfed3742f278"`。
2ページ目: 同じ引数に `"start_cursor":"<next_cursor>"` を足す → 10件 + 新しい `next_cursor`。3ページ目 → 10件、`"has_more":false`（`query-view-last-page.json` は実際の最終ページ10件のうち末尾2件の行と `has_more:false` で、他の8件は省略した）。計30件、重複なし・欠けなし（取得した30件のセッションIDを確認）。
各行: `LLM`, `セッションID`, `メッセージ数`, `date:最終更新:start`（値があるとき）, `date:最終更新:is_datetime`, `date:日時:start`, `date:日時:is_datetime`, `キャラ`, `名前`（`\[...\]` エスケープ済み）, `url`。**ページIDは `url` の末尾32桁（ダッシュ無し）から取る**（`id` キーは無い）。
1回の上限: `page_size` 最大100。並び順は不定（毎回同じとは限らない前提で、アプリ側で `最終更新` により並べ替える）。

### 4.3 `notion-query-data-sources` rows モード
引数: `{"data":{"mode":"rows","data_source_url":"collection://41f7c1f8-f354-8057-af6a-000b6d16f4b3","limit":3,"sort":[{"property":"メッセージ数","direction":"descending"}]}}`
応答: `query-rows.json`（28, 27, 26 の順。`has_more:true` だが `next_cursor` は返らない）→ 続きの取得は不可。上位N件の取得（例: 最新の最終更新順）には向く。

## 5. (e) 所要時間とレート制限

このセッションのツール呼び出しには所要時間の計測値が表示されないため、**秒数は取れていない**（所要時間についての記述はしない）。30件弱のページ作成も1回の呼び出しで完了した。呼び出しは合計約25回を数分内に連続で行ったが、**レート制限・429・再試行の指示は一度も出なかった。** 実機アプリ（HTTP）での所要時間は、Task 4 の実装後に計測が必要。

## 6. 設計の前提の判定

- 一覧が取れない → 取れる（`notion-query-data-sources` view モード。検索だけでは不十分）。
- 本文が往復で一致しない → 平文は不一致、コードブロックで包めば一致。
- 1要素2000文字未満 → 該当せず（5000文字の1行でも分割・欠けなし）。
- 検索がプロパティを返さない → 事実。一覧には `query-data-sources` を使う。

## 8. 修正ラウンド1: 往復の境界ケース（追加検証）

ページ `[spike] edge cases`（id `41f7c1f8-f354-8125-9ac0-e773f8101291`）。作成は `notion-create-pages`、`parent` は `{"type":"database_id","database_id":"41f7c1f8f3548076828bcb80ba526920"}`、`pages:[{"properties":{"名前":"[spike] edge cases","セッションID":"spike-0003","メッセージ数":0},"content":"```text\n\ncreate-leading-blank\n```"}]`（応答 `create-page-edge-cases.json`）。
以降はすべて `notion-update-page` で `{"page_id":"41f7c1f8-f354-8125-9ac0-e773f8101291","command":"insert_content","position":{"type":"end"},"content":<下表>}`。応答はすべて `{"page_id":"..."}`（`update-page.json` と同形）。1メッセージで順に送った。取得は `notion-fetch`、結果は `fetch-page-edge-cases.json`（`<content>` の全体が1ページ分）。

| # | 送った `content`（`\n` は改行） | 戻り（言語は `text`→`txt`） |
|---|---|---|
| 作成時 | `` ```text\n\ncreate-leading-blank\n``` ``（先頭に空行） | `` ```txt\n\ncreate-leading-blank\n``` `` 一致 |
| 1 単一行 | `` ```text\nsingle-line append\n``` `` | 一致 |
| 2 先頭の空行 | `` ```text\n\nappend-leading-blank\n``` `` | 一致（空行が残る） |
| 3 末尾の空行 | `` ```text\nappend-trailing-blank\n\n``` `` | 一致（空行が残る） |
| 4 空本文 | `` ```text\n``` `` | `` ```txt\n\n``` ``（空行1つで戻る） |
| 5 空行1つ | `` ```text\n\n``` `` | `` ```txt\n\n``` ``（4と同一。区別不能） |
| 6 複数行 | `` ```text\ncrlf-1\ncrlf-2\ncrlf-3\n``` ``（名前に反して LF のみ。CR は送れていない） | 一致 |
| 7 ネスト | ````` ````text\nmulti ``` nested\n```kotlin\nx\n```\nend\n```` ````` | 一致（4連フェンス） |
| 8-11 連続4回 | `` ```text\nseq-N\n``` ``（N=1..4を別々の呼び出しで） | 4ブロックとも送信順に並ぶ |
| 12 長い行 | `` ```text\nLONG5000-APPEND:`` + 100文字単位×50 + ``END5000\n``` `` | 一致。1行のまま、分割・欠けなし（追記経由でも） |

アプリが守る規則（Task 4）:
- JSON Lines の各行は生の改行を含まない（`\n`・`\r` は JSON エスケープ）ので、本文は「改行区切りの行」だけで、先頭・末尾の空行や CRLF は**発生させない**。この境界は実運用では問題にならない（検証でも不一致は無かった）。
- 書くときはブロックの先頭・末尾に空行を入れず、空の本文のブロックを作らない（空と空行1つは区別できない）。
- 読むときは、先頭のフェンス行と、同じ長さの最後のフェンス行の間を、そのまま（途中の空行も保持して）取り出す。ブロックが複数あれば出現順に結合する。4つ連続の追記でも順序は保たれた。
- 解くときは、行頭から始まる開きフェンス（バッククォート N 個 + 言語名）から、同じ N 個だけの行までを1ブロックとして数える。本文中に N 個以上のバッククォート連続は無い（書き手がフェンス長を最長連続 + 1 にするため）。
