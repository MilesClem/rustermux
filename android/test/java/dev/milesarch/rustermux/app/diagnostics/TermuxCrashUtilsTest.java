package dev.milesarch.rustermux.app.diagnostics;

import android.Manifest;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;

import dev.milesarch.rustermux.shared.termux.crash.TermuxCrashUtils;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class TermuxCrashUtilsTest {
    @Test
    public void notificationRequiresPermissionAndHasNoViewerOrDetails() {
        Application app = RuntimeEnvironment.getApplication();
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS);
        TermuxCrashUtils.showFailure(app, "Install failed", "private diagnostic", new Exception("private cause"));
        assertEquals(0, manager.getActiveNotifications().length);

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        TermuxCrashUtils.showFailure(app, "Install failed", "private diagnostic", new Exception("private cause"));
        var notifications = manager.getActiveNotifications();
        assertEquals(1, notifications.length);
        Notification notification = notifications[0].getNotification();
        assertEquals("Install failed", notification.extras.getCharSequence(Notification.EXTRA_TITLE));
        assertNull(notification.extras.getCharSequence(Notification.EXTRA_TEXT));
        assertNull(notification.contentIntent);
    }

    @Test
    public void privateCrashRecordKeepsItsRetentionLimit() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        File record = new File(app.getFilesDir(), "diagnostic-crash.txt");
        Files.write(record.toPath(), "local crash record".getBytes(StandardCharsets.UTF_8));
        assertEquals("local crash record", TermuxCrashUtils.readLastCrash(app));
        assertTrue(record.setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(15)));
        assertNull(TermuxCrashUtils.readLastCrash(app));
        assertFalse(record.exists());
    }
}
