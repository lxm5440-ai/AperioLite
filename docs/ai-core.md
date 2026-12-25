# Aperio AI Core

AperioLite owns the model boundary. UI, voice, tools and task workflows should call the
same AI Core contract instead of choosing a vendor-specific endpoint themselves.

## Current routing contract

- **Gemini native**: detected only from Gemini's supported native endpoint/key signals;
  requests use Gemini's native API adapter and tool-history format.
- **Anthropic native**: detected from Anthropic's official endpoint or the supported
  Anthropic key/model combination; requests use the Messages API adapter and native
  tool-history format.
- **Compatible provider**: every other user-configured endpoint remains on the
  compatible chat protocol. This is a wire-format compatibility mode, not a default
  vendor and not a requirement to use any particular company.

`AICore.route()` is the single protocol decision point.
`AICore.request()` builds the authenticated HTTP request and delegates native
authentication to the matching adapter. The main chat request helper and the
floating voice chat now use this contract.

## Ownership and safety rules

1. Provider credentials stay in the user's selected profile and encrypted Store fields.
2. A route is selected from the configured endpoint/key/model; AP does not send a
   credential or prompt to a different vendor as an implicit fallback.
3. Model choice and API capability are separate: a configured model is not assumed
   to support tools, images, audio or long context until the capability checks say so.
4. Long-term memory, conversation history, tool permissions, task state and user data
   belong to AP, not to a provider account.
5. Adding a provider means adding an adapter and tests, not changing the chat UI.
6. Future automatic fallback must be explicit and policy-controlled: the user can
   choose allowed providers, data-sharing scope, cost limits and whether retry is
   permitted. A failed request must never silently disclose content to another vendor.

## Roadmap boundary

The current façade unifies chat request routing for the providers already supported
by the application. It does not magically grant access to every API, inherit any
vendor's subscription, or make unsupported APIs compatible. Search, speech, image,
video and external tools remain capability adapters and should be registered through
the same AP-owned capability/permission model as they are brought under the Core.

## 执行计划安全与可靠性约束

- `ToolOrchestrator` 是候选计划执行的防御层，不替代真实 `ToolPipeline` 的权限和停止检查。硬禁止风险必须在候选筛选与执行入口均拒绝。
- 依赖关系不是展示字段：后续步骤只有在其所有前置步骤均达到 `VERIFIED_SUCCESS` 时才执行。失败、未验证、确认未通过或未知依赖均阻断下游步骤。
- 超时通过 `Future.cancel(true)` 请求中断，并关闭专用执行池；Java 无法安全强杀不响应中断的阻塞代码，因此结果必须保留“执行状态可能未知”的诚实语义。


## Model degradation

The chat request path now has a bounded degradation path: full tool list → compact (up to three) tools → plain chat. It runs after protocol-specific retries; HTTP 429 is excluded from an extra degradation request to avoid silently spending more quota. Stop/cancel checks remain in force.

The same bounded path also handles successful HTTP responses with malformed JSON or a
missing compatible choices.message envelope. Per-profile timeoutMs now controls
the chat read timeout through the shared HTTP client; unset profiles retain the
120-second default.
