# Rustermux × RUSerBox 迁移任务书

> 版本：v2（Material You × Gruvbox 前端方案）
> 目标仓库：`/data/data/in.opensec.pibolt/files/home/projects/rustermux`
> 来源仓库：`/data/data/in.opensec.pibolt/files/home/projects/RUSerBox`
> 用途：作为执行 Agent 的完整任务书与验收依据。

---

## 1. 任务目标

将 RUSerBox 中已经验证过的以下能力迁移并整合进 Rustermux：

1. **图形渲染栈**：Vulkan 1.1+ / ash / gpu-allocator / egui + egui-ash-renderer，1.3 Dynamic Rendering + 1.1/1.2 render-pass fallback，双帧在飞、FIFO、旧式屏障与提交、swapchain 生命周期与同步验证经验。
2. **字形与终端渲染**：HarfRust + skrifa/Fontations 轮廓、CPU 边着色、`msdf.comp` 计算距离场、4 页 1024² RGBA8 图集、每提交最多 12 个新字形、终端四边形直绘。
3. **终端核心**：`crates/terminal` 的 VT 解析、网格、回滚、重排、选择、搜索、输入编码，以及 `crates/fonts` 的整形/轮廓/MSDF 边着色。
4. **Android/UI 平台层**：NativeActivity + `android-activity` 事件循环、窗口/显示线程、JNI 边界、IME `InputConnection` 桥、系统栏与安全区、无障碍、SAF/Keystore/前台服务/应用锁的适配模式。
5. **构建与验证体系**：cargo-apk2 单管线、构建期 GLSL→SPIR-V 1.3 编译与 `spirv-val`、lavapipe/Khronos 同步验证、解析距离 oracle、APK 校验与设备验收方法。
6. **新的前端设计系统**：采用 **Material Design You / Material 3 设计语言**，配色统一使用 **Gruvbox / Gruvbox Material**，形成 Rustermux 的终端优先移动端 UI 规范。

### 1.1 非目标（不在本任务范围）

- 不迁移 RUSerBox 的远程业务：`crates/ssh`、`crates/storage`、`crates/sbm_parser`、`crates/protocol`、`monitor/`、Zellij、SFTP、远程服务器管理、远程备份、端口转发、Monitor。
- 不迁移 RUSerBox 的加密仓库/密钥体系，Rustermux 沿用 `config-core` / 现有持久化。
- 不把 Rustermux 改造成远程客户端；Rustermux 的目标是**本地 Android 终端 + Termux 兼容 APT 用户态**。
- 不在本阶段重写本地 PTY、bootstrap、Termux API 服务；这些先由现有 Java/C 后端承担，Rust 通过桥接接入。
- 不引入 Gradle/AGP、Flutter/Dart、Kotlin 业务逻辑、OpenGL ES 渲染或回退。

---

## 2. 关键前提与约束

### 2.1 架构前提

- RUSerBox 是 **remote-first**：明确排除本地 PTY 与本地终端，终端数据来自 SSH 字节流。
- Rustermux 是 **local-first**：本地 Termux 会话由 `TermuxService`、`PtyProcess`、`NativeProcess`、`TerminalSession` 等 Java 组件与 C/JNI 管理。
- 因此迁移顺序必须是：**先移植图形/字体/终端核心与 UI 壳，通过 JNI 桥接现有 Java 会话后端；在功能对等后，再逐步用 Rust VT 核心替换 Java 终端状态机**。不得一开始删除 Java `TerminalEmulator`。

### 2.2 许可与合规

- RUSerBox 代码：`AGPL-3.0-only`。
- Rustermux：整体 `GPL-3.0-only`（Termux 部分）；`android/java/.../terminal` 与 `process` 部分含 Apache-2.0 来源代码；`termux-shared` 另有例外说明。
- GPLv3 §13 允许与 AGPLv3 组合，但 AGPLv3 §13 的网络交互条款适用于组合工作。所有移植文件必须保留原版权头、作者与许可声明；在 `LICENSE.md`、`THIRD_PARTY_NOTICES` 或等价文件中记录来源仓库、文件路径与许可。字体与 `msdfgen-MIT.txt` 授权文件一并保留。分发前需完成合规复核。

### 2.3 构建与技术约束

- 保留 Rustermux 的 cargo-apk2 单构建管线：`scripts/build-apk.sh`、`android/toolchain.toml`、`scripts/verify_apk.py`。
- Rustermux 当前工具链：Rust 1.100.1、cargo-apk2 1.5.0、JDK 25、compileSdk 37 / platform android-37.2、build-tools 37.0.0、NDK 30.0.16248370、minSdk 34、native API 34、ABI `arm64-v8a`、manifest targetSdk 28（保持用户态兼容）。
- RUSerBox 使用 Rust 1.98.1、NDK r28、minSdk 33；移植依赖时以 Rustermux 工具链为准，不降低其工具链。
- 需要对齐/验证的依赖：`ash 0.38`、`gpu-allocator 0.28`、`egui 0.36.2`、`egui-ash-renderer 0.13.0`、`android-activity 0.6.1`、`harfrust 0.16.2`、`skrifa 0.50.0`。Rustermux 当前 `jni 0.21.1`，RUSerBox 使用 `jni 0.22.4`；移植 `platform` 模块时必须统一版本或按其 API 改写，禁止在同一工程混用冲突的 JNI 宏/签名体系。
- 着色器必须编译到 Vulkan 1.1 可用的 SPIR-V 1.3。

### 2.4 硬性图形规则

1. 一个 Vulkan instance/device/queue set/allocator，由 egui、终端与字形计算共享。
2. Vulkan 1.3 且支持 `dynamicRendering` 时使用 Dynamic Rendering；1.1/1.2 使用单 pass render-pass + 每 swapchain image 一个 framebuffer 的回退。
3. 帧顺序固定：acquire（fenced）→ upload → glyph compute（渲染外）→ legacy barriers → begin rendering → draw terminal → draw egui → end rendering → transition to present → submit/present。
4. 双帧在飞；FIFO；每 swapchain image 独立 present-wait semaphore；不得每帧 `vkQueueWaitIdle`。
5. 仅在驱动提供 `swapchain_maintenance1`（EXT/KHR）时使用 present fence；否则按图像重新获取后复用 semaphore，并在 swapchain 退休时等待 present queue 一次。
6. 保留 `IDENTITY` pre-transform；旋转由 compositor 完成；仅因 pre-transform 导致的 `SUBOPTIMAL` 可接受。
7. 不支持设备给出**第一个缺失要求**的诊断，不回退到 OpenGL ES。
8. Khronos 同步验证发现的问题必须修复，不得抑制。

---

## 3. 可迁移组件清单

### 3.1 A 类：可直接复制/轻改造

| 组件 | RUSerBox 来源 | Rustermux 落点 | 改造说明 |
|---|---|---|---|
| 字形 CPU 引擎 | `crates/fonts` | `crates/fonts` | 改 crate 名与注释；保留 `harfrust =0.16.2`、`skrifa =0.50.0`、`msdfgen-MIT.txt` |
| 终端核心 | `crates/terminal` | `crates/terminal` | 脱远程化：`SSH_TERM` 与远程流注释改为本地终端语义；补 Termux terminfo/TERM、OSC 52、键位差异；保持 `#![forbid(unsafe_code)]` |
| 着色器 | `assets/shaders/{msdf.comp,terminal.vert,terminal.frag}` | `app/assets/shaders/` 或 `android/shaders/` | 保持 Vulkan 1.1 / SPIR-V 1.3 目标 |
| 着色器构建 | `app/build.rs` | `app/build.rs` | 移植 `glslc --target-env=vulkan1.1 --target-spv=spv1.3` + `spirv-val`；环境变量改为 `RUSTERMUX_GLSLC` / `RUSTERMUX_SPIRV_VAL` |
| 字体资源 | `assets/fonts/*` | `android/assets/appearance/fonts/` | Rustermux 已有 `HackNerdFontMono-Regular.ttf` 与 `JetBrains-Mono.ttf`；核对字符覆盖，必要时补充 `JetBrainsMonoNLNerdFontMono-Regular.ttf` 并保留许可 |
| 主题基础 | `app/src/theme.rs`, `theme/palettes.rs` | `app/src/theme.rs` 及子模块 | 保留 `Theme/Mode/Family/Contrast/Accent/Surfaces/Tonal/Palette/StatusColors/ChartColors/ansi` 结构，映射 Rustermux 现有 8 套 Gruvbox `.properties` 调色板 |
| 解析距离 oracle | `app/src/graphics/terminal/oracle.rs` | `app/src/graphics/terminal/oracle.rs` | 与 `sdf-validation` feature 一起移植 |

### 3.2 B 类：解耦后迁移

| 组件 | RUSerBox 来源 | 耦合点 | 迁移要求 |
|---|---|---|---|
| 图形上下文 | `app/src/graphics/context.rs` | 低 | 复制；保留设备/扩展/队列/呈现模式/格式检查与诊断 |
| Surface/Swapchain | `app/src/graphics/surface.rs` | NativeWindow | 复制；适配 Rustermux 的 NativeActivity 与 manifest |
| 帧与同步 | `app/src/graphics/frame.rs` | `gui`、`terminal` | 复制；保留双帧、acquire fence、提交栅栏、present fence 回退 |
| 管线 | `app/src/graphics/pipeline.rs` | 图集/egui | 复制；保留 compute 与 paint（dynamic rendering 与 render-pass 双路径） |
| egui 渲染桥 | `app/src/graphics/gui.rs` | egui/egui-ash-renderer/gpu-allocator | 复制；保留纹理预算（≤16 张、单边 ≤2048）、CPU 镜像完整替换、维护线程等待纹理使用者 |
| 终端渲染器 | `app/src/graphics/terminal.rs`, `graphics/terminal/{atlas,gpu,scene,text}.rs` | `services::terminal::{Snapshot, font}`、`theme`、`ruserbox-terminal` | 抽出 Rustermux 侧的类型：`TerminalSnapshot`、`FontProfile`、`Palette`、`Rect`；保持图集/场景/GPU 逻辑不变；不得引入 SSH 服务 |
| 显示呈现线程 | `app/src/platform/display.rs` | AndroidApp、WindowState、AppUi | 复制；保留单一未完成 job + window generation++ 防过期提交；重建 swapchain 在维护线程 |
| 窗口状态 | `app/src/platform/window.rs` | 无 | 直接复制并保留测试 |
| NativeActivity 入口 | `app/src/lib.rs::android_main` | RUSerBox UI/services | 按 Rustermux 重写入口，但复用事件循环、InputAvailable、焦点/生命周期模式 |
| JNI 边界 | `app/src/platform/jni_activity.rs` | jni 0.22 | 改写为 Rustermux 的 JNI 版本与调用约定；统一收口 JavaVM 调用 |
| IME 桥 | `app/src/platform/ime.rs` + `NativeInput.java` | AndroidApp、JNI | 移植 UTF-16↔Unicode 标量转换与 `InputConnection` 编辑器；保留 `char_index` 边界测试 |
| 系统栏/安全区 | `app/src/platform/system_ui.rs` + `NativeSystemUi.java` | NativeActivity window | 移植 edge-to-edge、cutout、IME inset、系统栏图标明暗与 Back 优先级 |
| 无障碍桥 | `app/src/platform/accessibility.rs` + `NativeAccessibility.java` | egui 控件树 | 可选但推荐；只暴露显式标注的导航控件，终端内容不进入节点树 |
| 应用锁/前台/SAF/Keystore | `platform/{app_lock,foreground,saf,keystore}.rs` 及 Java | 平台 API | 按需迁移；Rustermux 已有 TermuxService、SAF/API，优先复用现有实现 |
| 指针/键盘适配 | `app/src/ui/pointer.rs`, `ui/keyboard.rs` | egui + TerminalInput | 移植到 Rustermux 输入层；补 Termux 音量键、修饰键、软键盘组合键 |
| UI 框架 | `app/src/ui.rs` 的 `AppUi`/`Paint`/`GuiTextures` 模式 | RUSerBox 业务页 | 只迁移框架与状态/重绘调度；页面按第 4 节重新设计，不带 Machines/Backup/Files/Monitor/远程 Zellij |

### 3.3 C 类：只迁移模式与经验

| 经验 | 来源 | 落地方式 |
|---|---|---|
| 单上下文共享 egui/终端/字形计算 | `SPECIFICATION.md` §4、`GRAPHICS.md` | 写入 Rustermux `docs/GRAPHICS.md` 并作为 review 硬条件 |
| 每帧固定顺序与 barriers | `GRAPHICS.md` | 渲染器实现与测试必须体现 |
| present fence 可选/回退路径 | `GRAPHICS.md` | 保留同一 host 验证用例 |
| surface/device/session 生命周期分离 | `SPECIFICATION.md` §4.7 | 旋转/后台重建不得关闭 Termux 会话 |
| 图集预算与主题复用 | `GRAPHICS.md` | 4×1024²、1024 tiles、≤12 glyph/提交、固定无 hint 尺度使主题变更复用 tile |
| 构建期 shader 校验 + 运行期同步验证 | `app/build.rs`, `validation.rs` | CI host 测试；设备验收单列 |
| APK 校验项 | `scripts/verify-native-apk.py` | 适配进 `scripts/verify_apk.py`：manifest、DEX/JNI 导出、单个 arm64 `.so` 且 stored/page-aligned、16 KiB ELF LOAD 对齐、签名、Vulkan 1.1 `uses-feature` |
| UI 只产 `Paint` 快照 | `AppUi::paint` | UI 层不持有 Vulkan 对象；图形层不访问 Java |
| 平台 API JNI 收口 | `jni_activity.rs` | Rustermux 同样只保留一个 JNI 边界模块 |
| “发现即修复，不抑制验证错误” | `TESTING.md` | code review 与 CI 规则 |

### 3.4 D 类：禁止迁移/必须自研

- 禁止迁移：`crates/ssh`、`crates/storage`、`crates/sbm_parser`、`crates/protocol`、`monitor/`、应用层远程业务（连接解析、SFTP、Zellij、Monitor、远程备份、服务器管理、端口转发、Keystore 加密仓库）。
- Rustermux 自研/保留：
  - 本地 PTY、子进程、Termux 会话服务（现有 Java/C）；
  - bootstrap 解压与包前缀迁移；
  - Sixel/位图/图形协议（现有 `TerminalSixel`、`TerminalBitmap`、`TerminalGraphicsBudget`）；
  - 彩色字形渲染（RUSerBox 明确未实现）；
  - OSC 52 剪贴板、Termux API、通知、widget、file provider；
  - 本地键盘编码与 Termux extra keys。

---

## 4. 前端设计系统：Material Design You × Gruvbox

### 4.1 设计定位

- 采用 **Material 3（Material You）设计语言**：tonal color roles、tonal elevation、大圆角 shape scale、清晰层级、状态层与 Material 组件规范。
- 配色唯一来源为 **Gruvbox / Gruvbox Material**，不启用 Android Monet 壁纸动态取色作为默认行为（保留未来可选接口，但默认必须得到可识别的 Gruvbox 外观）。
- 终端优先：UI chrome（顶部栏、会话切换、设置）围绕终端画布设计，不遮挡、不永久挤压终端行数；遵循 Android edge-to-edge 与安全区/输入法 inset。
- 风格参照 RUSerBox 已实现的 Material You 化：`Tonal` surface ramp、`CornerRadius` 12/16、`extreme_bg/faint_bg/text_edit_bg` tonal 映射。Rustermux 扩展为完整 M3 token 系统。

### 4.2 颜色系统（M3 Color Roles）

#### 调色板来源

- 支持 Rustermux 现有调色板：
  - `gruvbox-dark` / `gruvbox-light`
  - `gruvbox-material-{dark,light}-{hard,medium,soft}`
- 默认：跟随系统亮暗（`Mode::System`），`Family::Material`（Gruvbox Material），`Contrast::Medium`，`Accent::Blue`。
- 主题模型沿用并扩展 RUSerBox：

```rust
pub enum Mode { System, Light, Dark }
pub enum Family { Gruvbox, Material }      // Material = Gruvbox Material
pub enum Contrast { Hard, Medium, Soft }
pub enum Accent { Green, Blue }

pub struct Theme { mode, family, contrast, accent }
```

- `Mode::resolve(system_brightness)`：`System` 跟随 `UiModeNight`，未知时按 Dark。
- 设置持久化到 Rustermux `config-core`，不得仅存内存。

#### Gruvbox 基础 anchors（暗/亮）

- Gruvbox Dark（medium）：bg `#282828`、fg `#ebdbb2`、panel `#3c3836`、elevated `#46403e`、border `#bab1a7`、muted `#d5c4a1`、accent green `#dcdd92` / blue `#cddbd6`、on-accent `#141617`、selection `#454528` / `#3a413e`。
- Gruvbox Light（medium）：bg `#fbf1c7`、fg `#3c3836`、panel `#ebdbb2`、elevated `#e0d0aa`、border `#5d544a`、muted `#504945`、accent green `#504d09` / blue `#06515f`、on-accent `#fbf1c7`、selection `#e5dca8` / `#d2d9ba`。
- Material 对比度变体（Hard/Soft）使用 `theme/palettes.rs` 中 Gruvbox Material 表的对应 anchors；不得随意新增未经验证的色值。

#### 基础面（Surfaces）

`Surfaces { canvas, panel, elevated, border, foreground, muted, accent, on_accent, selection }`

- `canvas`：终端背景与根画布。
- `panel`：卡片/面板。
- `elevated`：浮层/对话框/弹出菜单基础。
- `border`：outline。
- `foreground`：主文本与图标。
- `muted`：次要文本（on-surface-variant）。
- `accent` / `on_accent`：primary 与 on-primary。
- `selection`：终端选区与选中容器。

#### M3 Tonal Surface Ramp（由 `Surfaces` 派生）

沿用 RUSerBox `Tonal::derive` 规则：暗色随 elevation 提亮，亮色随 elevation 压暗。

- `surface_dim`：暗色 `blend(canvas, black, 0.28)`；亮色 `blend(canvas, black, 0.07)`。
- `surface_bright`：暗色 `blend(canvas, white, 0.10)`；亮色 `blend(canvas, white, 0.55)`。
- `surface_container_lowest`：`blend(canvas, black, 0.12)`（暗）/ `blend(canvas, white, 0.20)`（亮）作为实现细化值；若实现后对比度不足，按 M3 luminance 目标调整并记录测试。
- `surface_container_low`：`blend(canvas, panel, 0.5)`。
- `surface_container`：`panel`。
- `surface_container_high`：`blend(elevated, canvas, 0.4)`。
- `surface_container_highest`：暗色 `blend(elevated, white, 0.06)`；亮色 `blend(elevated, white, 0.04)`。
- `outline_variant`：`blend(border, canvas, 0.55)`。
- `on_selection`：`foreground`。
- `scrim`：`[0,0,0]`（配透明度）。
- `inverse_surface` / `inverse_on_surface`：用 `foreground` / `canvas` 互换语义，仅用于 Snackbar 等反色容器。
- `surface_tint`：`accent`（低不透明度用于状态层）。

#### M3 角色映射

| M3 Role | 来源 |
|---|---|
| `primary` | `accent` |
| `on_primary` | `on_accent` |
| `primary_container` | `selection`（或 accent 的 tonal container，需保证 on-primary-container 对比度） |
| `on_primary_container` | `foreground` |
| `secondary` / `secondary_container` | Gruvbox `aqua` anchor 与 tonal 派生 |
| `tertiary` / `tertiary_container` | Gruvbox `purple` anchor 与 tonal 派生 |
| `error` / `on_error` / `error_container` | Gruvbox `red` anchor 与容器派生 |
| `surface` | `canvas` |
| `on_surface` | `foreground` |
| `on_surface_variant` | `muted` |
| `outline` | `border` |
| `outline_variant` | `tonal.outline_variant` |
| `selection` / `on_selection` | 终端选区与列表选中态 |

状态层（state layer）按 M3 规范：hover/focus/pressed/dragged 使用 primary 或 on-surface 叠加 8%/10%/12%/16% 不透明度；禁用态使用 on-surface 38% 或容器 12%。

#### 终端 ANSI 映射

- `ansi[0..16]` 由 `Palette::resolve` 生成；默认背景 `canvas`，前景 `foreground`；光标与选区使用 `accent` / `selection`。
- 支持 256 色与 Default/RGB 颜色转换，沿用 `Palette::terminal_colors`。
- 主题切换必须复用已驻留字形 tile（固定无 hint 生成尺度）。
- 终端区域不接受 M3 tonal surface 混合，以免破坏 Gruvbox ANSI 精确度；仅 chrome 使用 tonal 容器。

### 4.3 字体与字形

- UI 字体：使用系统默认无衬线字体（NDK font discovery / 系统字体），按 M3 type scale 定义字号与行高；中英文回退由系统处理。
- 终端字体：沿用终端设置，内置 JetBrains Mono NL Nerd Font Mono 或 Hack Nerd Font Mono，逻辑字号 10–32pt；DPI 决定实际 ppem 与行列数。
- M3 Type Scale（逻辑 sp，最终受 density 缩放）：
  - Display Large 57 / Display Medium 45 / Display Small 36
  - Headline Large 32 / Medium 28 / Small 24
  - Title Large 22 / Medium 16 / Small 14
  - Body Large 16 / Medium 14 / Small 12
  - Label Large 14 / Medium 12 / Small 11
- UI 文本必须支持截断/换行与触摸目标；控件最小触摸高度 48dp（egui 逻辑点换算后 ≥48）。
- 彩色字形（COLR/CPAL/emoji）不在本阶段范围，按 RUSerBox 规则渲染为单色字段或由系统回退，不得引入未实现的承诺。

### 4.4 形状（Shape Scale）

| Token | 圆角 | 使用 |
|---|---|---|
| `none` | 0 | 全宽分割/终端画布 |
| `extra_small` | 4 | 徽章、密集 chip |
| `small` | 8 | 文本输入、列表项、次级按钮 |
| `medium` | 12 | 卡片、按钮、菜单、列表容器、终端工具条 |
| `large` | 16 | 对话框、底部 sheet、app bar 悬浮层 |
| `extra_large` | 28 | 大容器/底部大 sheet |
| `full` | 999/圆形 | FAB、图标按钮、开关轨道、chip |

- 终端画布本身保持直角或 `none`；只有在浮层/手机边缘裁切时使用外层容器圆角。
- RUSerBox 现有 12/16 半径可作为实现基准；新增 compact/tablet 断点规则。

### 4.5 高度（Elevation）与表面

- 采用 M3 **tonal elevation**，优先使用 surface-container 层级而非重阴影；必要时允许非常轻的阴影（≤4dp）用于浮层。
- 层级约定：
  - 根背景：`surface` / `surface_dim`
  - 主面板/卡片：`surface_container_low` / `surface_container`
  - 顶部栏：`surface_container` 或 `surface`
  - 底部导航：`surface_container`
  - 菜单/对话框/底部 sheet：`surface_container_high` / `surface_container_highest`
  - 文本输入：`surface_container_low`，聚焦时 outline 使用 `primary`
- 分割线使用 `outline_variant`，降低视觉噪声。

### 4.6 动效与交互

- M3 动效 token：
  - Emphasized：duration 500ms，easing `(0.2, 0.0, 0, 1.0)`
  - Standard：duration 300ms，easing `(0.2, 0.0, 0, 1.0)`
  - Decelerate：250ms；Accelerate：200ms
- 终端渲染与输入路径不得因装饰动效阻塞；重绘调度保持事件驱动 + 合并通知。
- 触摸反馈：Ripple/状态层等效实现使用 egui 状态/帧动画；遵循 48dp 触摸目标与 8dp 间距网格（4dp 基准）。

### 4.7 组件规范（egui 落地）

| M3 组件 | Rustermux 使用场景 | 实现要点 |
|---|---|---|
| Top App Bar | 会话标题、溢出菜单、新建/关闭 | `surface_container`，高度 64dp（compact 为 56–64dp）；滚动/键盘打开时按需收缩；避免遮挡终端首行 |
| Navigation Bar | 手机：Sessions / Terminal / Settings | `surface_container`，选中 indicator 使用 `primary_container`，图标+Label Medium |
| Navigation Rail | 平板/横屏可选 | 80dp rail；保持同一 token；不引入桌面客户端 |
| Tabs | 多会话标签/设置分组 | primary indicator + 选中态；支持滚动与溢出菜单 |
| Filled / Tonal / Outlined / Text Button | 主要/次要/危险/低优先操作 | 圆角 `full`（按钮）；最小高度 40–48dp；禁用态 38% |
| FAB | 新建终端会话 | `primary_container` 或 `primary` + `on_primary`，圆角 `extra_large` 或 full |
| Chip / Filter Chip | 终端 extra keys、快捷动作、过滤 | `small`/`full`，选中使用 `secondary_container` |
| Card / List Item | 会话列表、设置项 | `surface_container_low` + `medium` 圆角；列表项高度 ≥56dp，支持 leading/trailing |
| Dialog | 重命名会话、删除确认、权限说明 | `surface_container_high` + `extra_large`/`large` 圆角；最大宽度按窗口 clamp |
| Bottom Sheet | 会话切换、键盘设置、附加键 | `surface_container_low` + 顶部 `large`/`extra_large` 圆角；处理 IME inset |
| Snackbar | 错误/提示（如会话退出） | `inverse_surface` + `inverse_on_surface`，单行/双行，自动消失与手动关闭 |
| Text Field | 主机/会话名、设置输入 | `surface_container_low` 填充；`outline`/`primary` 聚焦；标签/错误/帮助文本齐全 |
| Switch / Slider / Segmented Button | 主题、字号、对比度、模式 | Switch 使用 `primary`；Slider 活跃轨道 `primary`；分段按钮容器 `surface_container_highest` |
| Icon Button | 顶部栏/终端工具条 | 圆角 full，40–48dp 触摸区，content description 必填 |
| Menu / Dropdown | 会话操作、溢出菜单 | `surface_container` 圆角 `small/medium`，与触摸位置对齐 |
| Divider | 列表分组 | 1dp `outline_variant` |

### 4.8 终端优先页面结构（UI Shell）

- **Terminal 页面（默认）**：
  - 全屏终端画布（edge-to-edge，底部避让 IME/手势条）。
  - 顶部 M3 Top App Bar：当前会话标题/终端标题（来自 `TerminalEvent::Title`），返回/会话切换、溢出菜单（新建、重命名、设置、关闭）。
  - 键盘上方 extra keys 行（Ctrl/Alt/Esc/Tab/方向键等）使用 M3 chip/icon button 风格，可横向滚动。
  - 终端复制/粘贴通过 Android 剪贴板桥；选择态使用 Gruvbox selection 色。
  - 终端未就绪/错误状态使用 Snackbar 或内联占位，不用大面积卡片覆盖终端。
- **Sessions 页面**：
  - 卡片/列表展示会话（编号、名称、标题、状态、环境 Userland/Android、权限 APPLICATION/ROOT 只读标记、active）。
  - FAB 新建会话；列表项 trailing 菜单提供重命名/终止/删除。
  - 底部 sheet 或 dialog 进行危险操作确认；会话状态来自现有 `SessionRegistry`/`TermuxService`。
- **Settings 页面**：
  - 外观：Theme Mode（System/Light/Dark）、Family（Gruvbox / Gruvbox Material）、Contrast（Hard/Medium/Soft）、Accent（Green/Blue），实时预览并持久化。
  - 终端：字体（JetBrains Mono / Hack Nerd Font）、字号 10–32、光标样式、extra keys 开关。
  - 行为：保持屏幕常亮、通知、前台服务等按现有 Termux 配置映射。
  - 每个分组使用 List Item + divider，不堆叠高密度表单。
- **对话框/错误**：权限被拒、Bootstrap 未就绪、会话启动失败等给出明确文案与操作按钮；不静默失败。
- **无障碍**：UI 控件提供固定标签；终端文本不进入大量节点；键盘/读屏焦点顺序稳定；触摸目标 ≥48dp。

### 4.9 响应式与系统集成

- 手机竖屏：Navigation Bar + 底部 sheet；横屏/大屏：可切换 Navigation Rail 或紧凑 rail，最大内容宽度限制。
- 处理系统 bar/cutout/IME inset；edge-to-edge 下背景使用 `canvas`，系统栏图标明暗随 `Palette.brightness`。
- Back 键优先级：IME 可见时先交给 IME；否则返回上一页面；在 Terminal 页保持会话语义（例如打开会话列表，而不是直接退出）。
- 旋转/配置变化：不关闭会话、不重建 TermuxService；渲染资源通过 `Presentation` 维护线程重建。
- 不引入 RUSerBox 的 `FLAG_SECURE`/应用锁默认行为；如需应用锁作为独立功能后续添加。

### 4.10 主题验证（必须有测试）

- 所有亮/暗、Family、Contrast、Accent 组合生成完整 `Palette`，不得 panic 或缺 token。
- 关键文本/背景对比度检查：正文 ≥4.5:1；大文本 ≥3:1；UI 边框与相邻表面 ≥3:1（特殊装饰除外）。
- 终端 ANSI 16 色与 256 色转换测试。
- 主题切换不会重新生成/丢弃已驻留字形 tile；图集预算不超限。
- 持久化测试：设置写入 `config-core`，重启后恢复；非法值回退默认。

---

## 5. 目标架构与目录

```
rustermux/
  app/src/
    lib.rs                  # NativeActivity android_main + 事件循环 + 生命周期
    platform/               # window/display/jni_activity/ime/system_ui/saf/foreground/keystore
    graphics/               # context/surface/frame/pipeline/gui/validation
    graphics/terminal/      # atlas/gpu/scene/text/oracle
    ui.rs                   # AppUi / Paint / 刷新与重绘调度
    ui/                     # terminal/session/settings/pointer/keyboard/theme 接入
    theme.rs + theme/palettes.rs  # Gruvbox + M3 tonal tokens
    services/               # Rustermux 会话桥：JNI ↔ TermuxService/TerminalSession
  crates/
    terminal/               # VT 解析、screen、input（来自 RUSerBox，脱远程化）
    fonts/                  # HarfRust/skrifa 轮廓与 MSDF 边着色
    config-core/            # 保留并扩展外观设置持久化
    ipc-core/               # 保留现有 AM 传输
  android/
    java/                   # 保留 TermuxService/PTY；新增 NativeClientActivity/NativeInput 等最小壳
    assets/appearance/      # 现有 Gruvbox palettes、字体
    assets/shaders/ 或 app/build.rs 内嵌  # GLSL → SPIR-V
  scripts/
    build-apk.sh            # 保持 cargo-apk2 单管线
    verify_apk.py           # 增补 APK 校验项
docs/
  MIGRATION_FROM_RUSERBOX.md # 本任务书
  GRAPHICS.md               # 迁移后图形约束与验收
```

**边界纪律**：

- `crates/terminal`、`crates/fonts` 不得依赖 ash/egui/Android/redb/russh。
- `graphics` 只消费 `Paint`/`TerminalView` 快照与 `Palette`，不直接调用 Java/服务。
- `ui` 只发操作与呈现状态，不持有 Vulkan 对象；通过 `services`/平台适配层访问会话。
- 所有 JNI 调用集中在 `platform/jni_activity.rs` 与平台模块，避免散落。

---

## 6. 分阶段执行计划

### Phase 0：基线与合规准备

- 输出并提交本任务书、文件清单、来源 commit、许可说明。
- 锁定依赖版本与工具链；确认 `jni` 统一方案。
- 运行 `scripts/build-apk.sh check` 作为基线。

**门禁**：基线构建通过；`docs/MIGRATION_FROM_RUSERBOX.md` 存在；无未记录的许可/依赖冲突。

### Phase 1：纯 Rust 核心移植

- 复制 `crates/terminal`、`crates/fonts`、`assets/shaders`、授权文件；改 crate 名与注释。
- 脱远程化 `terminal`：本地流语义、Termux terminfo/TERM、OSC 52 缺口清单、输入编码。
- Host 测试：parser/screen/input/font/msdf/oracle 等 RUSerBox 原有测试全部通过。
- `cargo fmt`、`clippy` 无警告；portable crate 不引入 ash/egui/Android/ssh/storage。

**门禁**：`cargo test` 通过；`cargo clippy -- -D warnings` 通过；依赖树检查通过。

### Phase 2：图形渲染模块解耦与移植

- 复制 `app/src/graphics/*`；替换 `Snapshot`、`FontProfile`、`Palette`、`ruserbox-terminal` 为 Rustermux 本地类型。
- 移植 `build.rs` 着色器编译；添加 `sdf-validation` host 测试（lavapipe + Khronos validation + oracle）。
- 实现最小渲染路径：清屏 → egui 空帧 → present；再接入终端四边形/图集/计算。
- 保持 Vulkan 1.1 回退与 1.3 Dynamic Rendering 双路径；无 per-frame idle。

**门禁**：host `sdf-validation` 通过；egui 空帧 + 终端空场景可在 lavapipe 上呈现；无设备验证要求（设备验证放到 Phase 5 但需记录待办）。

### Phase 3：Android 前端壳、平台 API 与 Material You × Gruvbox 设计系统

- Manifest 增加 NativeActivity（如 `dev.milesarch.rustermux.NativeClientActivity`），保留现有 TermuxService、SAF provider、API receiver。
- 移植最小 Java 壳：`NativeClientActivity`、`NativeInput`，按需 `NativeSystemUi`；`onCreate` 先 `System.loadLibrary("rustermux")`。
- 移植 `android_main`、`Presentation`、`WindowState`、IME 桥、系统栏安全区。
- 实现 `theme.rs`：`Theme/Mode/Family/Contrast/Accent/Surfaces/Tonal/Palette`，映射现有 8 套 Gruvbox `.properties`；M3 role 映射、48dp 触摸、shape scale、tonal elevation、字体 scale。
- 实现终端优先 UI shell（Terminal/Sessions/Settings、Top App Bar、Navigation Bar、Dialog/BottomSheet、Text Field、Snackbar 等）先使用本地/静态会话数据占位。
- 添加主题对比度/ANSI/持久化测试。

**门禁**：`scripts/build-apk.sh debug` 可安装 APK；启动显示 M3×Gruvbox 空终端页面；旋转/前后台不崩溃；`verify_apk.py` 通过；主题测试通过。

### Phase 4：接入现有 Termux 会话并逐步替换 Java 终端状态机

1. **桥接优先**：Rust 通过 JNI 接入 `TermuxService`/`TerminalSession`，定义并实现：
   - `SessionSnapshot { id, rows, cols, cells, cursor, title, colors, active }`
   - `send(bytes)`、`resize(cols, rows)`、`events()`（Title/Bell/Colors/Finished/TransportClosed/InputRejected）
   - Userland 与 Android Native Shell 会话；Root 与受限能力按现有现状标记。
2. **Rust 渲染接管**：Java `TerminalEmulator` 保持为数据源，Rust 终端核心/渲染只读快照；验证 `ls`/`vim`/`top`。
3. **Rust VT 核心切换**：把 Java 输出转给 `crates/terminal::Terminal`，Rust 自己生成屏幕快照；建立与 Java 引擎的差异清单（Sixel、OSC 52、wcwidth、选择/搜索、键盘编码、bell/title/colors 回调）。
4. **保留回退开关**：任何未达对等功能（尤其 Sixel 图形）不得静默删除；必要时用编译/运行时开关保留 Java 引擎路径。
5. **不迁移 PTY**：`PtyProcess`/`NativeProcess`/`TermuxService` 生命周期继续由 Java 负责，直到另行立项。

**门禁**：真实 shell 输入输出正确；旋转/恢复/后台不丢会话；会话退出/重建不泄漏 PTY/进程；与现有 `config-core`/`ipc-core` 测试同时通过；记录未实现差异清单。

### Phase 5：真机验收与收尾

- 真机（Android 14+，Vulkan 1.1 与 1.3 各一台/或至少一台 1.1）验证：启动、旋转、前后台、IME/软键盘 inset、extra keys、SAF、通知前台服务、应用重建。
- APK 检查：单个 arm64 `.so`、page-aligned/stored、16 KiB ELF LOAD 对齐、JNI 导出、manifest/Vulkan 1.1 `uses-feature`、签名。
- 内存/性能：图集上限、无逐帧 idle、无泄漏、重绘事件驱动；记录未修复项与风险。
- 更新 `docs/GRAPHICS.md`、`TESTING.md` 或等价文档，写清验证级别（Implemented/Compiled/Linked/Packaged/Host-tested/Device-tested/Validated）。

**门禁**：所有门禁在 CI/本地有真实输出记录；不得声称未运行的测试通过；设备验收有真机结果与日志。

---

## 7. 验收总表（Definition of Done）

- [ ] `crates/terminal`、`crates/fonts` 完成移植并通过 host 测试。
- [ ] 着色器构建期编译 + `spirv-val` 通过，目标 Vulkan 1.1 / SPIR-V 1.3。
- [ ] `graphics` 在 lavapipe 上通过 Khronos 同步验证与距离场 oracle。
- [ ] Vulkan 1.1/1.2 render-pass fallback 与 1.3 Dynamic Rendering 双路径实现且保留测试。
- [ ] NativeActivity 启动、旋转、前后台、surface 重建不关闭会话。
- [ ] IME 输入、剪贴板、extra keys、系统栏安全区正确。
- [ ] Material You × Gruvbox 主题系统完整（Color roles、Tonal ramp、Shape、Type、Elevation、Motion、组件规范）且默认跟随系统亮暗。
- [ ] 主题对比度、ANSI 16/256 色转换、设置持久化测试通过。
- [ ] 终端优先 UI Shell（Terminal/Sessions/Settings）可用且触摸目标 ≥48dp。
- [ ] 通过 JNI 桥接现有 TermuxService/TerminalSession，真实 shell 可用。
- [ ] 未自动删除 Java 终端引擎与现有 Termux 功能；差异清单与回退方案已记录。
- [ ] `scripts/build-apk.sh check/debug` 通过；`verify_apk.py` 通过。
- [ ] 许可/NOTICE/版权头完整。
- [ ] 真机验收记录与未完成项清单已提交。

---

## 8. 风险与开放问题

| 风险 | 影响 | 应对 |
|---|---|---|
| Rustermux `jni 0.21.1` vs RUSerBox `jni 0.22.4` | 编译/签名宏不兼容 | 统一版本或重写 `jni_activity`/平台模块；不混用 |
| `android-activity ==0.6.1` 与 NDK 30 / minSdk 34 兼容性 | 构建/启动失败 | 先做最小 NativeActivity 启动验证；必要时调整版本并记录 |
| `egui 0.36.2` 与 `egui-ash-renderer 0.13.0` 固定版本 | 依赖升级受限；两个字体版本栈并存 | 锁定版本；接受双 HarfRust/skrifa 直到上游发布 |
| Rustermux `targetSdkVersion=28` + 新增 NativeActivity | Manifest 行为/权限差异 | 保持现有组件与权限，仅新增 activity；真机验证 |
| Sixel/OSC 52/彩色字形缺失 | 功能回退 | 先桥接 Java 引擎；保留回退开关与差异清单 |
| Material You 动态取色范围 | 设计与实现歧义 | 默认 Gruvbox 固定配色；Monet 动态取色留作后续可选接口 |
| 主题 token 对比度不达标 | 可访问性问题 | 自动化对比度测试；不达标调整派生算法与 token 并记录 |
| 许可合规 | 分发风险 | 保留版权/许可，组合工作按 GPLv3 §13/AGPLv3 §13 复核 |
| 设备差异（Mali Vulkan 1.1） | 黑屏/崩溃 | 真机验证 render-pass 回退；保留“首个缺失项”诊断 |

---

## 9. 执行 Agent 指令（可直接粘贴）

```text
你在 /data/data/in.opensec.pibolt/files/home/projects/rustermux 工作。请按
docs/MIGRATION_FROM_RUSERBOX.md 完成 RUSerBox → Rustermux 迁移任务。

先阅读（必须）：
- /data/data/in.opensec.pibolt/files/home/projects/rustermux/docs/MIGRATION_FROM_RUSERBOX.md
- /data/data/in.opensec.pibolt/files/home/projects/rustermux/README.md
- /data/data/in.opensec.pibolt/files/home/projects/rustermux/app/Cargo.toml
- /data/data/in.opensec.pibolt/files/home/projects/rustermux/android/AndroidManifest.xml
- /data/data/in.opensec.pibolt/files/home/projects/rustermux/scripts/build-apk.sh
- /data/data/in.opensec.pibolt/files/home/projects/RUSerBox/docs/{SPECIFICATION.md,GRAPHICS.md,ARCHITECTURE.md,BUILDING.md,TESTING.md}

任务范围：
1. 迁移 crates/fonts、crates/terminal（脱远程化）、shaders 与字体资源。
2. 迁移 app/src/graphics 与 platform/{display,window}，解耦 theme/services/terminal 类型；
   保留 Vulkan 1.1+、ash、gpu-allocator、egui 0.36.2、egui-ash-renderer 0.13.0、
   1.3 Dynamic Rendering + 1.1/1.2 render-pass fallback、双帧在飞、FIFO、
   swapchain_maintenance1 可选与无扩展回退、legacy barriers/queue submit/二进制 semaphore。
3. 迁移 NativeActivity 事件循环、IME、系统栏/安全区与最小 Java 平台壳；
   在 NativeClientActivity.onCreate 先 System.loadLibrary("rustermux")。
4. 实现 Material Design You / Material 3 风格 + Gruvbox 配色的前端设计系统：
   - 颜色：Theme/Mode/Family/Contrast/Accent，Gruvbox 与 Gruvbox Material 8 套调色板，
     M3 color roles 与 Tonal surface ramp，暗/亮/跟随系统，默认 Material/Medium/Blue，
     终端 ANSI 由 Palette 映射，主题切换复用字形图集。
   - 形状、排版、tonal elevation、状态层、动效、48dp 触摸目标按任务书第 4 节。
   - 组件：Top App Bar、Navigation Bar/Rail、Tabs、Button/FAB/Chip、Card/List Item、
     Dialog/Bottom Sheet/Snackbar、Text Field、Switch/Slider/Segmented Button、Menu、Divider。
   - 页面：Terminal（终端优先）、Sessions、Settings；设置持久化到 config-core。
   - 不启用 Android Monet 壁纸动态取色作为默认；不引入未验证的新色值。
5. 通过 JNI 桥接现有 TermuxService/TerminalSession，先保留 Java TerminalEmulator，
   不迁移本地 PTY/bootstrap/Termux API；Sixel/OSC 52 等功能缺口先记录并保留回退。
6. 按 Phase 0→5 推进，每个 Phase 完成后运行并报告真实结果：
   - cargo fmt --check
   - cargo clippy -- -D warnings（按仓库/构建脚本适用范围）
   - host tests / sdf-validation tests
   - scripts/build-apk.sh check / debug
   - scripts/verify_apk.py
   未运行或失败时不得声称通过。

硬性禁止：
- 不迁移 crates/ssh、crates/storage、crates/sbm_parser、crates/protocol、monitor/ 与远程业务。
- 不引入 Gradle/AGP、Flutter/Dart、Kotlin 业务逻辑、OpenGL ES、wgpu/winit/GameActivity、
  SQLite、本地 PTY 重写。
- 不删除现有 Java 终端/Sixel/Termux API 功能；不静默降低已有能力。
- 不改变 cargo-apk2 单构建管线与现有 manifest 组件/权限（除非为 NativeActivity 必需且已说明）。
- 不混合冲突的 JNI 版本；不伪造测试结果。
- 所有移植代码保留版权/许可头，并更新 Rustermux 的许可/NOTICE。

遇到阻塞（许可不确定、NDK/依赖不兼容、功能 parity 取舍、需要删除已有行为）
必须停止并汇报选项与影响，不得自行决定静默降级。

每阶段输出：
1) 修改/新增文件列表；2) 运行的命令与真实结果；3) 未完成项/风险；
4) 下一步建议。按阶段提交，保持工作区可构建。
```

---

## 10. 参考源文件索引

- RUSerBox 规格：`docs/SPECIFICATION.md`、`docs/GRAPHICS.md`、`docs/ARCHITECTURE.md`、`docs/BUILDING.md`、`docs/TESTING.md`
- 图形实现：`app/src/graphics/{context,surface,frame,pipeline,gui}.rs`、`app/src/graphics/terminal.{rs,/{atlas,gpu,scene,text,oracle}.rs}`、`app/build.rs`、`assets/shaders/`
- 主题实现：`app/src/theme.rs`、`app/src/theme/palettes.rs`、`app/src/ui.rs` 中 `styles`/`Tonal` 使用
- 平台实现：`app/src/platform/{display,window,ime,jni_activity,system_ui,accessibility}.rs` 与 `android/java/dev/milesarch/ruserbox/{NativeClientActivity,NativeInput,NativeSystemUi,NativeAccessibility}.java`
- 终端/字体核心：`crates/terminal/`、`crates/fonts/`
- Rustermux 现状：`README.md`、`app/src/{lib,config,config_wire,ipc}.rs`、`crates/{config-core,ipc-core}`、`android/AndroidManifest.xml`、`android/java/dev/milesarch/rustermux/app/TermuxService.java`、`android/java/.../terminal/*`、`android/java/.../process/*`、`scripts/build-apk.sh`、`scripts/verify_apk.py`
