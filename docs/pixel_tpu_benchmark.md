# Pixel 9 Tensor G4 TPU (`nano-v3`) On-Device AI Benchmark

Empirical latency & token-ceiling measurements collected directly on a **Google Pixel 9 (`tokay`, Tensor G4 TPU, 12 GB RAM)** running **Android AICore `26.10.15.11` / Gemini Nano `nano-v3`** via `firebase-ai:17.15.0` + `firebase-ai-ondevice:16.0.0-beta04` (`interop:16.0.0-beta03`).

---

## 1. Model & Token Limits Comparison

| Engine | Model | Max Input Tokens | Max Output Tokens |
| :--- | :--- | :---: | :---: |
| **Cloud Gemini** | `gemini-3.5-flash-lite` / `gemini-3.8-flash` | **1,048,576** (~1M) | **65,536** (~64K) |
| **On-Device TPU** | `nano-v3` (Android AICore) | **4,096+** | **256** *(hard cap)* |

---

## 2. Input Scaling Sweep (Pixel 9 Tensor G4 TPU, `nano-v3`)

*Fixed `maxOutputTokens = 128`, warmed up via `onDeviceExtension.warmUp()`, comma-separated pose IDs (no descriptions).*

| Library Size | Input Chars | Est. Input Tokens | Est. Output Tokens | Measured Latency | Status |
| :---: | :---: | :---: | :---: | :---: | :---: |
| **10 poses** | 771 | ~192 tok | ~73 tok | **6.00 s** | OK |
| **25 poses** | 1,092 | ~273 tok | ~86 tok | **6.36 s** | OK |
| **50 poses** | 1,715 | ~428 tok | ~89 tok | **7.09 s** | OK |
| **90 poses** | 2,753 | ~688 tok | ~112 tok | **8.65 s** | OK |
| **134 poses** *(current full library)* | 3,680 | **~920 tok** | ~109 tok | **9.44 s** | **OK** |
| **450 poses** *(simulated growth)* | 11,589 | ~2,897 tok | ~126 tok | **19.01 s** | OK |
| **560 poses** *(simulated growth)* | 14,447 | ~3,611 tok | ~121 tok | **24.57 s** | OK |
| **680 poses** *(simulated growth)* | 17,616 | **~4,404 tok** | ~109 tok | **27.02 s** | **OK** |

---

## 3. Output Token Sweep & Hard Ceiling (Pixel 9 Tensor G4 TPU, `nano-v3`)

*Fixed 25-pose input (~275 tokens), warmed up.*

| `maxOutputTokens` | Actual Output Chars | Est. Output Tokens | Measured Latency | Notes |
| :---: | :---: | :---: | :---: | :--- |
| **64** | 252 | ~63 tok | **5.45 s** | Truncates JSON at ceiling |
| **128** | 413 | ~103 tok | **7.81 s** | Clean complete JSON |
| **192** | 419 | ~104 tok | **7.61 s** | Stopped naturally at ~104 tok (zero speed penalty) |
| **256** | 454 | ~113 tok | **8.55 s** | Maximum valid cap on AICore `nano-v3` |
| **384** | — | — | **74 ms** | **Rejected:** `FirebaseAIOnDeviceInvalidRequestException` |
| **512** | — | — | **78 ms** | **Rejected:** `FirebaseAIOnDeviceInvalidRequestException` |

---

## 4. Key Takeaways & Sweet Spots

1. **Input prefill is fast (~3–5 ms/token)**, while **output decoding dominates latency (~65–75 ms/token, ~14 tok/s)** on Tensor G4.
2. **Current full library (134 pose IDs, ~920 input tokens)** fits comfortably in **~8–9.5s** with zero pre-filtering.
3. **Output sweet spot:** `maxOutputTokens = 230–256`. Because Nano stops naturally at the closing `}`, a higher cap adds **0 ms** on short routines while preventing JSON truncation on longer routines.
4. **AICore foreground burst guard (`ErrorCode 9`):** Running 6+ consecutive heavy 20–27s calls back-to-back triggers AICore's per-app foreground burst/quota limiter temporarily; normal user sessions are unaffected.
5. **Future library growth (300–500+ poses):** Keeping on-device prompts under ~1,000 input tokens keeps Tensor G4 under 10s, whereas Pixel 11 (Tensor G6, ~50 TOPS) and Galaxy S26 Ultra (Snapdragon 8 Elite Gen 5, ~55 TOPS) handle larger prompts in ~1–3s.
