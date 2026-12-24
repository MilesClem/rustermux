package dev.milesarch.rustermux.app.api.file;

import java.util.Objects;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Process;
import android.provider.OpenableColumns;
import android.util.Patterns;

import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

/** Platform intake primitives for a frontend that owns consent, bounded work and cancellation. */
final class IncomingShare {
    private static final int MAX_URL_CHARS = 8 * 1024;
    private static final int MAX_TEXT_CHARS = 1024 * 1024;
    private static final Pattern MAGNET = Pattern.compile("magnet:\\?xt=urn:btih:.*?");
    private static final String EDITOR = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-file-editor";
    private static final String URL_OPENER = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-url-opener";

    static final class Payload {
        private final Uri uri;
        private final String text;
        private final String suggestedName;

        Payload(Uri uri, String text, String suggestedName) {
            this.uri = uri;
            this.text = text;
            this.suggestedName = suggestedName;
        }

        Uri uri() { return uri; }

        String text() { return text; }

        String suggestedName() { return suggestedName; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Payload that)) return false;
            return Objects.equals(uri, that.uri) && Objects.equals(text, that.text) && Objects.equals(suggestedName, that.suggestedName);
        }

        @Override public int hashCode() { return Objects.hash(uri, text, suggestedName); }

        @Override public String toString() {
            return "Payload[" + "uri=" + uri + ", " + "text=" + text + ", " + "suggestedName=" + suggestedName + "]";
        }
    }

    private final Payload payload;

    private IncomingShare(Payload payload) {
        this.payload = payload;
    }

    /** Derive access from the Activity's actual launch and Android's URI permission state. */
    static IncomingShare fromActivity(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed())
            throw new SecurityException("A live share destination is required");

        Intent intent = activity.getIntent();
        Payload payload = parse(intent);
        if (payload.uri() != null && !hasReadAccess(activity, intent, payload.uri()))
            throw new SecurityException("Missing read grant for the attachment");
        return new IncomingShare(payload);
    }

    static Payload parse(Intent intent) {
        if (intent == null) throw new IllegalArgumentException("Missing inbound share");
        String action = intent.getAction();
        String title = intent.getStringExtra(Intent.EXTRA_TITLE);
        if (Intent.ACTION_SEND.equals(action) && intent.getType() != null) {
            if (intent.hasExtra(Intent.EXTRA_STREAM))
                return new Payload(contentUri(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)), null, title);
            CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null && text.length() <= MAX_TEXT_CHARS) {
                String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
                return new Payload(null, text.toString(), subject == null ? title : subject);
            }
        } else if (Intent.ACTION_VIEW.equals(action)) {
            return new Payload(contentUri(intent.getData()), null, title);
        }
        throw new IllegalArgumentException("Unsupported inbound share");
    }

    private static Uri contentUri(Uri uri) {
        if (uri != null && ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) && uri.isHierarchical()
            && uri.getAuthority() != null && !uri.getAuthority().isBlank() && uri.getFragment() == null) return uri;
        throw new IllegalArgumentException("A content URI is required");
    }

    private static boolean hasReadAccess(Activity activity, Intent intent, Uri uri) {
        int read = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if ((intent.getFlags() & read) != 0 && activity.checkUriPermission(uri, Process.myPid(), Process.myUid(), read)
            == PackageManager.PERMISSION_GRANTED) return true;

        if (activity.getLaunchedFromUid() != Process.myUid()) return false;
        ProviderInfo provider = activity.getPackageManager().resolveContentProvider(uri.getAuthority(), 0);
        return provider != null && provider.applicationInfo != null && provider.applicationInfo.uid == Process.myUid();
    }

    static boolean isUrl(String text) {
        return text != null && !text.isEmpty() && text.length() <= MAX_URL_CHARS
            && (Patterns.WEB_URL.matcher(text).matches() || MAGNET.matcher(text).matches());
    }

    String url() {
        return isUrl(payload.text()) ? payload.text() : null;
    }

    String suggestedName() {
        String name = payload.suggestedName();
        if (payload.uri() == null) {
            name = name == null ? null : name + ".txt";
        } else if (!ReceivedFile.isBasename(name)) {
            name = payload.uri().getLastPathSegment();
        }
        return ReceivedFile.isBasename(name) ? name : null;
    }

    /** Query on the frontend's bounded worker. Use the validated fallback when metadata is unavailable. */
    String queryName(ContentResolver resolver, CancellationSignal cancellation) {
        if (payload.uri() != null) {
            try (Cursor cursor = resolver.query(payload.uri(), new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null, cancellation)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    String name = column < 0 ? null : cursor.getString(column);
                    if (ReceivedFile.isBasename(name)) return name;
                }
            }
        }
        return suggestedName();
    }

    /** Copy on the frontend's bounded worker after an explicit name and import confirmation. */
    ReceivedFile.Published copy(Context context, String name, CancellationSignal cancellation,
                                ReceivedFile.CopyControl control) throws IOException {
        if (!ReceivedFile.isBasename(name)) throw new IOException("Invalid download name");
        control.checkCancellation();
        var files = context.getFilesDir().toPath();
        if (payload.uri() == null) {
            try (InputStream input = new ByteArrayInputStream(payload.text().getBytes(StandardCharsets.UTF_8))) {
                return ReceivedFile.receive(files, name, input, control);
            }
        }
        try (AssetFileDescriptor asset = context.getContentResolver().openAssetFileDescriptor(payload.uri(), "r", cancellation)) {
            if (asset == null) throw new IOException("The provider did not open the attachment");
            try (InputStream input = asset.createInputStream()) {
                return ReceivedFile.receive(files, name, input, control);
            }
        }
    }

    /** Prepare one exact argument. Only a foreground frontend may submit the resulting request. */
    ExecutionRequest prepareUrlHook() {
        String url = url();
        if (url == null) throw new IllegalArgumentException("Missing shared URL");
        return newUserlandRequest(URL_OPENER, new String[]{url}, null);
    }

    static ExecutionRequest prepareFileAction(ReceivedFile.Published file, boolean edit) throws IOException {
        file.verifyCurrentPath();
        return edit ? newUserlandRequest(EDITOR, new String[]{file.path().toString()}, null)
            : newUserlandRequest(null, null, file.path().getParent().toString());
    }

    private static ExecutionRequest newUserlandRequest(String executable, String[] arguments, String directory) {
        return new ExecutionRequest(ExecutionRequest.Interaction.PTY, ExecutionRequest.Environment.USERLAND,
            ExecutionRequest.Privilege.APPLICATION, executable, arguments, directory, Map.of());
    }
}
