package dev.milesarch.rustermux.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;

/** A completed Sixel bitmap stored in terminal cells. */
final class TerminalBitmap {

    /** The dimensions accepted by Android Canvas. */
    static final int MAX_DIMENSION = 32766;
    private static final int MAX_IMAGE_BYTES = 16 * TerminalGraphicsBudget.MIB;
    static final int MAX_BUFFER_BITMAP_BYTES = 8 * TerminalGraphicsBudget.MIB;
    private static final TerminalGraphicsBudget BUDGET = TerminalGraphicsBudget.APPLICATION;
    private static final int MAX_CELL_DIMENSION = 0x1000;

    private static final String LOG_TAG = "TerminalBitmap";

    final Bitmap mBitmap;
    final int mCellWidth;
    final int mCellHeight;
    final int mScrollLines;

    private TerminalBitmap(Bitmap bitmap, int cellWidth, int cellHeight, int scrollLines) {
        mBitmap = bitmap;
        mCellWidth = cellWidth;
        mCellHeight = cellHeight;
        mScrollLines = scrollLines;
    }

    static TerminalBitmap build(TerminalBuffer terminalBuffer, int bitmapNum, TerminalSixel sixel,
                                int column, int row, int cellWidth, int cellHeight, int availableBytes) {
        Allocation original = sixel.getBitmap();
        if (original == null || sixel.getWidth() == 0 || sixel.getHeight() == 0 ||
            cellWidth <= 0 || cellHeight <= 0) {
            return null;
        }

        int columns = Math.min(terminalBuffer.mColumns - column, (sixel.getWidth() - 1) / cellWidth + 1);
        int rows = (sixel.getHeight() - 1) / cellHeight + 1;
        if (columns <= 0 || columns > MAX_CELL_DIMENSION || rows > MAX_CELL_DIMENSION ||
            (long) columns * cellWidth > MAX_DIMENSION || (long) rows * cellHeight > MAX_DIMENSION) {
            return null;
        }

        int bitmapWidth = columns * cellWidth;
        int bitmapHeight = rows * cellHeight;
        if ((long) bitmapWidth * bitmapHeight > availableBytes / 4) return null;
        Allocation image = original;
        if (original.bitmap.getWidth() != bitmapWidth || original.bitmap.getHeight() != bitmapHeight) {
            image = resize(terminalBuffer.getClient(), original, bitmapWidth, bitmapHeight);
            if (image == null) return null;
        }

        try {
            if (image.charge.bytes > availableBytes || !image.retain()) return null;
            int scrollLines = 0;
            for (int y = 0; y < rows; y++) {
                if (row + y - scrollLines == terminalBuffer.mScreenRows) {
                    terminalBuffer.scrollDownOneLine(0, terminalBuffer.mScreenRows, TextStyle.NORMAL);
                    scrollLines++;
                }
                for (int x = 0; x < columns; x++) {
                    terminalBuffer.setChar(column + x, row + y - scrollLines, '+', TextStyle.encodeTerminalBitmap(bitmapNum, x, y));
                }
            }
            return new TerminalBitmap(image.bitmap, cellWidth, cellHeight, rows - scrollLines);
        } finally {
            if (image != original) image.close();
        }
    }

    static boolean canAllocate(int width, int height) {
        return width > 0 && height > 0 && width <= MAX_DIMENSION && height <= MAX_DIMENSION &&
            (long) width * height <= MAX_IMAGE_BYTES / 4;
    }

    static Allocation resize(TerminalSessionClient client, Allocation previous, int width, int height) {
        if (!canAllocate(width, height)) return null;
        int reserved = width * height * 4;
        if (!BUDGET.reserveTemporary(reserved)) return null;
        Bitmap bitmap = null;
        TerminalGraphicsBudget.Charge charge = null;
        boolean adopted = false;
        try {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            int allocated = bitmap.getAllocationByteCount();
            if (allocated > MAX_IMAGE_BYTES) return null;
            if (allocated > reserved) {
                if (!BUDGET.reserveTemporary(allocated - reserved)) return null;
                reserved = allocated;
            }
            charge = BUDGET.track(bitmap, reserved);
            if (previous != null) new Canvas(bitmap).drawBitmap(previous.bitmap, 0, 0, null);
            Allocation image = new Allocation(bitmap, charge);
            adopted = true;
            return image;
        } catch (OutOfMemoryError | IllegalArgumentException e) {
            Logger.logError(client, LOG_TAG, "Sixel bitmap allocation failed for " + width + "×" + height);
            return null;
        } finally {
            if (!adopted) {
                if (bitmap != null) bitmap.recycle();
                if (charge == null) BUDGET.releaseReservation(reserved);
                else BUDGET.release(charge);
            }
        }
    }

    static final class Allocation implements AutoCloseable {
        final Bitmap bitmap;
        final TerminalGraphicsBudget.Charge charge;
        private boolean decoderOwned = true;

        private Allocation(Bitmap bitmap, TerminalGraphicsBudget.Charge charge) {
            this.bitmap = bitmap;
            this.charge = charge;
        }

        boolean retain() {
            if (!BUDGET.retain(charge)) return false;
            decoderOwned = false;
            return true;
        }

        @Override
        public void close() {
            if (!decoderOwned) return;
            decoderOwned = false;
            try {
                // Decoder copies have never been submitted to a renderer.
                bitmap.recycle();
            } finally {
                BUDGET.release(charge);
            }
        }
    }
}
