#![allow(dead_code)] // Phase 4 JNI session bridge calls into this module

//! Snapshot of the terminal grid rendered by the graphics layer.
//!
//! Phase 2 keeps this a standalone grid snapshot; the JNI session bridge in
//! Phase 4 fills it from the Java `TerminalSession`.

use rustermux_terminal::{Cell, Cursor, Dimensions, Modes, Screen, Terminal};

#[cfg(any(
    target_os = "android",
    all(test, target_os = "linux", feature = "sdf-validation")
))]
pub(crate) mod font;

pub struct Snapshot {
    pub revision: u64,
    pub dimensions: Dimensions,
    pub cursor: Cursor,
    pub modes: Modes,
    pub alternate_screen: bool,
    pub scrollback_rows: usize,
    /// Index of the first displayed row, in scrollback followed by the live grid.
    pub first_row: usize,
    /// Visible cells in row-major order. Wide cell continuations have width zero.
    pub cells: Vec<Cell>,
}

pub(crate) fn snapshot(terminal: &Terminal, revision: u64) -> Snapshot {
    let screen = terminal.screen();
    render_slice(
        screen,
        revision,
        terminal.modes(),
        terminal.alternate_screen(),
        screen.scrollback_rows(),
        screen.dimensions().rows(),
    )
}

fn render_slice(
    screen: &Screen,
    revision: u64,
    modes: Modes,
    alternate_screen: bool,
    first_row: usize,
    rows: usize,
) -> Snapshot {
    let full = screen.dimensions();
    let dimensions =
        Dimensions::new(rows.clamp(1, full.rows()), full.columns()).expect("slice fits the grid");
    let scrollback_rows = screen.scrollback_rows();
    let mut cells = Vec::with_capacity(dimensions.rows() * dimensions.columns());
    for row in first_row..first_row + dimensions.rows() {
        let cells_in_row = if row < scrollback_rows {
            screen.scrollback_row(row)
        } else {
            screen.row(row - scrollback_rows)
        };
        cells.extend_from_slice(cells_in_row.expect("slice row exists"));
    }
    Snapshot {
        revision,
        dimensions,
        cursor: screen.cursor(),
        modes,
        alternate_screen,
        scrollback_rows,
        first_row,
        cells,
    }
}
