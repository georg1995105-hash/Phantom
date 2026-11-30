# Pinned AndroidLibXrayLite binary

Phantom retains the existing upstream AndroidLibXrayLite **v26.11.9** AAR. All unsigned build workflows verify its SHA-256 before Gradle reads it:

`cdfef146218233a31a8b52c8b1016557730d3b63fc121d4c84cacea50e669155`

- [Release and AAR](https://github.com/2dust/AndroidLibXrayLite/releases/tag/v26.11.9).
- [Release source](https://github.com/2dust/AndroidLibXrayLite/tree/b5a377087e74eaa34e86718710b04c50f4b767f5), commit `b5a377087e74eaa34e86718710b04c50f4b767f5`.
- [Pinned module graph](https://github.com/2dust/AndroidLibXrayLite/blob/b5a377087e74eaa34e86718710b04c50f4b767f5/go.mod): Xray `v1.260327.1-0.20261109052709-676eaf66f8f0`; corresponding transitive checksums are in upstream `go.sum`.
- [Upstream license](https://github.com/2dust/AndroidLibXrayLite/blob/b5a377087e74eaa34e86718710b04c50f4b767f5/LICENSE): LGPL-3.0; retain the upstream notices and corresponding source when distributing the library.

This binary is hash-pinned, not claimed to have been reproduced from source by Phantom. The upstream release recipe used a floating gomobile installation, so its source tag alone does not prove byte-identical rebuilding. Keeping these already verified native bytes preserves Xray transports and allows the delta format to copy the unchanged compressed library payloads from previous releases.

The reduced sing-box library has its own source/toolchain-pinned build recipe and per-ABI provenance in [THIRD_PARTY_LIBBOX.md](THIRD_PARTY_LIBBOX.md). Neither library is modified by the new process/IPC isolation: the Android coordinator owns TUN, and native Xray calls execute in the session-owned `:xray` process.
