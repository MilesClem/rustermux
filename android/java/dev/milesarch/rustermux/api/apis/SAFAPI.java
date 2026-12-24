package dev.milesarch.rustermux.api.apis;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.FileUtils;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.JsonWriter;

import dev.milesarch.rustermux.api.TermuxApiReceiver;
import dev.milesarch.rustermux.api.util.ResultReturner;
import dev.milesarch.rustermux.app.TermuxService;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;

/** Accesses documents reachable through Android's Storage Access Framework. */
public final class SAFAPI {
    private static final String[] DOCUMENT_COLUMNS = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE
    };

    private SAFAPI() {}

    public static class SAFActivity extends Activity {
        private static final int PICK_DIRECTORY = 1;
        private static final int ACCESS_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            if (savedInstanceState != null) return;
            try {
                Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(ACCESS_FLAGS
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                startActivityForResult(picker, PICK_DIRECTORY);
            } catch (ActivityNotFoundException | SecurityException exception) {
                ResultReturner.returnError(this, getIntent(), "Android could not open the directory picker");
            }
        }

        @Override
        protected void onActivityResult(int requestCode, int resultCode, Intent data) {
            super.onActivityResult(requestCode, resultCode, data);
            if (requestCode != PICK_DIRECTORY) return;
            Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
            if (uri == null) {
                ResultReturner.returnData(this, getIntent(), null);
                return;
            }

            boolean read = (data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0;
            boolean write = (data.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0;
            try {
                if (!DocumentsContract.isTreeUri(uri) || (!read && !write)) {
                    ResultReturner.returnError(this, getIntent(), "The selected directory did not grant access");
                    return;
                }
                int grants = (read ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                    | (write ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
                getContentResolver().takePersistableUriPermission(uri, grants);
                ResultReturner.returnData(this, getIntent(), out -> out.println(uri));
            } catch (IllegalArgumentException | SecurityException exception) {
                ResultReturner.returnError(this, getIntent(), "Android could not retain access to the selected directory");
            }
        }
    }

    public static void onReceive(TermuxApiReceiver receiver, Context context, Intent intent) {
        String method = intent.getStringExtra("safmethod");
        if (method == null) {
            ResultReturner.returnError(receiver, intent, "Missing SAF method");
            return;
        }
        ContentResolver resolver = context.getContentResolver();
        try {
            switch (method) {
                case "getManagedDocumentTrees":
                    listManagedTrees(receiver, resolver, intent);
                    break;
                case "manageDocumentTree":
                    Intent picker = new Intent(context, SAFActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ResultReturner.copyIntentExtras(intent, picker);
                    context.startActivity(picker);
                    break;
                case "writeDocument":
                case "readDocument":
                    TermuxService.startSafTransfer(context, intent);
                    break;
                case "createDocument":
                    createDocument(receiver, resolver, intent, documentUri(intent, "treeuri", true));
                    break;
                case "listDirectory":
                    listDirectory(receiver, resolver, intent, documentUri(intent, "treeuri", true));
                    break;
                case "removeDocument":
                    removeDocument(receiver, resolver, intent);
                    break;
                case "statURI":
                    stat(receiver, resolver, intent, documentUri(intent, "uri", false));
                    break;
                default:
                    ResultReturner.returnError(receiver, intent, "Unsupported SAF method: " + method);
            }
        } catch (IllegalArgumentException exception) {
            if ("readDocument".equals(method) || "writeDocument".equals(method)) {
                ResultReturner.returnData(receiver, intent, out -> { throw new IOException(exception); });
            } else {
                ResultReturner.returnError(receiver, intent, exception.getMessage());
            }
        } catch (ActivityNotFoundException | SecurityException exception) {
            ResultReturner.returnError(receiver, intent, "Android could not start the SAF operation");
        }
    }

    private static Uri documentUri(Intent intent, String extra, boolean treeRequired) {
        String value = intent.getStringExtra(extra);
        if (value == null || value.isEmpty()) throw new IllegalArgumentException("Missing SAF document URI");
        Uri uri = Uri.parse(value);
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || uri.getAuthority() == null
            || (treeRequired && !DocumentsContract.isTreeUri(uri))) {
            throw new IllegalArgumentException("Invalid SAF document URI");
        }
        return resolveTreeRoot(uri);
    }

    static Uri resolveTreeRoot(Uri uri) {
        if (DocumentsContract.isTreeUri(uri) && uri.getPathSegments().size() == 2) {
            return DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
        }
        // Reject content URIs that lack a document ID, including child-collection URIs.
        int segments = uri.getPathSegments().size();
        if (segments < 2 || !"document".equals(uri.getPathSegments().get(segments - 2))) {
            throw new IllegalArgumentException("Invalid SAF document URI");
        }
        DocumentsContract.getDocumentId(uri);
        return uri;
    }

    private static void listManagedTrees(TermuxApiReceiver receiver, ContentResolver resolver, Intent intent) {
        ResultReturner.returnData(receiver, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                out.beginArray();
                for (UriPermission grant : resolver.getPersistedUriPermissions()) {
                    if (!grant.isReadPermission() || !DocumentsContract.isTreeUri(grant.getUri())) continue;
                    Uri uri = resolveTreeRoot(grant.getUri());
                    try (Cursor cursor = query(resolver, uri)) {
                        if (cursor.moveToFirst()) writeDocumentInfo(out, cursor, uri);
                    } catch (FileNotFoundException | SecurityException ignored) {
                        // The provider may have removed a directory without revoking its persisted grant.
                    }
                }
                out.endArray();
            }
        });
    }

    private static void createDocument(TermuxApiReceiver receiver, ContentResolver resolver, Intent intent, Uri parent) {
        String name = intent.getStringExtra("filename");
        if (name == null || name.isEmpty()) {
            ResultReturner.returnError(receiver, intent, "Missing SAF document name");
            return;
        }
        String mime = intent.getStringExtra("mimetype");
        ResultReturner.returnData(receiver, intent, out -> {
            Uri created = DocumentsContract.createDocument(resolver, parent,
                mime == null ? "application/octet-stream" : mime, name);
            if (created == null) throw new IOException("Document provider did not create the file");
            out.println(created);
        });
    }

    /** Long transfers run under the existing foreground service without an async broadcast. */
    public static void runTransfer(Context context, Intent intent, Runnable onWorkerFinished) {
        try {
            Uri uri = documentUri(intent, "uri", false);
            ContentResolver resolver = context.getApplicationContext().getContentResolver();
            CancellationSignal cancellation = new CancellationSignal();
            String method = intent.getStringExtra("safmethod");
            if ("readDocument".equals(method)) {
                ResultReturner.returnTransferData(intent, new ResultReturner.BinaryOutput() {
                    @Override
                    public void writeResult(OutputStream out) throws IOException {
                        try (AssetFileDescriptor asset = openDocument(resolver, uri, "r", cancellation);
                             InputStream input = asset.createInputStream()) {
                            copyDocument(input, out, cancellation);
                        }
                    }
                }, cancellation, onWorkerFinished);
            } else if ("writeDocument".equals(method)) {
                ResultReturner.returnTransferData(intent, new ResultReturner.WithInput() {
                    @Override
                    public void writeResult(PrintWriter unused) throws IOException {
                        try (AssetFileDescriptor asset = openDocument(resolver, uri, "rwt", cancellation);
                             OutputStream output = asset.createOutputStream()) {
                            copyDocument(in, output, cancellation);
                        }
                    }
                }, cancellation, onWorkerFinished);
            } else {
                throw new IllegalArgumentException("Unsupported SAF transfer");
            }
        } catch (IllegalArgumentException failure) {
            // The existing transport reports binary failures through status only.
            ResultReturner.returnTransferData(intent, out -> { throw new IOException(failure); }, onWorkerFinished);
        }
    }

    static void copyDocument(InputStream input, OutputStream output, CancellationSignal cancellation) throws IOException {
        cancellation.throwIfCanceled();
        FileUtils.copy(input, output, cancellation, null, null);
        cancellation.throwIfCanceled();
    }

    private static AssetFileDescriptor openDocument(ContentResolver resolver, Uri uri, String mode,
                                                    CancellationSignal providerOpen) throws IOException {
        AssetFileDescriptor asset = resolver.openAssetFileDescriptor(uri, mode, providerOpen);
        if (asset == null) throw new IOException("Document provider did not open the file");
        return asset;
    }

    private static void listDirectory(TermuxApiReceiver receiver, ContentResolver resolver, Intent intent, Uri parent) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent));
        ResultReturner.returnData(receiver, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                try (Cursor cursor = query(resolver, children)) {
                    int id = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID);
                    out.beginArray();
                    while (cursor.moveToNext()) {
                        Uri uri = DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(id));
                        writeDocumentInfo(out, cursor, uri);
                    }
                    out.endArray();
                }
            }
        });
    }

    private static void stat(TermuxApiReceiver receiver, ContentResolver resolver, Intent intent, Uri uri) {
        ResultReturner.returnData(receiver, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                try (Cursor cursor = query(resolver, uri)) {
                    if (!cursor.moveToFirst()) throw new FileNotFoundException("Document no longer exists");
                    writeDocumentInfo(out, cursor, uri);
                }
            }
        });
    }

    private static void removeDocument(TermuxApiReceiver receiver, ContentResolver resolver, Intent intent) {
        ResultReturner.returnData(receiver, intent, out -> {
            try {
                out.println(DocumentsContract.deleteDocument(resolver, documentUri(intent, "uri", false)) ? 0 : 1);
            } catch (FileNotFoundException | IllegalArgumentException | SecurityException exception) {
                out.println(2);
            }
        });
    }

    private static Cursor query(ContentResolver resolver, Uri uri) throws FileNotFoundException {
        Cursor cursor = resolver.query(uri, DOCUMENT_COLUMNS, null, null, null);
        if (cursor == null) throw new FileNotFoundException("Document provider returned no result");
        return cursor;
    }

    private static void writeDocumentInfo(JsonWriter out, Cursor cursor, Uri uri) throws IOException {
        out.beginObject();
        int name = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME);
        if (name >= 0) out.name("name").value(cursor.getString(name));
        int type = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE);
        String mime = type < 0 ? null : cursor.getString(type);
        if (type >= 0) out.name("type").value(mime);
        out.name("uri").value(uri.toString());
        int modified = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED);
        if (modified >= 0) out.name("last_modified").value(cursor.getLong(modified));
        int size = cursor.getColumnIndex(Document.COLUMN_SIZE);
        if (size >= 0 && mime != null && !Document.MIME_TYPE_DIR.equals(mime)) {
            out.name("length").value(cursor.getLong(size));
        }
        out.endObject();
    }
}
