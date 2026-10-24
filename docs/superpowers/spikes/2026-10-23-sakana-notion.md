# 技術スパイク: Sakana の tools/stream と Notion OAuth の戻り先URL

実施日: 2026-10-23

## 決定（1行ずつ）

- Sakana: streaming=true, tools=false （UNVERIFIED — ユーザーのAPIキーが必要。既定の仮定。手順は下記）
- Notion戻り先: custom scheme 受理 → Task 17 (REST代替) は不要（App Links は未検証・不要）

## 1. Sakana（未検証）

APIキーが無いため `fugu` / `sakana-namazu` の実呼び出しは未実施。判定: **UNVERIFIED — needs user key; default assumed: streaming=true, tools=false**。

確認できた事実（キー無しで実行）:

```
curl -i -X POST https://api.sakana.ai/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"fugu","messages":[{"role":"user","content":"hi"}]}'
```

結果: `HTTP/2 401`、`content-type: application/json`、本文
`{"error":{"message":"Missing API key","type":"authentication_error","param":null,"code":null}}`
（エンドポイントは存在し、OpenAI互換のエラー形式。認証ヘッダ形式はキー付きで未確認、Bearer を想定。）

### 実行手順（キーを持つ人が実行）

```
export SAKANA_API_KEY=...   # ユーザーのキー

# (a) stream:true 単体 — fugu
curl -sS -i -N https://api.sakana.ai/v1/chat/completions \
  -H "Authorization: Bearer $SAKANA_API_KEY" -H 'Content-Type: application/json' \
  -d '{"model":"fugu","stream":true,"messages":[{"role":"user","content":"こんにちは"}]}'

# (a) stream:true 単体 — sakana-namazu
curl -sS -i -N https://api.sakana.ai/v1/chat/completions \
  -H "Authorization: Bearer $SAKANA_API_KEY" -H 'Content-Type: application/json' \
  -d '{"model":"sakana-namazu","stream":true,"messages":[{"role":"user","content":"こんにちは"}]}'

# (b) ダミー tools 付き — fugu（stream なし）
curl -sS -i https://api.sakana.ai/v1/chat/completions \
  -H "Authorization: Bearer $SAKANA_API_KEY" -H 'Content-Type: application/json' \
  -d '{"model":"fugu","messages":[{"role":"user","content":"東京の天気をget_weatherで調べて"}],"tools":[{"type":"function","function":{"name":"get_weather","description":"Get weather","parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}]}'

# (b) ダミー tools 付き — sakana-namazu
curl -sS -i https://api.sakana.ai/v1/chat/completions \
  -H "Authorization: Bearer $SAKANA_API_KEY" -H 'Content-Type: application/json' \
  -d '{"model":"sakana-namazu","messages":[{"role":"user","content":"東京の天気をget_weatherで調べて"}],"tools":[{"type":"function","function":{"name":"get_weather","description":"Get weather","parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}]}'
```

判定基準: (a) は `text/event-stream` で `data: {...choices[0].delta...}` が流れ `data: [DONE]` で終わればstreaming=true。(b) は 200 かつ `choices[0].message.tool_calls` が返ればtools=true（400/無視/本文のみならfalse）。必要なら (b) に `"stream":true` を足した組合せも確認する。

### 結果を反映する方法

`ProviderRegistry`（Task 10）内の Sakana の capabilities 定数（1箇所）を、結果に合わせて streaming/tools の値へ変更するだけでよい。結果はこのファイルに追記する。`docs/superpowers/manual-checks.md` にも項目を追加済み。

## 2. Notion OAuth（実施済み）

### protected resource metadata

```
curl -i https://mcp.notion.com/.well-known/oauth-protected-resource
```

HTTP 200:

```
{"resource":"https://mcp.notion.com","authorization_servers":["https://mcp.notion.com"],"scopes_supported":["default"],"bearer_methods_supported":["header"],"resource_name":"Notion MCP (Beta)"}
```

### authorization server metadata

```
curl -i https://mcp.notion.com/.well-known/oauth-authorization-server
```

HTTP 200（主要項目）:

| 項目 | 値 |
|---|---|
| issuer | https://mcp.notion.com |
| authorization_endpoint | https://mcp.notion.com/authorize |
| token_endpoint | https://mcp.notion.com/token |
| registration_endpoint | https://mcp.notion.com/register |
| revocation_endpoint | https://mcp.notion.com/token |
| introspection_endpoint | https://mcp.notion.com/introspect |
| scopes_supported | `default`, `ema_issuer:manage` |
| response_types_supported | `code` |
| grant_types_supported | `authorization_code`, `refresh_token`, `urn:ietf:params:oauth:grant-type:jwt-bearer` |
| code_challenge_methods_supported | `S256`（のみ） |
| token_endpoint_auth_methods_supported | `client_secret_basic`, `client_secret_post`, `none`, `private_key_jwt` |
| authorization_response_iss_parameter_supported | true（認可応答に `iss` が付く） |
| client_id_metadata_document_supported | true |

### 動的クライアント登録（1回）

```
curl -i -X POST https://mcp.notion.com/register -H 'Content-Type: application/json' -d '{
  "client_name":"Character Chat (spike)",
  "redirect_uris":["uk.nordtek.characterchat://oauth"],
  "grant_types":["authorization_code","refresh_token"],
  "response_types":["code"],
  "token_endpoint_auth_method":"none"}'
```

結果: **HTTP/2 201**

```
{"client_id":"APZfHpiKOA0On4A4","redirect_uris":["uk.nordtek.characterchat://oauth"],"client_name":"Character Chat (spike)","grant_types":["authorization_code","refresh_token"],"response_types":["code"],"token_endpoint_auth_method":"none","client_id_issued_at":1792745531}
```

custom scheme は受理されたため、https 診断（example.com）は実施していない。App Links は未検証（ドメイン無し）。ユーザー認可フローは実施していない（認可画面での実際のリダイレクトは未確認。登録時の受理のみ確認）。この client_id はスパイク用で、本実装では起動時に動的登録し直す前提。

### tools/list の未認証アクセス

```
curl -i -X POST https://mcp.notion.com/mcp -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
```

結果: `HTTP/2 401`、本文なし、ヘッダ:

```
www-authenticate: Bearer realm="OAuth", resource_metadata="https://mcp.notion.com/.well-known/oauth-protected-resource/mcp", scope="default"
```

未認証では到達不可（想定通り）。401 の `WWW-Authenticate` から resource_metadata を辿って発見できる。

## 3. 後続タスク向けの事実

- トークンエンドポイント認証: 公開クライアントは `none`（登録時に受理）。PKCE は `S256` のみ。
- `scope`: protected resource は `scopes_supported: ["default"]`、401 の `WWW-Authenticate` も `scope="default"`。`scope` が必須かは認可フローを実施していないため未検証。`scope=default` を送るのが安全。
- 戻り先URI: `uk.nordtek.characterchat://oauth`（登録 URI と認可リクエストの `redirect_uri` は完全一致させる）。
- 認可応答に `iss` パラメータが付く（RFC 9207）。検証してもよい。
- refresh_token grant は登録・サポートされている。

## 追記 2026-10-24: 実機での確認結果（ユーザー端末のSakanaキー、アプリ経由）
- `sakana-namazu` + tools: Notion の検索ツール呼び出し（notion-search）が往復し、結果を踏まえた回答が返った → **tools=true**。`SAKANA_CAPABILITIES` を `streaming=true, tools=true` に変更。
- ストリーミング表示も実機で動作を確認。`fugu` でも同様に Notion 検索のツール呼び出しが往復し、回答が返った（tools=true）。
