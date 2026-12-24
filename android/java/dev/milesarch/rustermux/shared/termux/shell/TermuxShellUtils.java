package dev.milesarch.rustermux.shared.termux.shell;

import dev.milesarch.rustermux.shared.errors.Error;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;
import dev.milesarch.rustermux.shared.file.FileUtils;
import dev.milesarch.rustermux.shared.file.filesystem.FileTypes;
import dev.milesarch.rustermux.shared.logger.Logger;

public class TermuxShellUtils {

    private static final String LOG_TAG = "TermuxShellUtils";

    public static void cleanTemporaryFilesOnExit(int days) {
        String directory = TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH;
        if (!FileUtils.directoryFileExists(directory, false)) return;

        if (days < 0) return;

        Error error = days == 0
            ? FileUtils.clearDirectory("$TMPDIR", directory)
            : FileUtils.deleteFilesOlderThanXDays("$TMPDIR", directory, path -> true, days, true,
                FileTypes.FILE_TYPE_ANY_FLAGS);
        if (error != null) {
            Logger.logErrorExtended(LOG_TAG, "Failed to clean termux $TMPDIR\n" + error);
        }
    }
}
