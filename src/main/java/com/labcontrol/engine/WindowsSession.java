package com.labcontrol.engine;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.util.ArrayList;
import java.util.List;

/** Windows runs its own services in session 0. People's programs always run in a higher one. */
final class WindowsSession {
    private WindowsSession() {}

    private interface Kernel32 extends StdCallLibrary {
        boolean ProcessIdToSessionId(int processId, IntByReference sessionId);
    }

    private static final class Holder {
        static final Kernel32 API = Native.load("kernel32", Kernel32.class);
    }

    private interface Wtsapi32 extends StdCallLibrary {
        boolean WTSQuerySessionInformationW(Pointer server, int sessionId, int what, PointerByReference answer,
                                            IntByReference bytes);
        boolean WTSEnumerateSessionsW(Pointer server, int reserved, int version, PointerByReference sessions,
                                      IntByReference count);
        void WTSFreeMemory(Pointer memory);
    }

    private static final class Sessions {
        static final Wtsapi32 API = Native.load("wtsapi32", Wtsapi32.class);
    }

    private interface Connections extends StdCallLibrary {
        int GetExtendedTcpTable(Pointer table, IntByReference size, boolean sorted, int family, int kind, int reserved);
    }

    private static final class Network {
        static final Connections API = Native.load("iphlpapi", Connections.class);
    }

    private static final int THIS_SESSION = -1, CONNECT_STATE = 8, DISCONNECTED = 4;
    private static final int ACTIVE = 0, USER_NAME = 5, SESSION_INFO = 24;
    /** Where the time of the sign-in stands in the answer to SESSION_INFO. */
    private static final int LOGON_TIME = 200;
    private static final int IPV4 = 2, WITH_PROCESS = 5;

    /** The people whose desktop is on a screen now. After "Switch user" the first one is not in it. */
    static List<Screens.Person> active() {
        List<Screens.Person> people = new ArrayList<>();
        try {
            PointerByReference answer = new PointerByReference();
            IntByReference count = new IntByReference();
            if (!Sessions.API.WTSEnumerateSessionsW(null, 0, 1, answer, count)) return people;
            try {
                // One entry: the number, a pointer to the name, the state.
                int pointer = Native.POINTER_SIZE, entry = pointer * 3;
                for (int i = 0; i < count.getValue(); i++) {
                    int session = answer.getValue().getInt((long) i * entry);
                    if (session == 0 || answer.getValue().getInt((long) i * entry + 2L * pointer) != ACTIVE) continue;
                    String user = ask(session, USER_NAME, 2, memory -> memory.getWideString(0));
                    Long since = ask(session, SESSION_INFO, LOGON_TIME + 8, memory -> memory.getLong(LOGON_TIME));
                    if (user != null && !user.isBlank()) people.add(new Screens.Person(session + " " + since, session, user));
                }
            } finally {
                Sessions.API.WTSFreeMemory(answer.getValue());
            }
        } catch (LinkageError | RuntimeException e) {
            System.err.println("Windows did not say who is signed in.");
        }
        return people;
    }

    private static <T> T ask(int session, int what, int atLeast, java.util.function.Function<Pointer, T> read) {
        PointerByReference answer = new PointerByReference();
        IntByReference bytes = new IntByReference();
        if (!Sessions.API.WTSQuerySessionInformationW(null, session, what, answer, bytes)) return null;
        try {
            return bytes.getValue() < atLeast ? null : read.apply(answer.getValue());
        } finally {
            Sessions.API.WTSFreeMemory(answer.getValue());
        }
    }

    /** The session of the program that owns this connection on the PC itself, 0 if it is not known. */
    static long ofConnection(int from, int to) {
        try {
            IntByReference size = new IntByReference(64 * 1024);
            for (int attempt = 0; attempt < 4; attempt++) {
                Memory table = new Memory(size.getValue());
                int result = Network.API.GetExtendedTcpTable(table, size, false, IPV4, WITH_PROCESS, 0);
                if (result == 122) continue;   // more connections than room; size now says how much is needed
                if (result != 0) return 0;
                // One entry: state, own address, own port, other address, other port, process.
                for (int i = 0, entry = 4; i < table.getInt(0); i++, entry += 24) {
                    if (port(table.getInt(entry + 8)) != from || port(table.getInt(entry + 16)) != to) continue;
                    IntByReference session = new IntByReference();
                    return Holder.API.ProcessIdToSessionId(table.getInt(entry + 20), session) ? session.getValue() : 0;
                }
                return 0;
            }
        } catch (LinkageError | RuntimeException e) {
            // The caller then counts as not known.
        }
        return 0;
    }

    /** Windows keeps a port with its two bytes the other way round. */
    static int port(int value) { return (value & 0xFF) << 8 | value >> 8 & 0xFF; }

    /** False after "Switch user", while another account is in front. True if Windows cannot be asked. */
    static boolean isAtScreen() {
        if (!AppControl.isWindows() || isService(ProcessHandle.current())) return true;
        try {
            PointerByReference answer = new PointerByReference();
            if (!Sessions.API.WTSQuerySessionInformationW(null, THIS_SESSION, CONNECT_STATE, answer,
                    new IntByReference())) return true;
            try {
                return answer.getValue().getInt(0) != DISCONNECTED;
            } finally {
                Sessions.API.WTSFreeMemory(answer.getValue());
            }
        } catch (LinkageError | RuntimeException e) {
            return true;
        }
    }

    /** False also for a program that has already ended, and if Windows cannot be asked. */
    static boolean isService(ProcessHandle process) {
        try {
            IntByReference session = new IntByReference();
            return Holder.API.ProcessIdToSessionId((int) process.pid(), session) && session.getValue() == 0;
        } catch (LinkageError e) {
            // Some locked-down PCs do not let JNA load. Monitoring must go on.
            return false;
        }
    }
}
