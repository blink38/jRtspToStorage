package org.jrtsptostorage.it.support;

/**
 * TEST-ONLY WORKAROUND for a production bug (see {@code VirtualThreadPinningIT}): each recorded camera pins two
 * virtual-thread carriers for good on JDK 21 ({@code CameraSupervisor.sleepPoll} waits inside {@code synchronized},
 * and Jaffree's {@code synchronized ProcessHandler.execute()} blocks in {@code Process.waitFor()}). With
 * {@code cameras >= nproc / 2} every carrier is pinned and the other virtual threads (uploads, scanner, buffer
 * manager, alert e-mails, retention, recovery) never run. Raising the scheduler parallelism keeps free carriers.
 *
 * <p>Must run before the first virtual thread of the JVM is created; disable with
 * {@code -Dit.vthread-workaround=false} to reproduce the bug.
 */
public final class VirtualThreadPinningWorkaround {

    public static final boolean ENABLED = !"false".equals(System.getProperty("it.vthread-workaround"));

    static {
        if (ENABLED && System.getProperty("jdk.virtualThreadScheduler.parallelism") == null) {
            System.setProperty("jdk.virtualThreadScheduler.parallelism", "64");
        }
    }

    private VirtualThreadPinningWorkaround() {
    }

    /** Triggers the static initialisation (idempotent). */
    public static void apply() {
        // static initializer does the work
    }
}
