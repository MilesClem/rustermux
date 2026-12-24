package dev.milesarch.rustermux.api.apis;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.webkit.MimeTypeMap;

import dev.milesarch.rustermux.R;
import dev.milesarch.rustermux.api.TermuxAPIConstants;
import dev.milesarch.rustermux.api.TermuxApiReceiver;
import dev.milesarch.rustermux.api.util.ResultReturner;
import dev.milesarch.rustermux.app.TermuxOpenReceiver;
import dev.milesarch.rustermux.shared.net.uri.UriUtils;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.Locale;

/** Opens Android's share interface for a file or text from standard input. */
public final class ShareAPI {
    private ShareAPI() {}

    public static void onReceive(TermuxApiReceiver receiver, Context context, Intent request) {
        String file = request.getStringExtra("file");
        String type = request.getStringExtra("content-type");
        String subject = request.getStringExtra("title");
        boolean useDefault = request.getBooleanExtra("default-receiver", false);
        String action = request.getStringExtra("action");
        String intentAction;
        if (action == null) {
            intentAction = file == null ? Intent.ACTION_SEND : Intent.ACTION_VIEW;
        } else {
            switch (action) {
                case "edit":
                    intentAction = Intent.ACTION_EDIT;
                    break;
                case "send":
                    intentAction = Intent.ACTION_SEND;
                    break;
                case "view":
                    intentAction = Intent.ACTION_VIEW;
                    break;
                default:
                    ResultReturner.returnError(receiver, request, "Unsupported share action");
                    return;
            }
        }

        if (file == null) {
            ResultReturner.returnData(receiver, request, new ResultReturner.WithStringInput() {
                @Override
                protected boolean trimInput() {
                    return false;
                }

                @Override
                public void writeResult(PrintWriter out) throws IOException {
                    if (inputString.isEmpty()) throw new IOException("Nothing to share");
                    Intent intent = new Intent(intentAction).putExtra(Intent.EXTRA_TEXT, inputString)
                        .setType(type == null ? "text/plain" : type);
                    openShare(context, intent, subject, useDefault);
                }
            });
            return;
        }

        ResultReturner.returnData(receiver, request, out -> {
            File source = TermuxOpenReceiver.resolveSharedFile(context, file);
            Uri uri = UriUtils.getContentUri(TermuxAPIConstants.TERMUX_API_FILE_SHARE_URI_AUTHORITY,
                source.getAbsolutePath());
            String contentType = type == null ? getMimeType(source.getName()) : type;
            Intent intent = new Intent(intentAction).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.setClipData(ClipData.newRawUri(source.getName(), uri));
            if (Intent.ACTION_SEND.equals(intentAction)) {
                intent.putExtra(Intent.EXTRA_STREAM, uri).setType(contentType);
            } else {
                intent.setDataAndType(uri, contentType);
            }
            openShare(context, intent, subject, useDefault);
        });
    }

    private static void openShare(Context context, Intent intent, String subject, boolean useDefault)
        throws IOException {
        if (subject != null) intent.putExtra(Intent.EXTRA_SUBJECT, subject);
        Intent target = useDefault ? intent : Intent.createChooser(intent,
            context.getText(R.string.share_file_chooser_title));
        try {
            context.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException | SecurityException exception) {
            throw new IOException("Android could not find an app to receive the shared content", exception);
        }
    }

    private static String getMimeType(String fileName) {
        int lastDot = fileName.lastIndexOf('.');
        if (lastDot <= 0 || lastDot == fileName.length() - 1) return "application/octet-stream";
        String extension = fileName.substring(lastDot + 1).toLowerCase(Locale.ROOT);
        String contentType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return contentType == null ? "application/octet-stream" : contentType;
    }

    /** Keeps the integrated API's existing URI authority and read-only grant policy. */
    public static class ContentProvider extends TermuxOpenReceiver.ContentProvider {}
}
