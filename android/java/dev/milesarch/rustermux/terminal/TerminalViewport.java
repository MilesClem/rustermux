package dev.milesarch.rustermux.terminal;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** One bounded, immutable view of the active terminal buffer. */
public final class TerminalViewport {
    private final String sessionId;
    private final long generation;
    private final int topRow;
    private final int columns;
    private final int screenRows;
    private final int historyRows;
    private final int cellWidthPixels;
    private final int cellHeightPixels;
    private final boolean alternateScreen;
    private final boolean reverseVideo;
    private final Cursor cursor;
    private final List<Integer> palette;
    private final int selectionColor;
    private final List<Row> rows;
    private final List<SixelImage> images;

    public TerminalViewport(
        String sessionId,
        long generation,
        int topRow,
        int columns,
        int screenRows,
        int historyRows,
        int cellWidthPixels,
        int cellHeightPixels,
        boolean alternateScreen,
        boolean reverseVideo,
        Cursor cursor,
        List<Integer> palette,
        int selectionColor,
        List<Row> rows,
        List<SixelImage> images
    ) {
        this.sessionId = sessionId;
        this.generation = generation;
        this.topRow = topRow;
        this.columns = columns;
        this.screenRows = screenRows;
        this.historyRows = historyRows;
        this.cellWidthPixels = cellWidthPixels;
        this.cellHeightPixels = cellHeightPixels;
        this.alternateScreen = alternateScreen;
        this.reverseVideo = reverseVideo;
        this.cursor = cursor;
        this.palette = List.copyOf(palette);
        this.selectionColor = selectionColor;
        this.rows = List.copyOf(rows);
        this.images = List.copyOf(images);
    }

    public String sessionId() { return sessionId; }
    public long generation() { return generation; }
    public int topRow() { return topRow; }
    public int columns() { return columns; }
    public int screenRows() { return screenRows; }
    public int historyRows() { return historyRows; }
    public int cellWidthPixels() { return cellWidthPixels; }
    public int cellHeightPixels() { return cellHeightPixels; }
    public boolean alternateScreen() { return alternateScreen; }
    public boolean reverseVideo() { return reverseVideo; }
    public Cursor cursor() { return cursor; }
    public List<Integer> palette() { return palette; }
    public int selectionColor() { return selectionColor; }
    public List<Row> rows() { return rows; }
    public List<SixelImage> images() { return images; }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof TerminalViewport that)) return false;
        return generation == that.generation && topRow == that.topRow && columns == that.columns
            && screenRows == that.screenRows && historyRows == that.historyRows
            && cellWidthPixels == that.cellWidthPixels && cellHeightPixels == that.cellHeightPixels
            && alternateScreen == that.alternateScreen && reverseVideo == that.reverseVideo
            && selectionColor == that.selectionColor
            && Objects.equals(sessionId, that.sessionId) && Objects.equals(cursor, that.cursor)
            && Objects.equals(palette, that.palette) && Objects.equals(rows, that.rows)
            && Objects.equals(images, that.images);
    }

    @Override public int hashCode() {
        return Objects.hash(sessionId, generation, topRow, columns, screenRows, historyRows,
            cellWidthPixels, cellHeightPixels, alternateScreen, reverseVideo, cursor, palette,
            selectionColor, rows, images);
    }

    /** Coordinates are relative to the live screen, even when the viewport is scrolled. */
    public static final class Cursor {
        private final int column;
        private final int row;
        private final int style;
        private final boolean visible;

        public Cursor(int column, int row, int style, boolean visible) {
            this.column = column;
            this.row = row;
            this.style = style;
            this.visible = visible;
        }

        public int column() { return column; }
        public int row() { return row; }
        public int style() { return style; }
        public boolean visible() { return visible; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Cursor that)) return false;
            return column == that.column && row == that.row && style == that.style
                && visible == that.visible;
        }

        @Override public int hashCode() { return Objects.hash(column, row, style, visible); }
    }

    /** An image ID is scoped to the matching session and buffer. The snapshot owns no pixels. */
    public static final class SixelImage {
        private final int id;
        private final int widthPixels;
        private final int heightPixels;
        private final int tileWidthPixels;
        private final int tileHeightPixels;

        public SixelImage(int id, int widthPixels, int heightPixels, int tileWidthPixels, int tileHeightPixels) {
            this.id = id;
            this.widthPixels = widthPixels;
            this.heightPixels = heightPixels;
            this.tileWidthPixels = tileWidthPixels;
            this.tileHeightPixels = tileHeightPixels;
        }

        public int id() { return id; }
        public int widthPixels() { return widthPixels; }
        public int heightPixels() { return heightPixels; }
        public int tileWidthPixels() { return tileWidthPixels; }
        public int tileHeightPixels() { return tileHeightPixels; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof SixelImage that)) return false;
            return id == that.id && widthPixels == that.widthPixels && heightPixels == that.heightPixels
                && tileWidthPixels == that.tileWidthPixels && tileHeightPixels == that.tileHeightPixels;
        }

        @Override public int hashCode() {
            return Objects.hash(id, widthPixels, heightPixels, tileWidthPixels, tileHeightPixels);
        }
    }

    public static final class Row {
        private final String text;
        private final boolean wrapped;
        private final long[] styles;
        private final int[] columnOffsets;

        Row(String text, boolean wrapped, long[] styles) {
            this.text = text;
            this.wrapped = wrapped;
            this.styles = styles.clone();
            this.columnOffsets = columnOffsets(text, styles.length);
        }

        static Row blank(int columns) {
            long[] styles = new long[columns];
            Arrays.fill(styles, TextStyle.NORMAL);
            return new Row(" ".repeat(columns), false, styles);
        }

        public String text() {
            return text;
        }

        public boolean wrapped() {
            return wrapped;
        }

        public long styleAt(int column) {
            return styles[column];
        }

        /** Copy style values when consuming the entire row. Sixel cells use the tagged TextStyle format. */
        public long[] styles() {
            return styles.clone();
        }

        /** UTF-16 glyph start. A wide glyph's continuation column has the same offset. */
        public int textOffset(int column) {
            return columnOffsets[column];
        }

        private static int[] columnOffsets(String text, int columns) {
            int[] offsets = new int[columns + 1];
            int column = 0;
            int index = 0;
            while (index < text.length() && column < columns) {
                int start = index;
                int codePoint = text.codePointAt(index);
                index += Character.charCount(codePoint);
                int width = Math.max(1, WcWidth.width(codePoint));
                while (index < text.length()) {
                    int combining = text.codePointAt(index);
                    if (WcWidth.width(combining) > 0) break;
                    index += Character.charCount(combining);
                }
                for (int col = 0; col < width && column < columns; col++) offsets[column++] = start;
            }
            Arrays.fill(offsets, column, offsets.length, text.length());
            return offsets;
        }
    }
}
