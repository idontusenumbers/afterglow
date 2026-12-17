package net.obive.afterglow.ui;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableRowSorter;
import java.awt.*;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Shows features.tsv: every Fireworks feature, whether the converter fully supports it, and notes. */
final class FeaturesDialog extends JDialog {
    private static final String RESOURCE = "features.tsv";
    private static FeaturesDialog shown;

    static void show(Frame owner) {
        if (shown == null) shown = new FeaturesDialog(owner);
        shown.setVisible(true);
        shown.toFront();
    }

    private final List<String[]> rows = new ArrayList<>();
    private String header = "";

    private FeaturesDialog(Frame owner) {
        super(owner, "Fireworks features", false);
        try { load(); } catch (IOException e) { rows.clear(); }
        String[] cols = header.isEmpty() ? new String[]{"Area", "Feature", "Status", "SVG", "PDF", "Illustrator", "Sketch / Figma", "Affinity (.af)", "Affinity script", "What it means", "Technical notes"}
                                         : header.split("\t", -1);
        DefaultTableModel model = new DefaultTableModel(cols, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
        };
        for (String[] r : rows) model.addRow(r);

        JTable table = new JTable(model);
        table.setAutoCreateRowSorter(false);
        TableRowSorter<DefaultTableModel> sorter = new TableRowSorter<>(model);
        table.setRowSorter(sorter);
        // Support columns sort by level (supported, approximated, lost, untested), not alphabetically.
        java.util.Comparator<Object> byLevel = java.util.Comparator.comparingInt((Object o) -> rank(String.valueOf(o)))
                .thenComparing(String::valueOf);
        int firstNote = noteColumn(cols);
        for (int i = 2; i < firstNote; i++) sorter.setComparator(i, byLevel);
        table.setFillsViewportHeight(true);
        table.setRowHeight(table.getRowHeight() + 4);
        table.setShowVerticalLines(false);
        table.setDefaultRenderer(Object.class, new Renderer(firstNote));
        int[] widths = {130, 280, 120, 130, 130, 170, 190, 190, 190, 420, 260};
        for (int i = 0; i < Math.min(widths.length, cols.length); i++)
            table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);

        // The selected row's notes in full below the table.
        // The notes stay in the TSV and show in the panel below for the selected row, not as columns.
        for (int i = cols.length - 1; i >= firstNote; i--) table.removeColumn(table.getColumnModel().getColumn(i));
        JLabel plainNote = new JLabel(" "), techNote = new JLabel(" ");
        techNote.setForeground(Color.GRAY);
        techNote.setFont(techNote.getFont().deriveFont(techNote.getFont().getSize2D() - 1f));
        JPanel detail = new JPanel(new BorderLayout(0, 4));
        detail.setBorder(new EmptyBorder(8, 10, 8, 10));
        detail.add(plainNote, BorderLayout.NORTH);
        detail.add(techNote, BorderLayout.CENTER);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getSelectionModel().addListSelectionListener(e -> {
            int v = table.getSelectedRow();
            if (v < 0) { plainNote.setText(" "); techNote.setText(" "); return; }
            String[] r = rows.get(table.convertRowIndexToModel(v));
            String plain = firstNote < r.length ? r[firstNote] : "", tech = firstNote + 1 < r.length ? r[firstNote + 1] : "";
            StringBuilder formats = new StringBuilder();
            for (int i = 3; i < firstNote && i < r.length; i++)
                formats.append(i > 3 ? " &nbsp;·&nbsp; " : "<br><span style='color:#555555'>").append("<b>").append(esc(cols[i])).append("</b> ").append(esc(r[i]));
            if (formats.length() > 0) formats.append("</span>");
            plainNote.setText(html("<b>" + esc(r[1]) + "</b>: " + esc(plain) + formats));
            techNote.setText(tech.isEmpty() ? " " : html("Technical: " + esc(tech)));
        });

        JTextField search = new JTextField(18);
        JComboBox<String> show = new JComboBox<>(new String[]{
                "All features", "Fully supported", "Not fully supported", "Approximated", "Not converted", "Untested"});
        JLabel count = new JLabel();
        Runnable filter = () -> {
            String q = search.getText().trim().toLowerCase(Locale.ROOT);
            String which = (String) show.getSelectedItem();
            sorter.setRowFilter(new RowFilter<>() {
                @Override public boolean include(Entry<? extends DefaultTableModel, ? extends Integer> e) {
                    String status = e.getStringValue(2);
                    boolean ok = switch (which) {
                        case "Fully supported" -> status.equals("Fully supported");
                        case "Not fully supported" -> !status.equals("Fully supported");
                        case "All features" -> true;
                        default -> status.equals(which);
                    };
                    if (!ok || q.isEmpty()) return ok;
                    for (int i = 0; i < e.getValueCount(); i++)
                        if (e.getStringValue(i).toLowerCase(Locale.ROOT).contains(q)) return true;
                    return false;
                }
            });
            long full = rows.stream().filter(r -> r.length > 2 && r[2].equals("Fully supported")).count();
            count.setText(table.getRowCount() + " shown · " + full + " of " + rows.size() + " fully supported");
        };
        search.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { filter.run(); }
            public void removeUpdate(DocumentEvent e) { filter.run(); }
            public void changedUpdate(DocumentEvent e) { filter.run(); }
        });
        show.addActionListener(e -> filter.run());

        JButton save = new JButton("Save as TSV…");
        save.addActionListener(e -> save());

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
        top.add(new JLabel("Show:"));
        top.add(show);
        top.add(new JLabel("Search:"));
        top.add(search);
        top.add(count);
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setBorder(new EmptyBorder(4, 8, 6, 8));
        JLabel key = new JLabel("Format columns are for Hybrid mode. \"Image\" = Fireworks' own picture of the object: "
                + "looks right, not editable (the editable copy is kept hidden where the format allows).");
        key.setForeground(Color.GRAY);
        bottom.add(key, BorderLayout.CENTER);
        JPanel south = new JPanel(new BorderLayout());
        south.add(detail, BorderLayout.CENTER);
        south.add(bottom, BorderLayout.SOUTH);
        bottom.add(save, BorderLayout.EAST);

        getContentPane().add(top, BorderLayout.NORTH);
        getContentPane().add(new JScrollPane(table), BorderLayout.CENTER);
        getContentPane().add(south, BorderLayout.SOUTH);
        filter.run();
        if (table.getRowCount() > 0) table.setRowSelectionInterval(0, 0);
        setSize(1500, 720);
        setLocationRelativeTo(owner);
    }

    private void load() throws IOException {
        try (InputStream in = FeaturesDialog.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("missing " + RESOURCE);
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            header = r.readLine();
            for (String line; (line = r.readLine()) != null; )
                if (!line.isBlank()) rows.add(line.split("\t", -1));
        }
    }

    private void save() {
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new java.io.File("fireworks-features.tsv"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        try (InputStream in = FeaturesDialog.class.getResourceAsStream(RESOURCE)) {
            Files.copy(in, fc.getSelectedFile().toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | NullPointerException ex) {
            JOptionPane.showMessageDialog(this, "Couldn't save: " + ex.getMessage(), "Save", JOptionPane.ERROR_MESSAGE);
        }
    }

    private static String esc(String s) { return s.replace("&", "&amp;").replace("<", "&lt;"); }
    private static String html(String body) { return "<html><body style='width:1300px'>" + body + "</body></html>"; }

    /** The first notes column ("What it means", or "Notes" in an older table); the format columns end there. */
    static int noteColumn(String[] cols) {
        for (int i = 0; i < cols.length; i++) if (cols[i].equals("What it means") || cols[i].equals("Notes")) return i;
        return cols.length;
    }

    /** Colours the status cell like the main grid: green ✔, amber ≈, red ✘, grey ?. Notes get a tooltip. */
    /** 0 supported, 1 approximated / image, 2 lost or drawn Normal, 3 untested or see notes. */
    static int rank(String v) {
        String l = v.toLowerCase(Locale.ROOT);
        if (l.startsWith("fully") || l.startsWith("yes") || l.startsWith("each state") || l.startsWith("one artboard")) return 0;
        if (l.startsWith("not converted") || l.equals("no") || l.startsWith("lost") || l.startsWith("normal") || l.startsWith("not drawn")) return 2;
        if (l.startsWith("untested") || l.startsWith("see") || l.isEmpty()) return 3;
        return 1;
    }

    private static final class Renderer extends DefaultTableCellRenderer {
        private final int firstNote;
        Renderer(int firstNote) { this.firstNote = firstNote; }

        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean foc, int r, int c) {
            String s = v == null ? "" : v.toString();
            int col = t.convertColumnIndexToModel(c);
            String text = s;
            Color fg = null;
            // Format columns: everything between Status and the notes.
            if (col >= 3 && col < firstNote && !s.isEmpty()) {
                String l = s.toLowerCase(Locale.ROOT);
                if (l.startsWith("yes") || l.startsWith("each state") || l.startsWith("one artboard")) { text = "✔ " + s; fg = new Color(0x1E8E3E); }
                else if (l.startsWith("lost") || l.startsWith("normal") || l.startsWith("not drawn")) { text = "✘ " + s; fg = new Color(0xC5221F); }
                else if (l.startsWith("untested") || l.startsWith("see")) fg = Color.GRAY;
                else { text = "≈ " + s; fg = new Color(0xB06000); }
            } else if (col == 2) {
                switch (s) {
                    case "Fully supported" -> { text = "✔ " + s; fg = new Color(0x1E8E3E); }
                    case "Approximated" -> { text = "≈ " + s; fg = new Color(0xB06000); }
                    case "Not converted" -> { text = "✘ " + s; fg = new Color(0xC5221F); }
                    case "Untested" -> { text = "? " + s; fg = Color.GRAY; }
                    default -> { }
                }
            }
            super.getTableCellRendererComponent(t, text, sel, foc, r, c);
            if (!sel) setForeground(fg != null ? fg : t.getForeground());
            setToolTipText(s.length() > 40 ? "<html><body style='width:360px'>" + s.replace("&", "&amp;").replace("<", "&lt;") + "</body></html>" : null);
            return this;
        }
    }
}
