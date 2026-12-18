package net.obive.afterglow.ui;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The files the user has dropped or opened. Selecting one shows it; selecting several shows their results
 * combined, and the export icons then hand over the exports of all of them.
 */
final class FilesPanel extends JPanel {
    private final DefaultListModel<App.Doc> docs = new DefaultListModel<>();
    private final JList<App.Doc> list = new JList<>(docs);
    private final JLabel title = new JLabel("Files");
    /** Selection changes are not passed on while the list itself is being changed in code. */
    private boolean quiet;

    FilesPanel(Runnable onSelect, Consumer<List<App.Doc>> onRemove, TransferHandler drop) {
        super(new BorderLayout());
        title.setFont(title.getFont().deriveFont(Font.BOLD));
        title.setBorder(new EmptyBorder(6, 8, 4, 8));
        add(title, BorderLayout.NORTH);

        list.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        list.setCellRenderer(new ListCellRenderer<App.Doc>() {
            // Plain labels instead of HTML, as in the font list: HTML re-parses on every repaint.
            private final JPanel cell = new JPanel(new BorderLayout(6, 0));
            private final JLabel mark = new JLabel(), name = new JLabel(), sub = new JLabel();
            {
                JPanel text = new JPanel(new GridLayout(2, 1));
                text.setOpaque(false);
                text.add(name);
                text.add(sub);
                mark.setFont(mark.getFont().deriveFont(Font.BOLD));
                mark.setPreferredSize(new Dimension(14, 14));
                sub.setFont(sub.getFont().deriveFont(sub.getFont().getSize2D() - 1f));
                cell.add(mark, BorderLayout.WEST);
                cell.add(text, BorderLayout.CENTER);
                cell.setBorder(new EmptyBorder(3, 6, 3, 6));
            }
            @Override public Component getListCellRendererComponent(JList<? extends App.Doc> l, App.Doc d, int i, boolean sel, boolean focus) {
                name.setText(d.file.getFileName().toString());
                Color c;
                if (d.conv != null && !d.measured()) {
                    // Converted; previews, sizes and match still being worked out.
                    mark.setText(""); c = Color.GRAY;
                    mark.setIcon(spinner);
                    sub.setText("measuring…");
                } else if (d.conv != null) {
                    mark.setText("✔"); c = new Color(0x2e7d32);
                    int n = d.conv.pages.size();
                    sub.setText(n == 1 ? "converted" : n + " pages");
                } else if (d.error != null) {
                    mark.setText("✘"); c = new Color(0xc62828);
                    sub.setText(d.error instanceof net.obive.afterglow.NotFireworksException ? "not a Fireworks file" : "could not convert");
                } else {
                    // Spinning while the converter works on it; a still, faint spinner while it waits its turn.
                    mark.setText(""); c = Color.GRAY;
                    mark.setIcon(d.running ? spinner : waiting);
                    sub.setText(d.running ? "converting…" : "waiting to convert…");
                }
                if (d.measured() || d.error != null) mark.setIcon(null);
                cell.setOpaque(true);
                cell.setBackground(sel ? l.getSelectionBackground() : l.getBackground());
                name.setForeground(sel ? l.getSelectionForeground() : l.getForeground());
                sub.setForeground(sel ? l.getSelectionForeground() : new Color(0x777777));
                mark.setForeground(sel ? l.getSelectionForeground() : c);
                cell.setToolTipText(d.file.toString());
                return cell;
            }
        });
        // Keeps the spinners turning while any file is still converting.
        new Timer(80, e -> {
            for (int i = 0; i < docs.size(); i++) {
                App.Doc d = docs.get(i);
                if (d.error == null && !d.measured()) list.repaint(list.getCellBounds(i, i));
            }
        }).start();
        list.addListSelectionListener(e -> { if (!e.getValueIsAdjusting() && !quiet) onSelect.run(); });
        list.setToolTipText("Select a file to show it; select several (Shift or Cmd/Ctrl) to combine their results and export them all");
        list.setTransferHandler(drop);
        setTransferHandler(drop);
        JScrollPane sp = new JScrollPane(list, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setTransferHandler(drop);
        sp.getViewport().setTransferHandler(drop);
        add(sp, BorderLayout.CENTER);

        Runnable removeSelected = () -> {
            List<App.Doc> gone = list.getSelectedValuesList();
            if (gone.isEmpty()) return;
            int at = list.getMinSelectionIndex();
            quiet = true;
            try { for (App.Doc d : gone) docs.removeElement(d); } finally { quiet = false; }
            onRemove.accept(gone);
            if (!docs.isEmpty()) list.setSelectedIndex(Math.min(at, docs.size() - 1)); else onSelect.run();
            updateTitle();
        };
        JButton remove = new JButton("Remove");
        remove.setToolTipText("Take the selected files off the list (the files themselves are not touched)");
        remove.addActionListener(e -> removeSelected.run());
        JButton clear = new JButton("Clear");
        clear.setToolTipText("Take every file off the list (the files themselves are not touched)");
        clear.addActionListener(e -> {
            List<App.Doc> gone = all();
            if (gone.isEmpty()) return;
            quiet = true;
            try { docs.clear(); } finally { quiet = false; }
            onRemove.accept(gone);
            onSelect.run();
            updateTitle();
        });
        JButton all = new JButton("Select All");
        all.addActionListener(e -> { if (!docs.isEmpty()) list.setSelectionInterval(0, docs.size() - 1); });
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "remove");
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), "remove");
        list.getActionMap().put("remove", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) { removeSelected.run(); }
        });
        JComponent buttons = App.buttonGroup(all, clear, remove);
        add(buttons, BorderLayout.SOUTH);
        int w = buttons.getMinimumSize().width;
        setPreferredSize(new Dimension(Math.max(230, w), 220));
        setMinimumSize(new Dimension(w, 80));
    }

    private final Icon spinner = new Spinner(true), waiting = new Spinner(false);

    /** Twelve ticks round a circle; when spinning, the bright tick goes round once a second. */
    private static final class Spinner implements Icon {
        private final boolean spinning;
        Spinner(boolean spinning) { this.spinning = spinning; }
        @Override public int getIconWidth() { return 14; }
        @Override public int getIconHeight() { return 14; }
        @Override public void paintIcon(Component c, Graphics g0, int x, int y) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            int lead = (int) (System.currentTimeMillis() / 83 % 12);
            // The label's own colour: grey on a plain row, the selection's text colour on a selected one.
            Color ink = c == null ? Color.GRAY : c.getForeground();
            double cx = x + 7, cy = y + 7;
            for (int i = 0; i < 12; i++) {
                int age = (lead - i + 12) % 12;
                int alpha = spinning ? 255 - age * 18 : 70;
                g.setColor(new Color(ink.getRed(), ink.getGreen(), ink.getBlue(), Math.max(40, alpha)));
                double a = Math.PI * 2 * i / 12;
                g.draw(new java.awt.geom.Line2D.Double(cx + Math.sin(a) * 3.2, cy - Math.cos(a) * 3.2,
                        cx + Math.sin(a) * 6, cy - Math.cos(a) * 6));
            }
            g.dispose();
        }
    }

    private void updateTitle() { title.setText(docs.isEmpty() ? "Files" : "Files (" + docs.size() + ")"); }

    List<App.Doc> all() {
        List<App.Doc> out = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) out.add(docs.get(i));
        return out;
    }

    List<App.Doc> selected() { return list.getSelectedValuesList(); }

    boolean contains(App.Doc d) { return docs.contains(d); }

    void add(App.Doc d) {
        quiet = true;
        try { docs.addElement(d); } finally { quiet = false; }
        updateTitle();
    }

    /** Selects these files (and shows them). */
    void select(List<App.Doc> which) {
        int[] idx = new int[which.size()];
        int n = 0;
        for (App.Doc d : which) { int i = docs.indexOf(d); if (i >= 0) idx[n++] = i; }
        int[] use = java.util.Arrays.copyOf(idx, n);
        quiet = true;
        try { list.setSelectedIndices(use); } finally { quiet = false; }
        if (n > 0) list.ensureIndexIsVisible(use[0]);
    }

    /** Repaints a file's line after its state changed. */
    void changed(App.Doc d) {
        int i = docs.indexOf(d);
        if (i >= 0) list.repaint(list.getCellBounds(i, i));
    }
}
