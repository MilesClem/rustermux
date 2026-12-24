package dev.milesarch.rustermux.api.apis;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import dev.milesarch.rustermux.R;
import dev.milesarch.rustermux.api.TermuxAPIConstants;
import dev.milesarch.rustermux.api.TermuxApiReceiver;
import dev.milesarch.rustermux.api.util.ResultReturner;
import dev.milesarch.rustermux.shared.logger.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;

/** Imports one user-selected document without exposing a general storage permission. */
public final class StorageGetAPI {
    private static final String FILE_EXTRA = TermuxAPIConstants.API_NAMESPACE + ".storage.file";
    private static final String LOG_TAG = "StorageGetAPI";

    private StorageGetAPI() {}

    public static void onReceive(TermuxApiReceiver receiver, Context context, Intent intent) {
        ResultReturner.returnData(receiver, intent, out -> {
            try {
                String requested = intent.getStringExtra("file");
                if (requested == null || requested.isEmpty() || !new File(requested).isAbsolute()) {
                    throw new IOException("File path not passed");
                }

                File file = new File(requested).getCanonicalFile();
                if (!canSaveTo(file.toPath())) {
                    throw new IOException("Output file or parent directory is not writable");
                }
                Intent picker = new Intent(context, StorageActivity.class)
                    .putExtra(FILE_EXTRA, file.getPath()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(picker);
            } catch (IOException exception) {
                out.println("ERROR: " + exception.getMessage());
                throw exception;
            } catch (ActivityNotFoundException | SecurityException exception) {
                out.println("ERROR: Android could not open the storage picker");
                throw exception;
            }
        });
    }

    public static class StorageActivity extends Activity {
        private static final int PICK_FILE = 1;
        private static final String COPYING = "storage-get-copying";
        private CompletableFuture<Boolean> copy;

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            Object pendingCopy = getLastNonConfigurationInstance();
            if (pendingCopy instanceof CompletableFuture<?>) {
                @SuppressWarnings("unchecked")
                CompletableFuture<Boolean> retainedCopy = (CompletableFuture<Boolean>) pendingCopy;
                watchCopy(retainedCopy);
                return;
            }
            if (savedInstanceState != null) {
                if (savedInstanceState.getBoolean(COPYING)) finishCopy(false);
                return;
            }

            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            try {
                startActivityForResult(picker, PICK_FILE);
            } catch (ActivityNotFoundException | SecurityException exception) {
                finishCopy(false);
            }
        }

        @Override
        protected void onSaveInstanceState(Bundle state) {
            super.onSaveInstanceState(state);
            state.putBoolean(COPYING, copy != null);
        }

        @Override
        public Object onRetainNonConfigurationInstance() {
            return copy;
        }

        @Override
        protected void onActivityResult(int requestCode, int resultCode, Intent result) {
            super.onActivityResult(requestCode, resultCode, result);
            if (requestCode != PICK_FILE) return;

            Uri uri = resultCode == RESULT_OK && result != null ? result.getData() : null;
            if (uri == null) {
                finish();
                return;
            }
            String output = getIntent().getStringExtra(FILE_EXTRA);
            if (output == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                finishCopy(false);
                return;
            }

            ContentResolver resolver = getContentResolver();
            CompletableFuture<Boolean> pendingCopy = new CompletableFuture<>();
            watchCopy(pendingCopy);
            new Thread(() -> {
                try (InputStream input = resolver.openInputStream(uri)) {
                    if (input == null) throw new IOException("Document provider did not open the file");
                    saveDocument(input, new File(output).toPath());
                } catch (IOException | IllegalArgumentException | SecurityException | UnsupportedOperationException exception) {
                    Logger.logError(LOG_TAG, "Could not import the selected document: "
                        + exception.getClass().getSimpleName());
                    pendingCopy.complete(false);
                    return;
                }
                pendingCopy.complete(true);
            }, "storage-get-copy").start();
        }

        private void watchCopy(CompletableFuture<Boolean> pendingCopy) {
            copy = pendingCopy;
            pendingCopy.thenAccept(success -> runOnUiThread(() -> {
                if (!isDestroyed() && !isFinishing()) finishCopy(success);
            }));
        }

        private void finishCopy(boolean success) {
            if (!success) Toast.makeText(this, R.string.storage_get_copy_failed, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private static boolean canSaveTo(Path target) {
        Path directory = target.getParent();
        if (directory == null || !Files.isDirectory(directory) || !Files.isWritable(directory)) return false;
        return !Files.exists(target, LinkOption.NOFOLLOW_LINKS)
            || (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.isWritable(target));
    }

    /** Publish the selected contents only after the entire provider stream was copied. */
    static void saveDocument(InputStream input, Path target) throws IOException {
        if (!canSaveTo(target)) throw new IOException("Output file or parent directory is not writable");
        Path temporary = Files.createTempFile(target.getParent(), ".storage-get-", ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(temporary)) {
                input.transferTo(output);
            }
            if (!canSaveTo(target)) throw new IOException("Output file is no longer writable");
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                // Creation masks permissions through the process umask. Keep the incomplete
                // file private and apply the destination's permissions just before publishing.
                Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS));
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }
}
