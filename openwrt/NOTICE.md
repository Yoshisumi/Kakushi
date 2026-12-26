# Kakushi for OpenWrt 0.2.2

LuCI interface, integration and supervisor by 吉住あお (Yoshisumi Ao), GPL-3.0-only.
Distributed without warranty. IPK and APK include the following:

- [OpenWrt-nikki](https://github.com/nikkinikki-org/OpenWrt-nikki/tree/2f47af550bc2562f103b4966f494e456b0e0b931),
  Joseph Mory and contributors, GPL-3.0-or-later (`Nikki.LICENSE`). LuCI 1.27.0,
  translation catalogs, rpcd, profile mixins, subscriptions, service management,
  network templates and address lists adapted by Yoshisumi Ao on 2026-12-23.
  Changes include a separate application namespace, Concord integration,
  pause/resume, validation and in-process reload.

- [Concord](https://github.com/concord-net/concord/tree/1a5fa60285bc2a864a5cd539c55a81f13b31eba0)
  `concord-desktop`, GPL-3.0-or-later. See `Concord.LICENSE`, `Concord.NOTICES.md`
  and `rust-dependencies.json`. Kakushi's OpenWrt build changes the default
  UDP session idle timeout to 300 seconds (2026-12-23).
  Manual proxy selection and cached pins follow the OpenWrt URL Test
  opt-in policy (2026-12-26).
  The optional Go Tailscale sidecar is not bundled.
- [Zashboard](https://github.com/Zephyruso/zashboard/releases/tag/v3.30.0)
  `dist-no-fonts.zip`, MIT, copyright 2024 Zephyruso. See `Zashboard.LICENSE`.
  See `panel/THIRD_PARTY_NOTICES.md` for Earth texture credits and
  `panel/SOURCES.txt` for the included Three.js, Vue and Apache ECharts notices.
- Go standard library and `gopkg.in/yaml.v3` v3.0.1. See `Go.LICENSE`, `Go.PATENTS`,
  `yaml.LICENSE` and `yaml.NOTICE`.
- [go-qrcode](https://github.com/skip2/go-qrcode/tree/da1b6568686e), MIT,
  copyright 2014 Tom Harwood. See `go-qrcode.LICENSE`.
- Mozilla CA certificates [distributed by curl](https://curl.se/docs/caextract.html),
  2026-09-25, [MPL 2.0](https://www.mozilla.org/MPL/2.0/).

Third-party names and license terms remain those of the respective projects.
The package uses the system LuCI theme and does not redistribute OpenClash.
