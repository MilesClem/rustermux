package dev.milesarch.rustermux.app.api.file;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.net.Uri;

import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest;
import dev.milesarch.rustermux.shared.termux.TermuxConstants;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class IncomingShareTest {

    @Test
    public void testIsSharedTextAnUrl() {
        List<String> validUrls = new ArrayList<>();
        validUrls.add("http://example.com");
        validUrls.add("https://example.com");
        validUrls.add("https://example.com/path/parameter=foo");
        validUrls.add("magnet:?xt=urn:btih:d540fc48eb12f2833163eed6421d449dd8f1ce1f&dn=Ubuntu+desktop+19.04+%2864bit%29&tr=udp%3A%2F%2Ftracker.openbittorrent.com%3A80&tr=udp%3A%2F%2Ftracker.publicbt.com%3A80&tr=udp%3A%2F%2Ftracker.ccc.de%3A80");
        for (String url : validUrls) {
            Assert.assertTrue(IncomingShare.isUrl(url));
        }

        List<String> invalidUrls = new ArrayList<>();
        invalidUrls.add("a test with example.com");
        invalidUrls.add("");
        invalidUrls.add(null);
        for (String url : invalidUrls) {
            Assert.assertFalse(IncomingShare.isUrl(url));
        }
    }

    @Test
    public void acceptsSendAndViewContentUris() {
        Uri item = Uri.parse("content://provider/document/entry");
        Intent send = new Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, item);
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(item, "image/png");

        Assert.assertEquals(item, IncomingShare.parse(send).uri());
        Assert.assertEquals(item, IncomingShare.parse(view).uri());
    }

    @Test
    public void rejectsUnsupportedActionsAndUnusableUriSchemes() {
        Uri file = Uri.parse("file:///documents/attachment.txt");
        Assert.assertThrows(IllegalArgumentException.class,
            () -> IncomingShare.parse(new Intent(Intent.ACTION_VIEW, file)));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> IncomingShare.parse(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, file).putExtra(Intent.EXTRA_TEXT, "backup text")));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> IncomingShare.parse(new Intent(Intent.ACTION_EDIT, Uri.parse("content://provider/item"))));
        Assert.assertThrows(IllegalArgumentException.class,
            () -> IncomingShare.parse(new Intent(Intent.ACTION_VIEW, Uri.parse("content:/no-authority"))));
    }

    @Test
    public void keepsExplicitTextAndBoundsItsConversion() {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "text with spaces").putExtra(Intent.EXTRA_SUBJECT, "A title");
        IncomingShare.Payload share = IncomingShare.parse(send);
        Assert.assertEquals("text with spaces", share.text());
        Assert.assertEquals("A title", share.suggestedName());
        Assert.assertNull(share.uri());

        send.putExtra(Intent.EXTRA_TEXT, "a".repeat(1024 * 1024 + 1));
        Assert.assertThrows(IllegalArgumentException.class, () -> IncomingShare.parse(send));
        Assert.assertFalse(IncomingShare.isUrl("https://example.com/" + "a".repeat(8192)));
    }

    @Test
    public void noHostAndMissingGrantFailClosed() {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("content://provider/item"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Assert.assertThrows(SecurityException.class, () -> IncomingShare.fromActivity(null));
        try (var controller = Robolectric.buildActivity(UnprivilegedShareTarget.class, intent).create()) {
            Assert.assertThrows(SecurityException.class, () -> IncomingShare.fromActivity(controller.get()));
        }
    }

    public static class UnprivilegedShareTarget extends Activity {
        @Override
        public int checkUriPermission(Uri uri, int pid, int uid, int modeFlags) {
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        }

        @Override
        public int getLaunchedFromUid() {
            return -1;
        }
    }

    @Test
    public void hookPreparesOneUnchangedArgumentWithoutOpeningAService() {
        String text = "magnet:?xt=urn:btih:1234&dn=雪 'quotes' \\ whitespace";
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_TITLE, "Download title");
        try (var controller = Robolectric.buildActivity(Activity.class, send).create()) {
            var activity = controller.get();
            IncomingShare share = IncomingShare.fromActivity(activity);
            Assert.assertEquals("Download title.txt", share.suggestedName());
            ExecutionRequest hook = share.prepareUrlHook();
            Assert.assertEquals(ExecutionRequest.Interaction.PTY, hook.interaction);
            Assert.assertEquals(ExecutionRequest.Environment.USERLAND, hook.profile);
            Assert.assertEquals(ExecutionRequest.Privilege.APPLICATION, hook.privilege);
            Assert.assertEquals(TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-url-opener", hook.executable);
            Assert.assertEquals(List.of(text), hook.arguments);
            Assert.assertNull(org.robolectric.Shadows.shadowOf(activity).getNextStartedService());
            activity.finish();
            Assert.assertThrows(SecurityException.class, () -> IncomingShare.fromActivity(activity));
        }
    }

}
