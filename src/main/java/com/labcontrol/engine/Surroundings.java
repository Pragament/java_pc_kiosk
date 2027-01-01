package com.labcontrol.engine;

/** What the kiosk sees of the PC: only its own account, or, as a service of the system, the whole PC. */
interface Surroundings {
    /** Programs the kiosk may close. */
    boolean watches(ProcessHandle process);

    /** Programs that count as used by the person at the screen. */
    boolean counts(ProcessHandle process);

    /** The process id of the window in front, 0 if there is none. */
    long inFront();

    /** Why the window in front is not known, or null if it is. */
    String inFrontUnavailable();

    /** The browser extension may reach this kiosk. */
    boolean isAtScreen();

    /** The same for one caller of the bridge, known by its port. */
    boolean isAtScreen(int callerPort);

    /** The kiosk that runs in the account of the student. */
    final class OwnAccount implements Surroundings {
        private final String user = ProcessHandle.current().info().user().orElse("");

        @Override public boolean watches(ProcessHandle process) {
            return !user.isBlank() && user.equalsIgnoreCase(process.info().user().orElse(""));
        }

        @Override public boolean counts(ProcessHandle process) { return true; }

        @Override public long inFront() {
            return AppControl.isWindows() ? WindowsForeground.processId() : X11Foreground.processId();
        }

        @Override public String inFrontUnavailable() { return AppControl.timeInFrontUnavailable(); }

        @Override public boolean isAtScreen() { return WindowsSession.isAtScreen(); }

        @Override public boolean isAtScreen(int callerPort) { return true; }
    }
}
