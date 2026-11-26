# FastMetal provider (design)

## Intent
Let the user chat via FastMetal (https://fastmetal.jp), an OpenAI-compatible LLM API, with its own API key.

## Approach (chosen: B)
- A: base-URL override on the OpenAI provider. Rejected: shares one key slot with OpenAI, breaks per-provider switching.
- **B: new `Provider.FASTMETAL`, same shape as Sakana** (`OpenAiCompatClient`, fixed base `https://api.fastmetal.ai`; the client appends `/v1/...`). Chosen.

## Facts (from fastmetal docs)
Base `https://api.fastmetal.ai/v1`, `Authorization: Bearer <key>`, `GET /models`, `POST /chat/completions`. 401 invalid key, 429 budget_exceeded/rate limit.

## Decisions
- Capabilities: streaming/tools/images all `true` (user's call: implement enabled, verify on device). Docs don't state tool/image support.
- Non-goals: generic base-URL override, Anthropic-compatible endpoint, image/video generation, `/key/info` balance display.
- Risk: if tools are unsupported, memory search fails on this provider; flip `FASTMETAL_CAPABILITIES` in `ProviderRegistry.kt` and the pinning test.

## Device check (todo)
Streaming reply, model list, tool call round trip (Notion search), image attachment.
