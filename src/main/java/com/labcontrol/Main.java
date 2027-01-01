package com.labcontrol;

import com.fasterxml.jackson.databind.JsonNode;
import com.labcontrol.cli.CommandLineApp;
import com.labcontrol.engine.KioskService;
import com.labcontrol.engine.LocalDoor;
import com.labcontrol.engine.ProcessMonitor;
import com.labcontrol.engine.ServiceDoor;
import com.labcontrol.cli.OneWindow;
import com.labcontrol.cli.StudentKioskWindow;
import com.labcontrol.model.Policy;
import com.labcontrol.service.KioskFolder;
import com.labcontrol.service.PolicyManager;
import com.labcontrol.service.SupabaseService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public class Main {
    /** Used by the setup: gives this PC its number and says what happened. */
    private static int register(String number) {
        try {
            System.out.println("Registered. This is PC " + SupabaseService.shared().registerPc(number) + ".");
            return 0;
        } catch (IOException e) {
            System.out.println(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }

    /** Used by the setup: says which class a code belongs to, without joining it. */
    private static int checkClass(String code) {
        try {
            JsonNode answer = SupabaseService.shared().control("kiosk_join_pc", Map.of("p_class", code.trim().toUpperCase(java.util.Locale.ROOT), "p_join", false));
            System.out.println(answer.hasNonNull("error") ? answer.path("error").asText()
                    : "Class: " + answer.path("class_name").asText());
            return answer.hasNonNull("class_name") ? 0 : 1;
        } catch (IOException e) {
            System.out.println(e.getMessage().endsWith("HTTP 404")
                    ? "The server does not know the silent mode yet. The newest SQL file must be run there first." : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }

    /** The kiosk itself, started by the system and not by the student. */
    private static int service() {
        try {
            Path own = KioskFolder.privateFolder();
            Files.createDirectories(own);
            // Students can write to the system's temporary folder, so nothing is loaded from there.
            System.setProperty("jna.tmpdir", own.toString());
            SupabaseService.runAsService();
            new KioskService().run();
        } catch (IOException e) {
            System.err.println(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }

    /** The part in the student's session: the window, or in silent mode nothing to see. */
    private static int session() throws InterruptedException {
        OneWindow only = OneWindow.open(OneWindow.folder());
        if (only == null) return 0;
        String pairing = KioskFolder.pairingCode();
        if (pairing == null) {
            System.err.println("The pairing code is missing. An administrator must run the setup.");
            return 1;
        }
        ServiceDoor door = new ServiceDoor(pairing);
        boolean shown = false;
        while (true) {
            if (door.report() && !shown && !door.isSilent()) {
                shown = true;
                javax.swing.SwingUtilities.invokeLater(() -> new StudentKioskWindow(only, door).show());
            }
            Thread.sleep(2000);
        }
    }

    public static void main(String[] args) throws InterruptedException {
        if (args.length > 0 && args[0].equalsIgnoreCase("--service")) System.exit(service());
        if (args.length > 0 && args[0].equalsIgnoreCase("--session")) System.exit(session());
        if (args.length > 1 && args[0].equalsIgnoreCase("--check-class")) System.exit(checkClass(args[1]));
        if (args.length > 0 && args[0].equalsIgnoreCase("--student")) {
            OneWindow only = OneWindow.open(OneWindow.folder());
            if (only == null) {
                System.out.println("The student kiosk is already running. Its window comes back.");
                return;
            }
            javax.swing.SwingUtilities.invokeLater(() -> new StudentKioskWindow(only, new LocalDoor()).show());
            return;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("--register")) {
            System.exit(register(args.length > 1 ? String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length)) : ""));
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("--cli")) {
            new CommandLineApp().start();
            return;
        }

        System.out.println("Lab Control Student Agent Starting Background Service...");
        PolicyManager pm = new PolicyManager();
        Policy policy = pm.load();

        System.out.println("Loaded Policy Mode: " + policy.mode);
        System.out.println("Blocked Apps: " + policy.blockedApps);

        ProcessMonitor monitor = new ProcessMonitor();
        if (!monitor.start(policy)) System.exit(1);

        System.out.println("Process monitoring active in background.");

        try {
            while (true) {
                Thread.sleep(10000);
            }
        } catch (InterruptedException e) {
            System.out.println("Student Agent background thread interrupted.");
        }
    }
}
