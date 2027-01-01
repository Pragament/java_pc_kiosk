package com.labcontrol.cli;

import com.labcontrol.engine.ManagedClass;
import com.labcontrol.engine.StudentDoor;

import javax.swing.*;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;

public final class StudentKioskWindow {
    private final OneWindow only;
    private final StudentDoor kiosk;
    private final JFrame window = new JFrame("Lab Control Student Kiosk");
    private final JLabel status = new JLabel("No active class");
    private final Font usualFont = status.getFont();
    private final JRadioButton withPin = new JRadioButton("Class PIN", true);
    private final JRadioButton withPassword = new JRadioButton("My password");
    private final JRadioButton newPassword = new JRadioButton("Set my password");
    private final JPanel fields = new JPanel(new GridLayout(0, 2, 8, 8));
    private final JTextField admission = new JTextField(20);
    private final JTextField phone = new JTextField(20);
    private final JPasswordField classPin = new JPasswordField(20);
    private final JPasswordField password = new JPasswordField(20);
    private final JPasswordField repeat = new JPasswordField(20);
    private final JButton join = new JButton("Sign in");

    public StudentKioskWindow(OneWindow only, StudentDoor kiosk) {
        this.only = only;
        this.kiosk = kiosk;
    }

    public void show() {
        JPanel form = new JPanel(new BorderLayout(8, 8));
        form.setBorder(BorderFactory.createEmptyBorder(12, 16, 12, 16));
        JPanel methods = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        ButtonGroup group = new ButtonGroup();
        for (JRadioButton method : new JRadioButton[] {withPin, withPassword, newPassword}) {
            group.add(method);
            methods.add(method);
            method.addActionListener(event -> showFields());
        }
        form.add(methods, BorderLayout.NORTH);
        form.add(fields, BorderLayout.CENTER);
        JPanel bottom = new JPanel(new BorderLayout(8, 8));
        bottom.add(join, BorderLayout.WEST);
        bottom.add(status, BorderLayout.CENTER);
        form.add(bottom, BorderLayout.SOUTH);
        window.getRootPane().setDefaultButton(join);
        showFields();
        JPanel number = new JPanel(new GridLayout(0, 2, 8, 8));
        number.setBorder(BorderFactory.createEmptyBorder(16, 16, 16, 16));
        number.add(new JLabel("Number of this PC"));
        number.add(pcNumber);
        number.add(register);
        number.add(registerStatus);
        pages.add(form, "join");
        pages.add(number, "number");
        window.add(pages);
        register.addActionListener(event -> registerPc());
        showPage();
        window.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        window.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent event) {
                // Windows 11 hides new tray icons, so the window stays on the taskbar.
                window.setState(Frame.ICONIFIED);
            }
        });
        join.addActionListener(event -> signIn());
        installTray();
        new Timer(1000, event -> {
            showPage();
            if (only.isAskedToShow()) bringBack();
            String current = currentStatus();
            if (!current.equals(lastStatus)) {
                lastStatus = current;
                setStatus(current);
                join.setEnabled(current.equals("No active class"));
                if (tray != null) tray.setToolTip("Lab Control - " + current);
            }
        }).start();
        fitWindow();
        window.setLocationRelativeTo(null);
        window.setVisible(true);
        bringBack();
    }

    private final JPanel pages = new JPanel(new CardLayout());
    private final JTextField pcNumber = new JTextField(20);
    private final JButton register = new JButton("Save number");
    private final JLabel registerStatus = new JLabel("For example 2. Ask your teacher.");

    /** Without a number the PC cannot join a class, so the window asks for it first. */
    private void showPage() {
        boolean needsNumber = kiosk.needsPcNumber();
        ((CardLayout) pages.getLayout()).show(pages, needsNumber ? "number" : "join");
        window.setTitle(needsNumber ? "Lab Control Student Kiosk"
                : "Lab Control Student Kiosk - PC " + kiosk.pcName());
    }

    private void registerPc() {
        String number = pcNumber.getText().strip();
        register.setEnabled(false);
        registerStatus.setText("Saving...");
        Thread worker = new Thread(() -> {
            String result;
            try {
                result = "This is PC " + kiosk.registerPc(number) + ".";
            } catch (IOException e) {
                result = e.getMessage();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                result = "Stopped.";
            }
            String message = result;
            SwingUtilities.invokeLater(() -> {
                registerStatus.setText("<html>" + message + "</html>");
                register.setEnabled(true);
                showPage();
            });
        }, "PcRegistration");
        worker.setDaemon(true);
        worker.start();
    }

    private TrayIcon tray;
    private String lastStatus = "No active class";

    private void installTray() {
        if (!SystemTray.isSupported()) return;
        BufferedImage icon = new BufferedImage(24, 24, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = icon.createGraphics();
        graphics.setColor(new Color(21, 91, 82));
        graphics.fillRoundRect(0, 0, 24, 24, 6, 6);
        graphics.setColor(Color.WHITE);
        graphics.drawString("LC", 4, 16);
        graphics.dispose();
        TrayIcon candidate = new TrayIcon(icon, "Lab Control - No active class");
        candidate.setImageAutoSize(true);
        candidate.addActionListener(event -> SwingUtilities.invokeLater(this::bringBack));
        try {
            SystemTray.getSystemTray().add(candidate);
            tray = candidate;
        } catch (AWTException ignored) {
            // The taskbar remains available if Windows cannot show a tray icon.
        }
    }

    private void bringBack() {
        window.setState(Frame.NORMAL);
        // Windows does not let a program in the background simply take the front.
        window.setAlwaysOnTop(true);
        window.toFront();
        window.setAlwaysOnTop(false);
    }

    /** Shows the fields of the chosen way to sign in: the same ones as in LevelUp. */
    private void showFields() {
        fields.removeAll();
        addField("Admission number", admission);
        if (!withPassword.isSelected()) {
            addField("Registered phone number", phone);
            addField("Class PIN (6 digits from your teacher)", classPin);
        }
        if (!withPin.isSelected()) addField(newPassword.isSelected() ? "New password" : "Password", password);
        if (newPassword.isSelected()) addField("New password again", repeat);
        fields.revalidate();
        fields.repaint();
        if (window.isVisible()) fitWindow();
    }

    /** Wide enough for the status text, also with a long name. */
    private void fitWindow() {
        window.pack();
        window.setSize(Math.max(760, window.getWidth()), window.getHeight());
    }

    private void addField(String text, JTextField field) {
        JLabel label = new JLabel(text);
        label.setLabelFor(field);
        fields.add(label);
        fields.add(field);
    }

    private void clearSecrets() {
        for (JTextField field : new JTextField[] {phone, classPin, password, repeat}) field.setText("");
    }

    private void signIn() {
        String number = admission.getText(), phoneNumber = phone.getText();
        String pin = new String(classPin.getPassword()), secret = new String(password.getPassword());
        boolean byPassword = withPassword.isSelected(), setPassword = newPassword.isSelected();
        if (setPassword && !secret.equals(new String(repeat.getPassword()))) {
            setStatus("The two passwords are not the same.");
            return;
        }
        join.setEnabled(false);
        setStatus("Signing in...");
        Thread worker = new Thread(() -> {
            String result = null;
            try {
                StudentDoor.Details details = new StudentDoor.Details(byPassword ? StudentDoor.Way.PASSWORD
                        : setPassword ? StudentDoor.Way.NEW_PASSWORD : StudentDoor.Way.CLASS_PIN, number, phoneNumber, pin, secret);
                List<ManagedClass.OpenClass> open = kiosk.signIn(details, null);
                if (!open.isEmpty()) {
                    String chosen = chooseClass(open);
                    if (chosen == null) result = "Not joined. Sign in again to choose a class.";
                    else if (!kiosk.signIn(details, chosen).isEmpty()) result = "This class is not open any more.";
                }
            } catch (IOException e) {
                result = e.getMessage();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                result = "Sign-in stopped.";
            }
            String message = result;
            SwingUtilities.invokeLater(() -> {
                boolean joined = kiosk.studentName() != null;
                if (joined) {
                    clearSecrets();
                    withPin.setSelected(true);
                    showFields();
                }
                setStatus(message == null ? currentStatus() : message);
                join.setEnabled(!joined);
            });
        }, "StudentSignIn");
        worker.setDaemon(true);
        worker.start();
    }

    private String chooseClass(List<ManagedClass.OpenClass> open) throws InterruptedException {
        ManagedClass.OpenClass[] chosen = new ManagedClass.OpenClass[1];
        try {
            SwingUtilities.invokeAndWait(() -> chosen[0] = (ManagedClass.OpenClass) JOptionPane.showInputDialog(window,
                    "Which class are you in?", "Choose your class", JOptionPane.QUESTION_MESSAGE, null,
                    open.toArray(), open.get(0)));
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new IllegalStateException(e);
        }
        return chosen[0] == null ? null : chosen[0].code();
    }

    private void setStatus(String text) {
        status.setText(text);
        status.setFont(readable(text, usualFont));
    }

    /** Windows shows boxes for Hindi or Telugu if Java's usual font has no such letters. Nirmala UI comes with Windows. */
    static Font readable(String text, Font usual) {
        if (usual == null || usual.canDisplayUpTo(text) < 0) return usual;
        Font indian = new Font("Nirmala UI", usual.getStyle(), usual.getSize());
        return indian.canDisplayUpTo(text) < 0 ? indian : usual;
    }

    private String currentStatus() {
        String name = kiosk.studentName();
        return (name == null ? "" : name + ": ") + kiosk.status();
    }
}
