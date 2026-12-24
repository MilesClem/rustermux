# Graphics contract

This document records the rendering constraints Rustermux inherited from
RUSerBox (AGPL-3.0-only, source commit `9e8de7d1633e4f24aee2ccc2b081bb8675b88163`)
and the verification level of each part. Status words follow the verification
levels: Implemented / Compiled / Linked / Packaged / Host-tested / Device-tested.

## Context

- One Vulkan instance, device, queue set and `gpu-allocator` instance are shared
  by egui, the terminal renderer and the glyph compute pipeline.
- The loader requests Vulkan 1.3 when offered (otherwise its own 1.1+ version).
- Adapter checks run before use: device API ≥ 1.1, `VK_KHR_swapchain`, a
  graphics+compute or presenting queue family, FIFO, RGBA8/BGRA8 with the
  nonlinear sRGB color space, and the surface usage bits. A failing adapter is
  reported by name with its first missing requirement. There is no OpenGL ES
  fallback.
- Dynamic rendering is used when the device exposes Vulkan 1.3 with
  `dynamicRendering`; Vulkan 1.1/1.2 devices take a single-pass render pass with
  one framebuffer per swapchain image.
- `IDENTITY` pre-transform; the compositor rotates. Only transform-caused
  `SUBOPTIMAL` is accepted.

## Frame order

1. Acquire (fenced) — polled before recording so every acquired image retires
   independently.
2. Upload texture changes on the maintenance worker.
3. Glyph compute outside rendering.
4. Legacy barriers: transfer → shader read, compute → fragment, previous-frame
   reads before a tile overwrite.
5. Begin rendering (dynamic rendering or render pass).
6. Draw the terminal.
7. Draw egui.
8. End rendering.
9. Transition to present.
10. Submit and present.

Two frames in flight, FIFO, binary semaphores, fences, no synchronization2 and
no per-frame `vkQueueWaitIdle`.

## Present completion

`VK_EXT_swapchain_maintenance1` (or KHR alias) is optional. With it each frame
slot waits on a present fence. Without it a swapchain image's present-wait
semaphore is signalled again only after that image is reacquired, and retiring
a swapchain after unfenced presents waits once for the present queue. Both
paths must stay covered by the host validation test.

## Glyphs and atlas

- Fixed unhinted 32 ppem field generation scale, 4 pages of 1024×1024 RGBA8
  (1024 tiles, 16 MiB texels), at most 12 glyph updates per submission and a
  64 MiB CPU font data budget.
- Theme switches reuse resident tiles; over-budget scenes omit glyphs instead of
  regenerating tiles.
- Shaders compile at build time with `glslc --target-env=vulkan1.1
  --target-spv=spv1.3` and are checked with `spirv-val`.

## Lifecycle

- Activity, surface, swapchain, device and session lifetimes are separate;
  rotation or background never closes a terminal session.
- Creation, swapchain rebuilds and destruction run on the maintenance worker
  with exclusive renderer ownership, one outstanding job and a window
  generation guard.
- Rendering is event-driven and pauses while the Activity is not visible.

## Verification levels

| Area | Level | Evidence |
| --- | --- | --- |
| Rust VT core, font shaping, MSDF edge coloring | host-tested | `cargo test -p rustermux-terminal -p rustermux-fonts` |
| Theme model, ANSI mapping | host-tested | `cargo test -p rustermux` (7 tests, plus 6 more with `--features sdf-validation`) |
| Shader build + `spirv-val` | compiled | `app/build.rs` compiles `android/shaders` to SPIR-V 1.3 with `glslc` and validates each module; the same path runs for Android and for `--features sdf-validation` on Linux |
| Graphics context/surface/frame/pipeline/gui/terminal | compiled and packaged | `scripts/build-apk.sh debug` links all modules into `librustermux.so`; the host `sdf-validation` presentation tests are `#[ignore]` and need X11, lavapipe and Khronos validation |
| Device validation (Vulkan 1.1 and 1.3) | not run yet | requires an Android 14+ device; no `android_main` entry yet (Phase 3) |
