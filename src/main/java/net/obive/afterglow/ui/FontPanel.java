package net.obive.afterglow.ui;

import net.obive.afterglow.svg.SvgConverter;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.KeyEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.List;
import java.util.prefs.Preferences;

/**
 * Fonts the user supplies by dropping font files on the window. They are registered with Java so
 * the preview and PDF/AI exports use them, and embedded in the SVG (as @font-face data) when the
 * drawing uses them. The list is remembered between runs.
 */
final class FontPanel extends JPanel {
    static final class Entry {
        final Path file; final String family, face; final Font font;
        Entry(Path file, Font font) {
            this.file = file; this.font = font;
            this.family = font.getFamily(Locale.ENGLISH);
            this.face = font.getFontName(Locale.ENGLISH);
        }
        @Override public String toString() { return family + "  (" + file.getFileName() + ")"; }
    }

    private static final Preferences PREFS = Preferences.userNodeForPackage(FontPanel.class);
    private static final String KEY = "fontFiles";

    /** Fonts the user added (font files). */
    private final DefaultListModel<Entry> entries = new DefaultListModel<>();

    enum Status { INSTALLED, ADDED, MISSING, UNUSED }

    /** One line of the list: a font the open file uses, or an added font it doesn't use. */
    static final class Item {
        final String family; final Status status; final List<Entry> files;
        Item(String family, Status status, List<Entry> files) { this.family = family; this.status = status; this.files = files; }
    }

    private final DefaultListModel<Item> rows = new DefaultListModel<>();
    private final JList<Item> list = new JList<>(rows);
    private Map<String, Boolean> used = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    /** Shows the fonts the open file uses (family -> installed on this computer). */
    void setUsed(Map<String, Boolean> fonts) {
        used = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        used.putAll(fonts);
        refreshRows();
    }

    private List<Entry> filesFor(String family) {
        List<Entry> out = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) if (entries.get(i).family.equalsIgnoreCase(family)) out.add(entries.get(i));
        return out;
    }

    private void refreshRows() {
        rows.clear();
        List<Item> missing = new ArrayList<>(), ok = new ArrayList<>();
        for (Map.Entry<String, Boolean> u : used.entrySet()) {
            List<Entry> f = filesFor(u.getKey());
            Status st = !f.isEmpty() ? Status.ADDED : u.getValue() ? Status.INSTALLED : Status.MISSING;
            (st == Status.MISSING ? missing : ok).add(new Item(u.getKey(), st, f));
        }
        for (Item i : missing) rows.addElement(i);      // what needs attention first
        for (Item i : ok) rows.addElement(i);
        Set<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        seen.addAll(used.keySet());
        for (int i = 0; i < entries.size(); i++) {
            String fam = entries.get(i).family;
            if (seen.add(fam)) rows.addElement(new Item(fam, Status.UNUSED, filesFor(fam)));
        }
        long miss = missing.size();
        title.setText(used.isEmpty() ? "Fonts" : "Fonts (" + used.size() + (miss > 0 ? ", " + miss + " missing" : "") + ")");
        title.setForeground(miss > 0 ? new Color(0xc62828) : UIManager.getColor("Label.foreground"));
    }

    private final JLabel title = new JLabel("Fonts");
    private final Runnable onChange;

    FontPanel(Runnable onChange, TransferHandler fallbackDrop) {
        super(new BorderLayout());
        this.onChange = onChange;
        title.setFont(title.getFont().deriveFont(Font.BOLD));
        title.setBorder(new EmptyBorder(6, 8, 4, 8));
        add(title, BorderLayout.NORTH);

        list.setCellRenderer(new ListCellRenderer<Item>() {
            // Plain labels instead of HTML: HTML re-parses on every repaint, which made resizing slow.
            private final JPanel cell = new JPanel(new BorderLayout(6, 0));
            private final JLabel mark = new JLabel(), name = new JLabel(), sub = new JLabel();
            {
                JPanel text = new JPanel(new GridLayout(2, 1));
                text.setOpaque(false);
                text.add(name); text.add(sub);
                cell.setBorder(new EmptyBorder(3, 6, 3, 6));
                mark.setVerticalAlignment(SwingConstants.TOP);
                mark.setFont(mark.getFont().deriveFont(Font.BOLD, mark.getFont().getSize2D() + 2));
                cell.add(mark, BorderLayout.WEST);
                cell.add(text, BorderLayout.CENTER);
                name.setFont(name.getFont().deriveFont(Font.BOLD));
                sub.setFont(sub.getFont().deriveFont(sub.getFont().getSize2D() - 1));
            }
            @Override public Component getListCellRendererComponent(JList<? extends Item> l, Item it, int i, boolean sel, boolean f) {
                name.setText(it.family);
                String files = it.files.isEmpty() ? "" : it.files.get(0).file.getFileName() + (it.files.size() > 1 ? " +" + (it.files.size() - 1) : "");
                Color c;
                switch (it.status) {
                    case MISSING: mark.setText("✘"); c = new Color(0xc62828); sub.setText("missing, drop file to add"); break;
                    case ADDED: mark.setText("✔"); c = new Color(0x1565c0); sub.setText("added: " + files); break;
                    case UNUSED: mark.setText("○"); c = new Color(0x9e9e9e); sub.setText("added, not used in this file"); break;
                    default: mark.setText("✔"); c = new Color(0x2e7d32); sub.setText("installed");
                }
                cell.setBackground(sel ? l.getSelectionBackground() : it.status == Status.MISSING ? new Color(0xfdecea) : l.getBackground());
                mark.setForeground(sel ? l.getSelectionForeground() : c);
                name.setForeground(sel ? l.getSelectionForeground() : it.status == Status.UNUSED ? new Color(0x777777) : l.getForeground());
                sub.setForeground(sel ? l.getSelectionForeground() : it.status == Status.MISSING ? c : new Color(0x777777));
                return cell;
            }
        });
        list.setToolTipText("Fonts the file uses. Drop font files here to add missing ones; added fonts are used for the preview, PDF and AI, and embedded in the SVG.");
        TransferHandler h = new TransferHandler() {
            @Override public boolean canImport(TransferSupport s) {
                if (s.isDrop()) s.setShowDropLocation(false);
                return !App.draggingOut && s.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }
            @Override public boolean importData(TransferSupport s) {
                try {
                    @SuppressWarnings("unchecked")
                    List<File> files = (List<File>) s.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
                    List<Path> fonts = new ArrayList<>();
                    for (File f : files) if (isFontFile(f.toPath()) || f.isDirectory()) fonts.add(f.toPath());
                    if (fonts.isEmpty()) return fallbackDrop.importData(s);
                    addFonts(fonts, true);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }
        };
        list.setTransferHandler(h);
        setTransferHandler(h);
        JScrollPane sp = new JScrollPane(list, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setTransferHandler(h);
        sp.getViewport().setTransferHandler(h);
        add(sp, BorderLayout.CENTER);

        JTextArea hint = new JTextArea("Drop .ttf, .otf or .ttc files (or a folder) here to add fonts.");
        hint.setLineWrap(true);
        hint.setWrapStyleWord(true);
        hint.setEditable(false);
        hint.setFocusable(false);
        hint.setOpaque(false);
        hint.setFont(UIManager.getFont("Label.font"));
        hint.setForeground(new Color(0x777777));
        hint.setBorder(new EmptyBorder(4, 8, 4, 8));
        JButton remove = new JButton("Remove");
        remove.addActionListener(e -> removeSelected());
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "remove");
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), "remove");
        list.getActionMap().put("remove", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) { removeSelected(); }
        });
        JPanel south = new JPanel(new BorderLayout());
        south.add(hint, BorderLayout.CENTER);
        JButton clear = new JButton("Clear All");
        clear.setToolTipText("Remove every added font from the list (the font files themselves are not touched)");
        clear.addActionListener(e -> clearAll());
        JPanel b = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
        b.add(clear);
        b.add(remove);
        south.add(b, BorderLayout.SOUTH);
        add(south, BorderLayout.SOUTH);
        setPreferredSize(new Dimension(210, 300));
        setMinimumSize(new Dimension(120, 100));

        List<Path> saved = new ArrayList<>();
        String list = PREFS.get(KEY, null);
        if (list == null) { // saved before the rename from fwconvert: carry the font list over once
            try {
                if (Preferences.userRoot().nodeExists("/fwconvert/ui")) list = Preferences.userRoot().node("/fwconvert/ui").get(KEY, null);
            } catch (java.util.prefs.BackingStoreException ignored) { }
            if (list != null) PREFS.put(KEY, list);
        }
        for (String s : (list == null ? "" : list).split("\n")) if (!s.isEmpty()) saved.add(Paths.get(s));
        addFonts(saved, false);
    }

    static boolean isFontFile(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".ttf") || n.endsWith(".otf") || n.endsWith(".ttc");
    }

    /** Adds font files (or every font in a folder); returns how many faces were added. */
    int addFonts(List<Path> paths, boolean notify) {
        List<String> failed = new ArrayList<>();
        int added = 0;
        GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
        for (Path p : expand(paths)) {
            if (contains(p)) continue;
            try {
                for (Font f : Font.createFonts(p.toFile())) {
                    ge.registerFont(f);
                    entries.addElement(new Entry(p, f));
                    added++;
                }
            } catch (Exception e) {
                failed.add(p.getFileName().toString());
            }
        }
        save();
        refreshRows();
        if (added > 0) SvgConverter.fontsChanged();
        if (notify && !failed.isEmpty())
            JOptionPane.showMessageDialog(this, "These could not be read as fonts:\n" + String.join("\n", failed), "Fonts", JOptionPane.WARNING_MESSAGE);
        if (notify && added > 0) onChange.run();
        return added;
    }

    private List<Path> expand(List<Path> paths) {
        List<Path> out = new ArrayList<>();
        for (Path p : paths) {
            if (Files.isDirectory(p)) {
                try (java.util.stream.Stream<Path> s = Files.walk(p, 3)) {
                    s.filter(Files::isRegularFile).filter(FontPanel::isFontFile).sorted().forEach(out::add);
                } catch (IOException ignored) { }
            } else if (Files.isRegularFile(p)) out.add(p);
        }
        return out;
    }

    private boolean contains(Path p) {
        for (int i = 0; i < entries.size(); i++) if (entries.get(i).file.equals(p)) return true;
        return false;
    }

    private void removeSelected() {
        Set<Path> files = new HashSet<>();
        for (Item it : list.getSelectedValuesList()) for (Entry e : it.files) files.add(e.file);
        if (files.isEmpty()) return; // only added fonts can be removed
        for (int i = entries.size() - 1; i >= 0; i--) if (files.contains(entries.get(i).file)) entries.remove(i);
        save();
        SvgConverter.fontsChanged();
        refreshRows();
        onChange.run();
    }

    /** Forgets every added font, after asking. */
    private void clearAll() {
        if (entries.isEmpty()) return;
        int n = new HashSet<Path>() {{ for (int i = 0; i < entries.size(); i++) add(entries.get(i).file); }}.size();
        int ok = javax.swing.JOptionPane.showConfirmDialog(this,
            "Remove all " + n + " added font file" + (n == 1 ? "" : "s") + " from the list?\nThe font files themselves are not deleted.",
            "Clear All Fonts", javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.QUESTION_MESSAGE);
        if (ok != javax.swing.JOptionPane.OK_OPTION) return;
        entries.clear();
        save();
        SvgConverter.fontsChanged();
        refreshRows();
        onChange.run();
    }

    private void save() {
        LinkedHashSet<String> s = new LinkedHashSet<>();
        for (int i = 0; i < entries.size(); i++) s.add(entries.get(i).file.toString());
        PREFS.put(KEY, String.join("\n", s));
    }

    /** True when the user supplied a font of this family. */
    boolean has(String family) {
        for (int i = 0; i < entries.size(); i++) if (entries.get(i).family.equalsIgnoreCase(family)) return true;
        return false;
    }

    /** SVG with @font-face rules embedding the supplied fonts that the drawing uses. */
    String embed(String svg, Collection<String> usedFamilies) {
        StringBuilder css = new StringBuilder();
        Set<Path> done = new HashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            boolean used = false;
            for (String u : usedFamilies) if (u.equalsIgnoreCase(e.family)) used = true;
            String ext = e.file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!used || ext.endsWith(".ttc") || !done.add(e.file)) continue; // browsers cannot load collections
            try {
                String b64 = Base64.getEncoder().encodeToString(Files.readAllBytes(e.file));
                String face = e.face.toLowerCase(Locale.ROOT);
                String weight = face.contains("black") || face.contains("heavy") ? "900" : face.contains("extrabold") ? "800"
                        : face.contains("semibold") || face.contains("demi") ? "600" : face.contains("bold") ? "700"
                        : face.contains("medium") ? "500" : face.contains("light") ? "300" : face.contains("thin") ? "100" : "400";
                String style = face.contains("italic") || face.contains("oblique") ? "italic" : "normal";
                css.append("@font-face{font-family:'").append(e.family.replace("'", "")).append("';font-weight:").append(weight)
                   .append(";font-style:").append(style).append(";src:url(data:font/").append(ext.endsWith(".otf") ? "otf" : "ttf")
                   .append(";base64,").append(b64).append(") format('").append(ext.endsWith(".otf") ? "opentype" : "truetype").append("');}\n");
            } catch (IOException ignored) { }
        }
        if (css.length() == 0) return svg;
        int start = svg.indexOf("<svg");
        int end = start < 0 ? -1 : svg.indexOf('>', start);
        if (end < 0) return svg;
        return svg.substring(0, end + 1) + "\n<style>\n" + css + "</style>" + svg.substring(end + 1);
    }
}
