# AperioLite multi-OEM wake backend

## Design

AperioLite uses a provider/strategy boundary rather than hard-coding one assistant:

- **OEM assistant window backend**: Samsung Bixby, Xiaomi XiaoAI, vivo Jovi/Blue Heart, OPPO Breeno, Huawei Xiaoyi, Honor YOYO, and Meizu Aicy package profiles.
- **Android DSP backend**: only when the currently selected VoiceInteractionService can actually create an AlwaysOnHotwordDetector and the device reports the required enrollment/SoundTrigger support.
- **Offline keyword backend**: portable fallback for unsupported devices or unavailable system hotword capability.
- **Disabled**: user-selected no-wake state.

The registry is a capability selector, not proof that an OEM exposes a supported third-party hotword API. OEM assistant package/window detection and actual audio handoff are separate checks.

## Important platform constraints

1. Android VoiceInteractionService is kept running when selected as the active global voice interactor, but that alone does not grant every third-party app access to DSP hotword enrollment.
2. AlwaysOnHotwordDetector depends on keyphrase enrollment, SoundTrigger HAL and device hardware support.
3. Android 13 marks hotword-management permissions as internal/preinstalled or signature-level. A normal sideloaded app must not assume it can call privileged hotword-management APIs.
4. Accessibility window events can identify an assistant surface, but event delivery and window visibility vary by OEM. A window disappearing does not prove the microphone has been released.
5. Audio focus is not a microphone-release signal. The handoff path must check recording ownership or confirm a non-silent capture before declaring success, use bounded retries, and fail closed.
6. Android microphone foreground-service start restrictions still apply when the app is backgrounded. Do not promise an unattended handoff unless the actual launch path is allowed by the target Android release.

## Rollout

The registry and bounded handoff timing are unit-tested first. Runtime takeover remains gated until per-ROM tests confirm window detection, lock-screen behavior, foreground-service eligibility, real audio capture, and fallback behavior. The offline backend remains available as the compatibility path.
