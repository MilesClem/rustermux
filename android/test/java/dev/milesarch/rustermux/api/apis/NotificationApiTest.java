package dev.milesarch.rustermux.api.apis;

import android.app.Application;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.os.Bundle;

import dev.milesarch.rustermux.api.TermuxApiReceiver;
import dev.milesarch.rustermux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class NotificationApiTest {
    private static final String CONTENT = "dev.milesarch.rustermux.api.notification_content";

    @Test
    public void buildsPlatformNotificationWithChannelAndPlainTextOptions() {
        Application app = RuntimeEnvironment.getApplication();
        Intent options = new Intent().putExtra("title", "Build")
            .putExtra(CONTENT, "Finished")
            .putExtra("channel", "jobs")
            .putExtra("icon", "success")
            .putExtra("priority", "max")
            .putExtra("group", "downloads")
            .putExtra("ongoing", true)
            .putExtra("alert-once", true)
            .putExtra("sound", true)
            .putExtra("vibrate", new long[]{100})
            .putExtra("led-color", "f0f0f0");

        Notification notification = NotificationAPI.buildNotification(app, options, "artifact");

        assertEquals("termux-api:jobs", notification.getChannelId());
        assertEquals("Build", notification.extras.getCharSequence(Notification.EXTRA_TITLE));
        assertEquals("Finished", notification.extras.getCharSequence(Notification.EXTRA_TEXT));
        assertEquals("downloads", notification.getGroup());
        assertEquals(NotificationIcons.resolve("success"), notification.getSmallIcon().getResId());
        assertEquals(Notification.PRIORITY_MAX, notification.priority);
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_SHOW_WHEN));
        int flags = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_ONLY_ALERT_ONCE | Notification.FLAG_AUTO_CANCEL;
        assertEquals(flags, notification.flags & flags);
        assertNull(notification.sound);
        assertNull(notification.vibrate);
        assertEquals(0, notification.ledARGB);
    }

    @Test
    public void replyUsesPrivateMutableBroadcastAndPassesDataAsOneShellArgument() {
        Application app = RuntimeEnvironment.getApplication();
        String script = "printf '%s' \"$REPLY\"";
        Intent options = new Intent().putExtra(CONTENT, "Two\nlines")
            .putExtra("button_text_1", "Reply")
            .putExtra("button_action_1", script)
            .putExtra("button_text_2", "Open")
            .putExtra("button_action_2", "echo open");
        Notification first = NotificationAPI.buildNotification(app, options, "one");
        Notification second = NotificationAPI.buildNotification(app, options, "two");
        assertEquals("Two\nlines", first.extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        assertEquals(2, first.actions.length);
        assertTrue(first.actions[1].actionIntent.isImmutable());

        PendingIntent pending = first.actions[0].actionIntent;
        Intent replyIntent = new Intent(shadowOf(pending).getSavedIntent());
        assertTrue(shadowOf(pending).isBroadcast());
        assertFalse(pending.isImmutable());
        assertFalse(pending.equals(second.actions[0].actionIntent));
        assertEquals(TermuxApiReceiver.class.getName(), replyIntent.getComponent().getClassName());
        assertEquals(NotificationAPI.ACTION_NOTIFICATION_REPLY, replyIntent.getAction());

        RemoteInput[] remoteInputs = first.actions[0].getRemoteInputs();
        assertEquals(1, remoteInputs.length);
        assertEquals("Reply", remoteInputs[0].getLabel());
        String reply = "a value with quotes \"雪\"\nand a newline";
        Bundle replyData = new Bundle();
        replyData.putCharSequence(remoteInputs[0].getResultKey(), reply);
        RemoteInput.addResultsToIntent(remoteInputs, replyIntent, replyData);
        NotificationAPI.onReceiveReplyToNotification(app, replyIntent);

        Intent service = shadowOf(app).getNextStartedService();
        assertEquals(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, service.getAction());
        assertTrue(service.getBooleanExtra(TERMUX_SERVICE.EXTRA_BACKGROUND, false));
        assertArrayEquals(new String[]{"-c", "REPLY=$1\nshift\n" + script, "termux-notification-reply", reply},
            service.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS));
    }
}
