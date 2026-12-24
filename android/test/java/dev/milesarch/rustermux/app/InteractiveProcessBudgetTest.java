package dev.milesarch.rustermux.app;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class InteractiveProcessBudgetTest {
    @Test
    public void dismissedSessionKeepsItsSlotUntilTheProcessOwnerCompletesCleanup() {
        InteractiveProcessBudget budget = new InteractiveProcessBudget(1);
        InteractiveProcessBudget.Lease owner = budget.tryAcquire();
        assertNotNull(owner);
        assertFalse(budget.isIdle());
        assertNull(budget.tryAcquire());

        owner.close();
        owner.close();
        assertTrue(budget.isIdle());
        InteractiveProcessBudget.Lease nextOwner = budget.tryAcquire();
        assertNotNull(nextOwner);
        assertNull(budget.tryAcquire());
        nextOwner.close();
        assertTrue(budget.isIdle());
    }
}
