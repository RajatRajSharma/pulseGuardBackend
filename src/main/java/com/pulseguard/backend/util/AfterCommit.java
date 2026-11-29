package com.pulseguard.backend.util;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Runs an action only after the current database transaction has committed. */
public final class AfterCommit {

    private AfterCommit() {}

    /**
     * Use this to clear a cache after a change. Clearing BEFORE the commit leaves a gap in which another
     * request can read the old row from the database and put it back into the cache.
     */
    public static void run(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();   // no transaction running: nothing to wait for
        }
    }
}
