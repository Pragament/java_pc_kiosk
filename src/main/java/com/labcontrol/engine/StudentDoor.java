package com.labcontrol.engine;

import java.io.IOException;
import java.util.List;

/** What the student's window needs from the kiosk. The kiosk runs in the same program, or as a service of the system. */
public interface StudentDoor {
    enum Way { CLASS_PIN, PASSWORD, NEW_PASSWORD }

    /** What the student typed. It is never saved or logged. */
    record Details(Way way, String admission, String phone, String classPin, String password) {
        @Override public String toString() { return "Details of a sign-in"; }
    }

    boolean needsPcNumber();

    String pcName();

    /** Returns the number as saved. */
    String registerPc(String number) throws IOException, InterruptedException;

    /** The name of the student in the class, or null. */
    String studentName();

    String status();

    /** Joins the open class. If several are open and none was chosen, returns them instead. */
    List<ManagedClass.OpenClass> signIn(Details details, String classCode) throws IOException, InterruptedException;
}
