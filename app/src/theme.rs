//! Gruvbox display colors shared by application chrome and terminal rendering.

use rustermux_terminal::Color;

mod palettes;

pub type Rgb = [u8; 3];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Brightness {
    Light,
    Dark,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Mode {
    #[default]
    System,
    Light,
    Dark,
}

impl Mode {
    pub fn resolve(self, system: Brightness) -> Brightness {
        match self {
            Self::System => system,
            Self::Light => Brightness::Light,
            Self::Dark => Brightness::Dark,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Family {
    Gruvbox,
    #[default]
    Material,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Contrast {
    Hard,
    #[default]
    Medium,
    Soft,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Accent {
    Green,
    #[default]
    Blue,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Theme {
    pub mode: Mode,
    pub family: Family,
    pub contrast: Contrast,
    pub accent: Accent,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Surfaces {
    pub canvas: Rgb,
    pub panel: Rgb,
    pub elevated: Rgb,
    pub border: Rgb,
    pub foreground: Rgb,
    pub muted: Rgb,
    pub accent: Rgb,
    pub on_accent: Rgb,
    pub selection: Rgb,
}

/// Material You (Material 3) tonal surfaces and containers derived from the
/// base surfaces. These give the layered elevation ramp of the M3 surface
/// system while keeping the Gruvbox Material anchors as the source colors.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Tonal {
    pub surface_dim: Rgb,
    pub surface_bright: Rgb,
    pub surface_container_low: Rgb,
    pub surface_container_highest: Rgb,
    pub outline_variant: Rgb,
    pub on_selection: Rgb,
}

impl Tonal {
    fn derive(surfaces: &Surfaces, brightness: Brightness) -> Self {
        // Neutral direction for the elevation ramp: dark surfaces lighten with
        // elevation, light surfaces darken with elevation.
        let (dim, bright, highest) = match brightness {
            Brightness::Dark => (0.28, 0.10, 0.06),
            Brightness::Light => (0.07, 0.55, 0.04),
        };
        Self {
            surface_dim: blend(surfaces.canvas, BLACK, dim),
            surface_bright: blend(surfaces.canvas, WHITE, bright),
            surface_container_low: blend(surfaces.canvas, surfaces.panel, 0.5),
            surface_container_highest: blend(surfaces.elevated, WHITE, highest),
            outline_variant: blend(surfaces.border, surfaces.canvas, 0.55),
            on_selection: surfaces.foreground,
        }
    }
}

const BLACK: Rgb = [0, 0, 0];
const WHITE: Rgb = [255, 255, 255];

/// Linear interpolation between two colors in sRGB space, `t` in `0..=1`.
pub(crate) fn blend(a: Rgb, b: Rgb, t: f32) -> Rgb {
    let mix = |i: usize| (a[i] as f32 + (b[i] as f32 - a[i] as f32) * t).round() as u8;
    [mix(0), mix(1), mix(2)]
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct StatusColors {
    pub success: Rgb,
    pub warning: Rgb,
    pub error: Rgb,
    pub info: Rgb,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ChartColors {
    pub cpu: Rgb,
    pub memory: Rgb,
    pub disk_read: Rgb,
    pub disk_write: Rgb,
    pub download: Rgb,
    pub upload: Rgb,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Palette {
    pub brightness: Brightness,
    pub surfaces: Surfaces,
    pub tonal: Tonal,
    pub status: StatusColors,
    pub charts: ChartColors,
    pub ansi: [Rgb; 16],
}

impl Theme {
    pub fn resolve(self, system: Brightness) -> Palette {
        let brightness = self.mode.resolve(system);
        let surfaces = palettes::surfaces(self.family, self.contrast, self.accent, brightness);
        let [red, orange, yellow, green, aqua, blue, purple] =
            palettes::anchors(self.family, brightness);
        let (cpu, download) = match self.accent {
            Accent::Green => (green, blue),
            Accent::Blue => (blue, green),
        };
        let bright = [red, green, yellow, blue, purple, aqua];
        let normal = match self.family {
            Family::Gruvbox => [
                0xcc_24_1d, 0x98_97_1a, 0xd7_99_21, 0x45_85_88, 0xb1_62_86, 0x68_9d_6a,
            ]
            .map(rgb),
            Family::Material => bright,
        };
        let [black, white, bright_white] = match brightness {
            Brightness::Dark => [0x28_28_28, 0xa8_99_84, 0xeb_db_b2],
            Brightness::Light => [0xfb_f1_c7, 0x7c6f64, 0x3c_38_36],
        }
        .map(rgb);
        let mut ansi = [black; 16];
        ansi[1..7].copy_from_slice(&normal);
        ansi[7] = white;
        ansi[8] = rgb(0x92_83_74);
        ansi[9..15].copy_from_slice(&bright);
        ansi[15] = bright_white;
        let tonal = Tonal::derive(&surfaces, brightness);
        Palette {
            brightness,
            surfaces,
            tonal,
            status: StatusColors {
                success: green,
                warning: yellow,
                error: red,
                info: blue,
            },
            charts: ChartColors {
                cpu,
                memory: purple,
                disk_read: aqua,
                disk_write: yellow,
                download,
                upload: orange,
            },
            ansi,
        }
    }
}

impl Palette {
    pub fn terminal_colors(&self, foreground: Color, background: Color) -> (Rgb, Rgb) {
        (
            self.terminal_color(foreground, self.surfaces.foreground),
            self.terminal_color(background, self.surfaces.canvas),
        )
    }

    fn terminal_color(&self, color: Color, default: Rgb) -> Rgb {
        match color {
            Color::Default => default,
            Color::Rgb(red, green, blue) => [red, green, blue],
            Color::Indexed(index @ 0..=15) => self.ansi[usize::from(index)],
            Color::Indexed(index @ 16..=231) => {
                let index = index - 16;
                const LEVELS: [u8; 6] = [0, 95, 135, 175, 215, 255];
                [index / 36, index / 6 % 6, index % 6].map(|level| LEVELS[usize::from(level)])
            }
            Color::Indexed(index) => [8 + 10 * (index - 232); 3],
        }
    }
}

const fn rgb(hex: u32) -> Rgb {
    let [_, r, g, b] = hex.to_be_bytes();
    [r, g, b]
}

#[cfg(test)]
mod tests;
