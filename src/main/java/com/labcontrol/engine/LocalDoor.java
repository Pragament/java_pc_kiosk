package com.labcontrol.engine;

import com.labcontrol.service.StudentSignIn;
import com.labcontrol.service.SupabaseService;

import java.io.IOException;
import java.util.List;

/** The kiosk in the same program. */
public final class LocalDoor implements StudentDoor {
    private final SupabaseService service = SupabaseService.shared();
    private final ManagedClass kiosk;

    public LocalDoor() { this(new ManagedClass()); }

    LocalDoor(ManagedClass kiosk) { this.kiosk = kiosk; }

    @Override public boolean needsPcNumber() { return service.needsPcNumber(); }

    @Override public String pcName() { return service.computerName(); }

    @Override public String registerPc(String number) throws IOException, InterruptedException { return service.registerPc(number); }

    @Override public String studentName() { return kiosk.studentName(); }

    @Override public String status() { return kiosk.sessionStatus(); }

    @Override
    public List<ManagedClass.OpenClass> signIn(Details details, String classCode) throws IOException, InterruptedException {
        StudentSignIn student = new StudentSignIn(service);
        String token = switch (details.way()) {
            case PASSWORD -> student.withPassword(details.admission(), details.password());
            case NEW_PASSWORD -> student.setPassword(details.admission(), details.phone(), details.classPin(), details.password());
            case CLASS_PIN -> student.withClassPin(details.admission(), details.phone(), details.classPin());
        };
        try {
            return kiosk.joinSignedIn(token, classCode);
        } finally {
            student.end(token);
        }
    }
}
