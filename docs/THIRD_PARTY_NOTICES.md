# Third-party notices

Rustermux is distributed under GPL-3.0-only; see [LICENSE.md](../LICENSE.md).
Several components are derived from the RUSerBox repository
(`https://github.com/MilesClem/RUSerBox`, local snapshot commit
`9e8de7d1633e4f24aee2ccc2b081bb8675b88163`), which is licensed under
AGPL-3.0-only. GPLv3 §13 permits combining GPLv3 and AGPLv3 works; the combined
work remains subject to AGPLv3 §13 when distributed or offered over a network.
The AGPL-3.0 license text ships at
[`android/licenses/AGPL-3.0.txt`](../android/licenses/AGPL-3.0.txt).

## Migrated from RUSerBox (AGPL-3.0-only)

The following were copied or adapted from RUSerBox and keep their
AGPL-3.0-only terms and source references:

- `crates/terminal` — foot-derived VT parser, screen, input encoding
- `crates/fonts` — HarfRust/skrifa shaping, outlines and MSDF edge coloring
- `app/src/graphics`, `app/src/graphics/terminal` — Vulkan context, surface,
  frames, pipelines, egui bridge, glyph atlas, scene and compute
- `app/src/platform` — NativeActivity lifecycle, JNI, IME, system UI, display
- `app/src/theme.rs`, `app/src/theme` — Gruvbox/Gruvbox Material theme model
- `app/src/ui.rs` and `app/src/ui` — egui UI framework and design system
- `assets/shaders` — `msdf.comp`, `terminal.vert`, `terminal.frag`
- `crates/fonts/licenses/msdfgen-MIT.txt`, `crates/terminal/LICENSE-foot`

## Foot terminal

The VT parser and terminal state use foot 1.28.0 at commit
`ab33c9a19d626f8d0ac0bd1adfdba21946ada948` as a behavior reference.
Copyright (c) 2019 Daniel Eklöf. [MIT notice](../crates/terminal/LICENSE-foot).

## HarfRust and Fontations

HarfRust 0.16.2 carries the MIT notice for the HarfBuzz developers and
Yevhenii Reizner plus a separate Unicode data notice
([LICENSE](../android/licenses/third_party/harfrust/LICENSE),
[LICENSE-UNICODE](../android/licenses/third_party/harfrust/LICENSE-UNICODE)).
Fontations supplies `skrifa` and `read-fonts` under MIT or Apache-2.0
([LICENSE-MIT](../android/licenses/third_party/fontations/LICENSE-MIT),
[LICENSE-APACHE](../android/licenses/third_party/fontations/LICENSE-APACHE)).

The Cantarell test fixture (`crates/fonts/tests/fixtures/cantarell_vf_trimmed.ttf`)
is a Fontations subset under SIL Open Font License 1.1
([Cantarell-OFL.txt](../crates/fonts/tests/fixtures/Cantarell-OFL.txt)).

## msdfgen

The font crate uses the edge-coloring approach of msdfgen v1.13 as a design
reference. Copyright (c) 2014–2025 Viktor Chlumsky.
[MIT notice](../crates/fonts/licenses/msdfgen-MIT.txt).

## egui

egui 0.36.2 (MIT or Apache-2.0) and egui-ash-renderer 0.13.0 (MIT). The
included epaint fonts carry the Hack, Ubuntu, Noto Emoji and emoji icon notices
in [`android/licenses/notices/egui`](../android/licenses/notices/egui).

## Gruvbox themes

The Gruvbox palette values and the Gruvbox Material tables retain their
attribution: [Gruvbox-NOTICE.txt](../android/licenses/notices/Gruvbox-NOTICE.txt).

## Terminal fonts

`HackNerdFontMono-Regular.ttf` and `JetBrains-Mono.ttf` (and the Nerd Font Mono
variant if bundled) remain under their original licenses in
`android/assets/appearance/licenses/`.
