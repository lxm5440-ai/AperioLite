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