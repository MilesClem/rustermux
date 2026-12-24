package com.termux.shared.termux.shell;

import com.termux.shared.errors.Error;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.file.FileUtils;
import com.termux.shared.file.filesystem.FileTypes;
import com.termux.shared.logger.Logger;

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
