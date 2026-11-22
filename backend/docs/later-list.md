# Later list

Improvements that are wanted but not scheduled. Security items live in
`security-backlog.md`; schema changes in `migration-backlog.md`.

## Runner

1. **Per-platform runner builds (Build 2B-0c).** The shaded runner jar bundles
   `ai.relatedb:relate` with its native library for all five platforms (darwin-arm64,
   darwin-x64, linux-arm64, linux-x64, win32-x64): about 50 MB compressed, about 120 MB of
   natives uncompressed. Build one jar per platform from Relate's classifier jars
   (`osx-aarch_64`, `osx-x86_64`, `linux-aarch_64`, `linux-x86_64`, `windows-x86_64`) and
   ship only the matching one. `RelateNative.PINS` then only needs that platform's hash, and
   a jar on the wrong platform must fail with a clear message.
