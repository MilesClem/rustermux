//! Android JNI adapters for the portable Rust cores, plus the graphics and
//! terminal rendering layer shared with the NativeActivity frontend.

mod config;
mod config_wire;
mod ipc;
pub mod services;
pub mod theme;

#[cfg(any(target_os = "android", test))]
mod graphics;

#[cfg(any(target_os = "android", test))]
mod platform {
    #[cfg(target_os = "android")]
    pub mod fonts;
}

#[cfg(target_os = "android")]
pub use platform::fonts::{AndroidFont, AndroidFontError, FontMatcher, SystemFonts};
