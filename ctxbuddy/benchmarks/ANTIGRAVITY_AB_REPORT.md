# Antigravity Real-Time Token A/B Benchmark

- **Filter:** `ChatbotPopup` (Turn 1)
- **Measured Runs:** 3 (2 baseline, 1 ctx-compile)

| Run | Mode | LLM Calls | Tools (`read`/`sh`/`mcp`) | Uncached In | Cache Read | Total Prompt Tok | Output Tok | Time | Est. Cost |
| :--- | :--- | ---: | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `5503b449` | **ctx-compile** | 10 | 16 (13/0/3) | 40,016 | 413,904 | **453,920** | 5,525 | 57s | $0.2588 |
| `2d4ae76f` | **baseline** | 9 | 15 (10/4/0) | 84,149 | 441,946 | **526,095** | 5,689 | 78s | $0.3777 |
| `4e85f450` | **baseline** | 11 | 18 (11/6/0) | 89,419 | 575,392 | **664,811** | 6,104 | 133s | $0.4284 |

## Measured Before vs. After Impact

- **Total Prompt Tokens Saved:** 23.8% (595,453 -> 453,920)
- **Uncached Input Tokens Saved:** 53.9% (86,784 -> 40,016)
- **LLM Round-Trips Reduced:** 0.0% (10.0 -> 10.0)
- **Wall-Clock Speedup:** 1.85x (105.5s -> 57.0s)
- **API Cost Saved:** 35.8% ($0.4031 -> $0.2588)
