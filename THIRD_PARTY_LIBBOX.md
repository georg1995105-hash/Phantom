# Native libbox provenance

Phantom builds sing-box **1.14.4** from upstream commit
`c005f35300ce76427dc285481ec5695f5b179cd2` in `SagerNet/sing-box`.

**License: GNU General Public License version 3** —
https://github.com/SagerNet/sing-box/blob/c005f35300ce76427dc285481ec5695f5b179cd2/LICENSE
The corresponding source and upstream notices remain required for distribution;
this integration document does not grant a separate license to Phantom code.

The reproducible recipe is `scripts/build_libbox_minimal.sh`:

- Go 1.26.10 Linux amd64, SHA-256 `ccfe7ae822d2c2f41f4fe7c956199967a4dac22d0ee0d2b2bfdb440aab3b20c5`.
- SagerNet/gomobile commit `9f03b8f25789099c5c8abef4a02085da783ba923` (v0.1.13).
- Android NDK `28.0.13004108`, Android API 26; four ABI targets.
- Build tags: `with_quic,with_utls,badlinkname,tfogo_checklinkname0`.
- No optional gVisor, WireGuard, Naive, Clash API, USBIP, OpenVPN, OpenConnect or Tailscale. Phantom uses Xray for Android TUN and libbox for the existing TUIC/AnyTLS bridge and latency probes. QUIC, TLS, Shadowsocks AEAD TCP/UDP, SOCKS, HTTP inbound and CommandServer remain available. The internal loopback bridge uses a per-session AEAD key for both TCP and UDP.
- `-trimpath`, stripped debug data, empty Go build ID, fixed archive timestamps and sorted ZIP entries.
- Upstream licenses remain those in the pinned source. This recipe does not modify the protocol registry or upstream source code.

Both AndroidLibXrayLite and gomobile otherwise define `go.Seq` and JNI runtime exports. `scripts/isolate_libbox_aar.py` preserves the existing `sb` namespace isolation, verifies JNI exports and repairs ELF symbol hash tables. Its LIEF dependency is pinned and hash verified. The strict four-ABI and 16 KiB audits remain mandatory.

The build writes `native-provenance.json` into APK assets: source and toolchain versions, build tags, recipe digest, resulting AAR digest and individual ELF byte counts/digests. A changed recipe invalidates the native cache. An isolated official signing job receives the resulting APK; it never executes the native recipe or source code.

Traceability and deterministic archive normalization do not by themselves prove runtime compatibility or cross-host bit reproducibility. Accept a candidate only after compilation, strict packaging checks and transport/device tests of the exact signed APK. Measure file size independently from memory, CPU and battery use.
