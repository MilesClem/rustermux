package dev.milesarch.rustermux.app;

import dev.milesarch.rustermux.shared.shell.command.ExecutionRequest.Environment;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SessionLaunchRequestsTest {
    @Test
    public void newServiceHasNoImplicitRequests() {
        SessionLaunchRequests launch = new SessionLaunchRequests(1);
        assertEquals(0, launch.size());
        assertNull(launch.poll(false));
        assertNull(launch.poll(true));
    }

    @Test
    public void nativeShellBypassesBlockedUserland() {
        SessionLaunchRequests launch = new SessionLaunchRequests(4);
        launch.add(Environment.USERLAND);
        launch.add(Environment.ANDROID);
        launch.add(Environment.USERLAND);
        launch.add(Environment.ANDROID);

        assertEquals(Environment.ANDROID, launch.poll(false));
        assertEquals(Environment.ANDROID, launch.poll(false));
        assertNull(launch.poll(false));
        assertEquals(Environment.USERLAND, launch.poll(true));
        assertEquals(Environment.USERLAND, launch.poll(true));
        assertNull(launch.poll(true));
    }

    @Test
    public void failureDropsOnlyUserlandAndCancellationEmptiesTheQueue() {
        SessionLaunchRequests launch = new SessionLaunchRequests(3);
        launch.add(Environment.USERLAND);
        launch.add(Environment.ANDROID);
        launch.add(Environment.USERLAND);
        assertEquals(2, launch.bootstrapFailed());
        assertEquals(1, launch.size());
        assertEquals(Environment.ANDROID, launch.poll(false));

        launch.add(Environment.USERLAND);
        launch.clear();
        assertEquals(0, launch.size());
        assertNull(launch.poll(true));
    }

    @Test
    public void pendingRequestsHaveABoundedAdmissionLimit() {
        SessionLaunchRequests launch = new SessionLaunchRequests(2);
        assertTrue(launch.add(Environment.USERLAND));
        assertTrue(launch.add(Environment.USERLAND));
        assertFalse(launch.add(Environment.ANDROID));
        assertEquals(Environment.USERLAND, launch.poll(true));
        assertTrue(launch.add(Environment.ANDROID));
        assertEquals(2, launch.size());
    }
}
