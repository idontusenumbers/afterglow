package net.obive.afterglow.ui;

import net.obive.afterglow.update.Installation;
import net.obive.afterglow.update.Release;
import net.obive.afterglow.update.Updater;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/** The Help menu's update items, the once-a-day check, and the update dialogs. */
final class UpdateUi {
    private static final Installation INSTALL = Installation.detect();
    private static boolean busy;

    private UpdateUi() { }

    /** Help > Check for Updates…, Check for Updates Automatically, and (off macOS) About Afterglow. */
    static JMenu helpMenu(JFrame owner) {
        JMenu help = new JMenu("Help");
        JMenuItem check = new JMenuItem("Check for Updates…");
        check.addActionListener(e -> check(owner, true));
        help.add(check);
        JCheckBoxMenuItem auto = new JCheckBoxMenuItem("Check for Updates Automatically", Updater.autoCheck());
        auto.addActionListener(e -> Updater.setAutoCheck(auto.isSelected()));
        help.add(auto);
        boolean macAbout = Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_ABOUT);
        if (macAbout) {
            Desktop.getDesktop().setAboutHandler(e -> about(owner));
        } else {
            help.addSeparator();
            JMenuItem about = new JMenuItem("About Afterglow");
            about.addActionListener(e -> about(owner));
            help.add(about);
        }
        return help;
    }

    private static void about(JFrame owner) {
        JOptionPane.showMessageDialog(owner,
                "<html><b>Afterglow</b> " + (INSTALL.version() == null ? "(development build)" : INSTALL.version())
                        + "<br>Converts Fireworks PNG files to SVG, PDF, Illustrator, Sketch and Affinity.</html>",
                "About Afterglow", JOptionPane.INFORMATION_MESSAGE);
    }

    /** Call once the window is showing: finishes or reports an update, then runs the once-a-day check. */
    static void startup(JFrame owner) {
        String problem = Updater.onStartup(INSTALL);
        if (problem != null) {
            JOptionPane.showMessageDialog(owner, wrap(problem), "Update", JOptionPane.WARNING_MESSAGE);
        }
        // Development builds have no version, so there is nothing to compare.
        if (INSTALL.version() != null && Updater.checkDue()) check(owner, false);
    }

    /** Looks for a newer release. {@code manual}: say so when there's none, or when the check fails. */
    static void check(JFrame owner, boolean manual) {
        if (busy) return;
        if (INSTALL.version() == null) {
            if (manual) JOptionPane.showMessageDialog(owner, wrap(INSTALL.problem()), "Check for Updates", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        busy = true;
        new SwingWorker<Release, Void>() {
            @Override protected Release doInBackground() throws Exception { return Updater.fetchLatest(); }
            @Override protected void done() {
                busy = false;
                Release r;
                try {
                    r = get();
                    Updater.markChecked();
                } catch (Exception e) {
                    Throwable c = e.getCause() == null ? e : e.getCause();
                    if (manual) JOptionPane.showMessageDialog(owner, wrap(c.getMessage()), "Check for Updates", JOptionPane.WARNING_MESSAGE);
                    return;
                }
                if (!r.version().isNewerThan(INSTALL.version())) {
                    if (manual) JOptionPane.showMessageDialog(owner, "Afterglow " + INSTALL.version() + " is the newest version.",
                            "Check for Updates", JOptionPane.INFORMATION_MESSAGE);
                    return;
                }
                if (!manual && Updater.skipped(r.version())) return;
                offer(owner, r);
            }
        }.execute();
    }

    /** The "new version available" dialog: release notes, then Update and Restart / Skip / Later. */
    private static void offer(JFrame owner, Release r) {
        boolean inPlace = INSTALL.canUpdateInPlace() && r.assetFor(INSTALL.platform()) != null && r.asset(Release.CHECKSUMS) != null;
        JPanel panel = new JPanel(new BorderLayout(0, 10));
        panel.add(new JLabel("<html><b>Afterglow " + r.version() + " is available.</b> You have " + INSTALL.version() + ".</html>"),
                BorderLayout.NORTH);
        JEditorPane notes = new JEditorPane("text/html", r.notesHtml());
        notes.setEditable(false);
        notes.setCaretPosition(0);
        JScrollPane scroll = new JScrollPane(notes);
        scroll.setPreferredSize(new Dimension(520, 260));
        panel.add(scroll, BorderLayout.CENTER);
        if (!inPlace) {
            String why = INSTALL.problem() != null ? INSTALL.problem() : "This release has no package Afterglow can install by itself.";
            panel.add(new JLabel(wrap(why)), BorderLayout.SOUTH);
        } else {
            panel.add(new JLabel("Afterglow will quit, install the update and open again. Files in the list will need to be added again."),
                    BorderLayout.SOUTH);
        }
        String go = inPlace ? "Update and Restart" : "Open Download Page";
        Object[] options = {go, "Skip This Version", "Later"};
        int pick = JOptionPane.showOptionDialog(owner, panel, "Update Available", JOptionPane.DEFAULT_OPTION,
                JOptionPane.PLAIN_MESSAGE, null, options, go);
        if (pick == 1) Updater.skip(r.version());
        if (pick != 0) return;
        if (inPlace) install(owner, r);
        else browse(owner, r.pageUrl() != null ? r.pageUrl() : Updater.RELEASES_PAGE);
    }

    /** Downloads and unpacks with a progress dialog, then quits so the helper can swap the app. */
    private static void install(JFrame owner, Release r) {
        JDialog dlg = new JDialog(owner, "Updating Afterglow", true);
        JLabel msg = new JLabel("Starting…");
        JProgressBar bar = new JProgressBar();
        bar.setIndeterminate(true);
        bar.setStringPainted(false);
        JButton cancel = new JButton("Cancel");
        AtomicBoolean cancelled = new AtomicBoolean();
        cancel.addActionListener(e -> { cancelled.set(true); cancel.setEnabled(false); msg.setText("Cancelling…"); });
        JPanel p = new JPanel(new BorderLayout(0, 8));
        p.setBorder(new EmptyBorder(14, 16, 12, 16));
        p.add(msg, BorderLayout.NORTH);
        p.add(bar, BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        buttons.add(cancel);
        p.add(buttons, BorderLayout.SOUTH);
        dlg.setContentPane(p);
        dlg.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
        dlg.setSize(420, dlg.getPreferredSize().height + 10);
        dlg.setLocationRelativeTo(owner);

        busy = true;
        new SwingWorker<Path, Object[]>() {
            @Override protected Path doInBackground() throws Exception {
                return Updater.prepare(INSTALL, r, (m, done, total) -> publish(new Object[]{m, done, total}), cancelled::get);
            }
            @Override protected void process(java.util.List<Object[]> chunks) {
                Object[] last = chunks.get(chunks.size() - 1);
                long done = (Long) last[1], total = (Long) last[2];
                String m = (String) last[0];
                if (total > 0) {
                    bar.setIndeterminate(false);
                    bar.setMaximum(1000);
                    bar.setValue((int) (1000 * done / total));
                    m += "  " + Updater.size(done) + " of " + Updater.size(total);
                } else bar.setIndeterminate(true);
                if (!cancelled.get()) msg.setText(m);
            }
            @Override protected void done() {
                busy = false;
                Path app;
                try {
                    app = get();
                } catch (Exception e) {
                    dlg.dispose();
                    Updater.discard(INSTALL);
                    Throwable c = e.getCause() == null ? e : e.getCause();
                    if (cancelled.get() || c instanceof Updater.Cancelled) return;
                    failed(owner, r, c.getMessage());
                    return;
                }
                if (cancelled.get()) {
                    dlg.dispose();
                    Updater.discard(INSTALL);
                    return;
                }
                msg.setText("Restarting…");
                cancel.setEnabled(false);
                try {
                    Updater.startSwap(INSTALL, app, r.version());
                } catch (Exception e) {
                    dlg.dispose();
                    Updater.discard(INSTALL);
                    failed(owner, r, e.getMessage());
                    return;
                }
                // The helper waits for this process to end before touching the app.
                for (Window w : Window.getWindows()) w.dispose();
                System.exit(0);
            }
        }.execute();
        dlg.setVisible(true);
    }

    private static void failed(JFrame owner, Release r, String why) {
        Object[] options = {"Open Download Page", "Close"};
        int pick = JOptionPane.showOptionDialog(owner, wrap("The update wasn't installed. " + why), "Update Failed",
                JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options, options[1]);
        if (pick == 0) browse(owner, r.pageUrl() != null ? r.pageUrl() : Updater.RELEASES_PAGE);
    }

    private static void browse(Component owner, String url) {
        try {
            Desktop.getDesktop().browse(URI.create(url));
        } catch (Exception e) {
            JOptionPane.showMessageDialog(owner, wrap("Open " + url + " in your browser to download the update."),
                    "Download", JOptionPane.INFORMATION_MESSAGE);
        }
    }

    /** A message as HTML that wraps at about 420 pixels. */
    private static String wrap(String text) {
        String t = text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return "<html><div style='width:420px'>" + t + "</div></html>";
    }
}
