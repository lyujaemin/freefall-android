# Freefall for Android (modeled on Freefall v0.4.0)

**Talk, it taps.** An open-source Android voice & screen agent faithfully modeled after [walidboulanouar/freefall v0.4.0](https://github.com/walidboulanouar/freefall/releases/tag/v0.4.0).

## Key Features (v0.4.0 Parity on Android)

- **Four Execution Modes**:
  - **Drive** *(guided default once allowed)*: Real taps, double-taps, long-presses, swipes, scrolls, global navigation (`back`, `home`, `recents`, `notifications`), and app/URL launching via `AccessibilityService`, with a one-tap **Stop** pill.
  - **Background**: Semantic `AccessibilityNodeInfo` actions (`press #N`, `type #N`, `focus #N`, semantic scroll) without synthesizing raw touch pointers.
  - **Dry-run**: Captures, reads UI controls, runs the planner & safety gate, and flies the Canopy Drop companion with target circles — never touches your screen.
  - **Guide**: Patient teacher with a pen — writes a full on-screen **Answer Card** and draws overlay annotations (`point`, `box`, `circle`, `arrow`, `step` badges, `pen`, `marker`) while hard-refusing every acting command.
- **Model-Agnostic Thin SSE Clients (No Vendor SDKs)**:
  - Supports **Google Gemini** (**Gemini Helium `gemini-helium`**, **Gemini 4 Neon `gemini-4-neon`**, **Gemini 4 Carbon `gemini-4-carbon`**, **Gemini 4 Hydrogen `gemini-4-hydrogen`**, **Gemini 3.5 Flash-Lite**) with automatic Gemini 4 protocol handling (no deprecated `temperature`, configurable Thinking Level `Auto`/`Minimal`/`Low`/`Medium`/`High`/`Extra` + `THINKING_HEADROOM`, `thought: true` part filtering, and `0-1000` normalized coordinate grid).
  - Also supports **OpenRouter** (`openai/gpt-6.1-terra`, `google/gemini-helium`, `google/gemini-4-neon`, `google/gemini-4-carbon`, Claude 5), **OpenAI**, **Anthropic**, **DeepSeek**, local **Ollama / Gemma 4 / Qwen VL**, and offline **Demo** (`fake:demo`, no API key).
  - Live Mode supports **Gemini 4 Live (`gemini-4-live`)**, **Gemini Live Duplex 1 (`gemini-live-duplex-1`)**, and **OpenAI Realtime**.
  - Remembers your chosen model per provider across switches and relaunches.
- **Instant Commands (~1 ms, Zero Model Call)**:
  - Supports English, Korean, and Spanish: `"scroll down"`, `"스크롤 올려"`, `"again"` / `"조금 더"` (within 15 s), `"back"` / `"뒤로"`, `"home"` / `"홈으로"`, `"open YouTube"`, `"유튜브 열어"`, `"open naver.com"`, and single-match `"Press Save"` / `"저장 눌러"`.
- **Per-Step Readback Verification & Repeat Guard (v0.4.0)**:
  - Re-reads the screen hash & Accessibility tree right after each step to catch missed clicks, doubled typed text, and false `done` claims (including switch/checkbox state verification).
  - Stops early on 3 consecutive no-change turns or repeated identical clicks.
- **Four-Stage Safety Gate & Privacy**:
  - Always asks (even with confirmations toggled off) before logins, passwords, payments/purchases, signatures, system permission prompts, or typing saved API keys/previous passwords outside password fields.
  - **v0.4.0 Offline Unread-Language Guard**: asks before pressing buttons/menus in Latin-script languages outside offline word lists (e.g., Polish `Usuń`, Turkish `Bağış`, Vietnamese `Đơn`).
  - **Password Manager Blackout & Private Mode**: blacks out 1Password, Bitwarden, KeePass, Samsung Pass, and OTP apps in captured frames and hides their element tables; opt-in Private Mode restricts capture & UI tree to a single selected app.
  - **Hardware Kill Switch**: double-press **Volume Down** (or hardware **Esc**) within 1 second to stop immediately.
  - **KeyStore Encryption & Redaction**: API keys encrypted with Android KeyStore AES-256-GCM and scrubbed from all logs, errors, and history; typed text is logged only as `[typed N chars]`.
- **Voice, Live Mode (Preview) & Remote Brain Pairing**:
  - On-device Android `SpeechRecognizer`, strict loopback `127.0.0.1` Local Whisper STT, or OpenAI STT; spoken TTS replies off by default.
  - Full-duplex **Live Mode** preview (Gemini Live & OpenAI Realtime WebSocket).
  - Optional **Freefall Protocol v1 WebSocket** client to pair with a desktop `freefall serve` brain.

- **Hybrid Macro + Qwen3.7 Flash Popup Exception Agent (v0.5.0)**:
  - **0-Cost Offline Local Macro Loop**: Repeats normalized (`0..1000`) tap sequences via `AccessibilityService.dispatchGesture()` with conservative micro random jitter (works in airplane mode with zero AI calls).
  - **Multi-Region Anchor & 3-Factor Anomaly Detection**: User-dragged fixed UI Anchor boxes (`dHash` mismatch ratio), Modal Dim luminance drop, and Frame Freeze detection with consecutive N-tick debounce and per-game profiles.
  - **Self-Learning Local Popup Cache (0-Cost First)**: 5-grid `dHash` fingerprint dismisses recurring popups locally at zero cost; auto-invalidates on recovery failure before escalating to AI.
  - **Stateless Single-Turn `Qwen3.7 Flash` Solver**: OpenRouter (`qwen/qwen3.7-flash`, `reasoning: {enabled: false/true}`) and Alibaba DashScope compatible endpoints, immutable prompt-cache-optimized system prompt, non-thinking -> thinking hybrid retry, optional 1-time fallback model, strict JSON extraction + `0..1000` validation + Korean/English payment/delete/ad blacklist forced `abort`.
  - **Safety, Capture Guard & Observability**: Android 11–16+ `takeScreenshot(Display.DEFAULT_DISPLAY)` with `Mutex` + minimum interval guard (`1500ms`), immediate `HardwareBuffer`/`Bitmap` disposal for 4GB RAM Android 14 devices, Circuit Breaker (3 consecutive failures in 10 min -> halt + high-priority notification), Dry-Run crosshair target overlay, minimizable floating macro control bar, USD/KRW token cost dashboard, and log export.

## Build & Test

```bash
cd freefall-android
./gradlew testDebugUnitTest lintDebug assembleDebug   # Run unit tests, Lint, and build debug APK
./gradlew assembleRelease                             # Build minified release APK
```

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`
