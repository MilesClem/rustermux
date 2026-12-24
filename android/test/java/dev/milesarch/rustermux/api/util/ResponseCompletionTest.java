package dev.milesarch.rustermux.api.util;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class ResponseCompletionTest {
    @Test
    public void deadlineReportsFailureWhileWorkerStillOwnsResources() {
        List<String> events = new ArrayList<>();
        ResultReturner.ResponseCompletion completion = new ResultReturner.ResponseCompletion(
            status -> events.add("result " + status), () -> events.add("released"));

        completion.deadlineExpired();
        assertEquals(List.of("result 1"), events);

        completion.workerExited(0);
        completion.workerExited(0);
        assertEquals(List.of("result 1", "released"), events);
    }

    @Test
    public void workerExitCompletesBothLifetimesBeforeLateDeadline() {
        List<String> events = new ArrayList<>();
        ResultReturner.ResponseCompletion completion = new ResultReturner.ResponseCompletion(
            status -> events.add("result " + status), () -> events.add("released"));

        completion.workerExited(0);
        completion.deadlineExpired();
        assertEquals(List.of("result 0", "released"), events);
    }

    @Test
    public void resultCallbackCrashDoesNotHoldTheWorkerBudget() {
        List<String> events = new ArrayList<>();
        ResultReturner.ResponseCompletion completion = new ResultReturner.ResponseCompletion(
            status -> { throw new IllegalStateException("completion failed"); }, () -> events.add("released"));

        assertThrows(IllegalStateException.class, () -> completion.workerExited(0));
        assertEquals(List.of("released"), events);
    }
}
