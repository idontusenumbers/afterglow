package net.obive.afterglow.ui;

import net.obive.afterglow.Conversion;
import net.obive.afterglow.svg.SvgConverter;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.TableColumnModelEvent;
import javax.swing.event.TableColumnModelListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.TableCellRenderer;
import javax.swing.table.TableColumn;
import java.awt.*;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The "what didn't convert" grid: one row per item, one column per export format, and the
 * drag-out export icon at the foot of each format's column.
 */
final class ResultGrid extends JPanel {
    enum Level {
        OK("✔", new Color(0x2e7d32)), APPROX("≈", new Color(0xb26a00)), LOST("✘", new Color(0xc62828)), INFO("", new Color(0x616161)); // notes (sizes, the Fireworks column): plain text, no mark
        final String mark; final Color color;
        Level(String mark, Color color) { this.mark = mark; this.color = color; }
    }

    static final class Cell {
        final Level level; final String text;
        /** 0..1 draws a bar of that length behind the text (conversion completeness); negative = none. */
        final double fraction;
        Cell(Level level, String text) { this(level, text, -1); }
        Cell(Level level, String text, double fraction) { this.level = level; this.text = text; this.fraction = fraction; }
    }

    static final class Row {
        final String item, where;
        final Cell[] cells; // one per Export.Format
        Row(String item, String where, Cell orig, Cell svg, Cell pdf, Cell ai, Cell sketch) {
            this(item, where, orig, svg, pdf, ai, sketch, sketch);
        }
        Row(String item, String where, Cell orig, Cell svg, Cell pdf, Cell ai, Cell sketch, Cell affinity) {
            this(item, where, orig, svg, pdf, ai, sketch, affinity, affinity);
        }
        /** A row with all seven format cells given at once (Original first). */
        Row(String item, String where, Cell[] cells) {
            this.item = item; this.where = where;
            this.cells = cells.clone();
        }
        /** {@code script}: the Affinity script, built from the same model as the .af (same cell unless they differ). */
        Row(String item, String where, Cell orig, Cell svg, Cell pdf, Cell ai, Cell sketch, Cell affinity, Cell script) {
            this.item = item; this.where = where;
            this.cells = new Cell[]{orig, svg, pdf, ai, sketch, affinity, script};
        }
    }

    private static final Export.Format[] FORMATS = Export.Format.values();
    private static final String[] HEADERS = {"Item", "Original", "SVG", "PDF", "Illustrator (.ai)", "Sketch / Figma", "Affinity (.af)", "Affinity script"};
    static final String MODE_HELP = "<html><b>Hybrid</b>: editable vectors; objects a format can't reproduce show Fireworks' own picture "
            + "of them (the editable copy is kept, hidden).<br><b>Vector</b>: everything editable, never Fireworks' pictures; "
            + "effects and brushes are approximated.<br><b>Raster</b>: every object is Fireworks' picture of it: looks exact, "
            + "not editable.<br>Change it with the Mode menu at the top.</html>";
    private static final Cell LIVE = new Cell(Level.OK, "live"), EDITABLE = new Cell(Level.OK, "editable");

    private final Model model = new Model();
    private final JTable table = new JTable(model) {
        // Pin the export row directly under the column headers, so it reads as the table's first row.
        @Override protected void configureEnclosingScrollPane() {
            super.configureEnclosingScrollPane();
            Container vp = SwingUtilities.getAncestorOfClass(JScrollPane.class, this);
            if (vp instanceof JScrollPane) {
                JPanel stack = new JPanel(new BorderLayout());
                stack.add(getTableHeader(), BorderLayout.NORTH);
                stack.add(footer, BorderLayout.CENTER);
                ((JScrollPane) vp).setColumnHeaderView(stack);
            }
        }
    };
    private final JPanel footer = new JPanel(null) {
        @Override public void doLayout() { layoutExportRow(); }
        @Override protected void paintComponent(Graphics g) {
            g.setColor(table.getBackground());
            g.fillRect(0, 0, getWidth(), getHeight());
            g.setColor(table.getGridColor());
            int x = 0;
            for (int c = 0; c < table.getColumnCount(); c++) {
                x += table.getColumnModel().getColumn(c).getWidth();
                g.drawLine(x - 1, 0, x - 1, getHeight());
            }
            g.setColor(new Color(0xbbbbbb));
            g.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
        }
    };
    private final JComponent[] icons = new JComponent[FORMATS.length];
    private final JLabel title = new JLabel();
    private final JLabel modeNote = new JLabel();

    ResultGrid() {
        super(new BorderLayout());
        setPreferredSize(new Dimension(900, 320));
        setMinimumSize(new Dimension(300, 160));
        table.setDefaultRenderer(Object.class, new Renderer());
        table.setShowGrid(true);
        table.setGridColor(new Color(0xdddddd));
        table.setIntercellSpacing(new Dimension(1, 1));
        table.setFillsViewportHeight(true);
        table.setRowSelectionAllowed(true);
        table.getTableHeader().setReorderingAllowed(false);
        table.getColumnModel().getColumn(0).setPreferredWidth(300);
        for (int i = 1; i < HEADERS.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(180);

        title.setFont(title.getFont().deriveFont(Font.BOLD));
        title.setBorder(new EmptyBorder(6, 8, 4, 8));
        JScrollPane sp = new JScrollPane(table, ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);

        footer.setPreferredSize(new Dimension(100, 78));
        footer.setOpaque(true);
        JLabel exportTitle = new JLabel("Export");
        exportTitle.setFont(exportTitle.getFont().deriveFont(Font.BOLD));
        exportTitle.setName("hint1");
        JLabel hint = new JLabel("Drag an icon out, or click it to save");
        hint.setForeground(new Color(0x777777));
        hint.setName("hint2");
        footer.add(exportTitle);
        footer.add(hint);

        JPanel head = new JPanel(new BorderLayout());
        head.add(title, BorderLayout.WEST);
        StringBuilder key = new StringBuilder("<html>");
        String[] words = {"kept", "approximated", "lost", "note"};
        for (Level l : Level.values()) {
            if (l.mark.isEmpty()) continue;
            key.append("<span style='color:").append(String.format("#%06x", l.color.getRGB() & 0xffffff)).append("'><b>")
               .append(l.mark).append("</b></span> ").append(words[l.ordinal()]).append("&nbsp;&nbsp;&nbsp;&nbsp;");
        }
        JLabel legend = new JLabel(key.append("</html>").toString());
        legend.setBorder(new EmptyBorder(6, 8, 4, 8));
        head.add(legend, BorderLayout.EAST);
        modeNote.setForeground(new Color(0x555555));
        modeNote.setBorder(new EmptyBorder(0, 8, 4, 8));
        head.add(modeNote, BorderLayout.SOUTH);
        add(head, BorderLayout.NORTH);
        add(sp, BorderLayout.CENTER);

        table.getColumnModel().addColumnModelListener(new TableColumnModelListener() {
            @Override public void columnMarginChanged(ChangeEvent e) { relayout(); }
            @Override public void columnAdded(TableColumnModelEvent e) { }
            @Override public void columnRemoved(TableColumnModelEvent e) { }
            @Override public void columnMoved(TableColumnModelEvent e) { }
            @Override public void columnSelectionChanged(ListSelectionEvent e) { }
        });
        ComponentAdapter onResize = new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) { relayout(); }
        };
        table.addComponentListener(onResize);
    }

    void setTransferHandlerForDrops(TransferHandler h) { table.setTransferHandler(h); }

    /** Puts an export icon under the column of format f. */
    void setIcon(Export.Format f, JComponent c) {
        icons[f.ordinal()] = c;
        footer.add(c);
        c.setOpaque(false);
        relayout();
    }

    /** First data row: file sizes, filled in later by {@link #setSizes}. */
    static Row sizeRow() {
        Cell wait = new Cell(Level.INFO, "measuring…");
        return new Row("File size", "(gzip-compressed)", wait, wait, wait, wait, wait, wait);
    }

    /** Second row: how closely each export matches Fireworks' picture, filled in by {@link #setCells}. */
    static Row qualityRow() {
        Cell wait = new Cell(Level.INFO, "measuring…");
        return new Row("Match with Fireworks", "(pixels compared with Fireworks' own image)",
                new Cell(Level.INFO, "reference"), wait, wait, wait, wait, wait);
    }

    /** Third row: how much of each export stays editable, filled in by {@link #setCells}. */
    static Row editabilityRow() {
        Cell wait = new Cell(Level.INFO, "measuring…");
        return new Row("Editability", "(objects kept as shapes, text and images rather than Fireworks' pictures; outlined text counts half; .ai, Sketch and Affinity: whole document)",
                new Cell(Level.INFO, "the Fireworks file"), wait, wait, wait, wait, wait);
    }

    /**
     * What the chosen mode means for each format: how much stays editable vector and how much is
     * Fireworks' own picture of an object.
     */
    static Row modeRow(SvgConverter.Mode mode, Conversion.Page p) {
        int renders = p.stats.getOrDefault("objects drawn from cached render", 0);
        int approx = 0;
        for (SvgConverter.Issue is : p.issues) if (is.kind == SvgConverter.Kind.APPROXIMATED) approx++;
        String n = renders == 1 ? "1 object" : renders + " objects";
        Cell orig = new Cell(Level.INFO, "Fireworks' own image");
        switch (mode) {
            case VECTOR:
                return new Row("Vector mode", "all editable, never Fireworks' images; effects approximated", orig,
                        new Cell(approx > 0 ? Level.APPROX : Level.OK, approx > 0 ? "all vector; " + approx + " approximated (rows below)" : "all vector"),
                        new Cell(approx > 0 ? Level.APPROX : Level.OK, "vector; filters as images"),
                        new Cell(Level.APPROX, "native layers and live effects; other effects and bitmap masks left out"),
                        new Cell(approx > 0 ? Level.APPROX : Level.OK, approx > 0 ? "native layers; " + approx + " approximated (rows below)" : "native layers"));
            case RASTER:
                return new Row("Raster mode", "every object is Fireworks' image of it: exact look, not editable", orig,
                        new Cell(Level.APPROX, "images, not editable"),
                        new Cell(Level.APPROX, "images, not editable"),
                        new Cell(Level.APPROX, "images; editable copies hidden"),
                        new Cell(Level.APPROX, "images; editable copies hidden"));
            default: {
                String why = (renders > 0 ? "vector; " + n + " as Fireworks' image" : "all vector")
                        + (approx > 0 ? "; " + approx + " approximated (rows below)" : "");
                Level l = renders > 0 || approx > 0 ? Level.APPROX : Level.OK;
                return new Row("Hybrid mode", "editable vectors; Fireworks' image only where a format can't match (its editable copy kept hidden)", orig,
                        new Cell(l, why),
                        new Cell(l, why + (renders > 0 || approx > 0 ? "" : "; filters as images")),
                        new Cell(l, "native layers and live effects; masks, other effects and blends as Fireworks' images"),
                        new Cell(l, "native layers" + (renders > 0 ? "; " + n + " as Fireworks' image" : "")
                                + (approx > 0 ? "; " + approx + " approximated (rows below)" : "")));
            }
        }
    }

    /** Fills the size row (row 0) once the background measurement finishes. */
    void setSizes(Row row, String[] text) {
        if (model.rows.isEmpty() || model.rows.get(0) != row) return; // the table moved on to another page
        for (int i = 0; i < text.length && i < row.cells.length; i++) row.cells[i] = new Cell(Level.INFO, text[i]);
        model.fireTableRowsUpdated(0, 0);
    }

    /** Replaces a row's format cells once a background measurement finishes. */
    void setCells(Row row, Cell[] cells) {
        int i = model.rows.indexOf(row);
        if (i < 0) return; // the table moved on to another page
        System.arraycopy(cells, 0, row.cells, 0, Math.min(cells.length, row.cells.length));
        model.fireTableRowsUpdated(i, i);
    }

    void setRows(List<Row> rows, String heading) {
        model.rows = rows;
        model.fireTableDataChanged();
        fitRowHeights();
        title.setText(heading);
        modeNote.setText("");
        for (Row r : rows) if (r.item.endsWith(" mode")) { modeNote.setText(r.item + ": " + r.where + "."); modeNote.setToolTipText(MODE_HELP); }
        relayout();
    }

    private void relayout() {
        footer.revalidate();
        footer.repaint();
    }

    /** Centres each format's icon in its column; cheap, so it runs on every resize. */
    private void layoutExportRow() {
        int h = footer.getHeight();
        int x = 0;
        for (int c = 0; c < table.getColumnCount(); c++) {
            int w = table.getColumnModel().getColumn(c).getWidth();
            if (c == 0) {
                for (Component k : footer.getComponents()) {
                    Dimension d = k.getPreferredSize();
                    if ("hint1".equals(k.getName())) k.setBounds(x + 6, h / 2 - d.height, w - 12, d.height);
                    if ("hint2".equals(k.getName())) k.setBounds(x + 6, h / 2, w - 12, d.height);
                }
            } else if (c - 1 < icons.length && icons[c - 1] != null) {
                Dimension d = icons[c - 1].getPreferredSize();
                icons[c - 1].setBounds(x + (w - d.width) / 2, Math.max(1, (h - d.height) / 2), d.width, d.height);
            }
            x += w;
        }
    }

    private void fitRowHeights() {
        int h = table.getFontMetrics(table.getFont()).getHeight() + 10;
        if (table.getRowHeight() != h) table.setRowHeight(h);
    }

    // ---- building the rows ----------------------------------------------------------------------

    /** Which formats keep a layer's animation frames, and which of them play it. */
    static Row animationRow(SvgConverter.Issue is) {
        boolean playing = SvgConverter.ANIMATED.equals(is.result);
        String frames = is.feature.substring(0, is.feature.indexOf(' '));
        Cell svg = playing ? new Cell(Level.OK, "plays all " + frames + " frames (Fireworks' delays and looping)")
                           : new Cell(Level.APPROX, is.result + " (tick Animate frames to play them)");
        Cell boards = new Cell(Level.APPROX, "artboard per frame, not played");
        return new Row(cap(is.feature), is.path, new Cell(Level.INFO, frames + " frames"), svg,
                new Cell(Level.APPROX, playing ? "frame 1 only" : is.result), boards, boards, boards, boards);
    }

    static List<Row> rowsFor(Conversion.Page p, java.util.function.Predicate<String> supplied) {
        List<Row> rows = new ArrayList<>();
        for (SvgConverter.Issue is : p.issues) {
            Level l;
            switch (is.kind) {
                case DROPPED: l = Level.LOST; break;
                case INFO: l = Level.INFO; break;
                default: l = Level.APPROX;
            }
            if (is.feature.endsWith(" animation frames")) { rows.add(animationRow(is)); continue; }
            Cell c = new Cell(l, is.result);
            Cell sk = is.kind == SvgConverter.Kind.BITMAP ? new Cell(Level.APPROX, "Fireworks image, editable copy hidden") : c;
            // SketchWriter keeps dotted strokes as native round-cap dashes (soft dot edges left out).
            if (is.feature.toLowerCase(java.util.Locale.ROOT).startsWith("dotted stroke")) sk = new Cell(Level.OK, "native dotted stroke, editable (dots not soft)");
            if (colourAdjust(is.feature) && p.sketchRecolored.contains(is.path))
                sk = new Cell(Level.OK, "applied to the object's colours, which stay editable");
            Cell af = p.affinityAdjusted.contains(is.path) ? new Cell(Level.OK, "native adjustment layers, editable") : sk;
            Cell ai = colourAdjust(is.feature)
                    ? new Cell(Level.OK, "applied to the object's colours, which stay editable") : sk;
            rows.add(new Row(cap(is.feature), is.path, LIVE, c, c, ai, sk, af));
        }
        for (Map.Entry<String, String> b : p.blended.entrySet())
            rows.add(new Row("Blend mode " + cap(b.getValue()), b.getKey(), LIVE,
                    new Cell(Level.OK, "kept"),
                    p.pdfBlendsFromPicture() ? new Cell(Level.APPROX, "Fireworks image") : new Cell(Level.LOST, "drawn as Normal"),
                    illustratorBlend(b.getValue()) ? new Cell(Level.OK, "kept") : new Cell(Level.APPROX, "Fireworks image, editable copy hidden"),
                    new Cell(Level.OK, "kept"),
                    new Cell(Level.OK, "kept")));
        for (Map.Entry<String, List<String>> f : p.filtered.entrySet()) {
            String names = f.getValue().isEmpty() ? "Live effects" : String.join(", ", f.getValue());
            List<String> other = new ArrayList<>();
            boolean recol = p.sketchRecolored.contains(f.getKey());
            for (String n : f.getValue()) if (!nativeEffect(n) && !(recol && colourAdjust(n))) other.add(n);
            Cell sk = f.getValue().isEmpty() ? new Cell(Level.APPROX, "Fireworks image, editable copy hidden")
                    : other.isEmpty() ? new Cell(Level.OK, recol ? "colours adjusted, native effects, editable" : "native effect, editable")
                    : new Cell(Level.APPROX, "Fireworks image (because of " + String.join(", ", other) + "), editable copy hidden");
            rows.add(new Row(names, f.getKey(), LIVE,
                    new Cell(Level.OK, "live filter"),
                    new Cell(Level.APPROX, "bitmap"),
                    illustratorEffects(f.getValue()),
                    sk, p.affinityAdjusted.contains(f.getKey()) ? new Cell(Level.OK, "native adjustment layers and effects, editable") : sk));
        }
        if (!p.fonts.isEmpty()) {
            int missing = 0, added = 0;
            for (Map.Entry<String, Boolean> f : p.fonts.entrySet()) {
                if (supplied.test(f.getKey())) added++;
                else if (!f.getValue()) missing++;
            }
            String where = p.fonts.size() + " font" + (p.fonts.size() == 1 ? "" : "s") + (missing > 0 ? ", " + missing + " missing" : "") + " (see Fonts)";
            Cell svg = missing > 0 ? new Cell(Level.LOST, "editable; " + missing + " font" + (missing == 1 ? "" : "s") + " substituted")
                     : new Cell(Level.OK, added > 0 ? "editable; added fonts embedded" : "editable");
            Cell pdf = missing > 0 ? new Cell(Level.LOST, "outlines; " + missing + " substituted") : new Cell(Level.APPROX, "outlines");
            Cell sk = missing > 0 ? new Cell(Level.LOST, "editable; install " + missing + " font" + (missing == 1 ? "" : "s") + " where opened")
                    : new Cell(Level.OK, "editable (fonts must be installed)");
            // Illustrator: editable text (CS6 text engine), stroked, vertical and shifted text included (text on a path: outlines).
            Cell ai = missing > 0 ? new Cell(Level.LOST, "editable; install " + missing + " font" + (missing == 1 ? "" : "s") + " where opened")
                    : new Cell(Level.OK, "editable (fonts must be installed), including type on a path");
            rows.add(new Row("Text", where, EDITABLE, svg, pdf, ai, sk));
        }
        int slices = p.stats.getOrDefault("slices/hotspots", 0);
        if (slices > 0)
            rows.add(new Row("Slices", slices + " slice" + (slices == 1 ? "" : "s") + "/hotspot" + (slices == 1 ? "" : "s"), LIVE,
                    new Cell(Level.APPROX, "labelled rectangles in a hidden Web Layer"),
                    new Cell(Level.LOST, "not kept"),
                    new Cell(Level.APPROX, "named rectangles in a hidden Web Layer"),
                    new Cell(Level.OK, "slices with export settings"),
                    new Cell(Level.OK, "export slices (Slices panel)"),
                    new Cell(Level.APPROX, "hidden rectangles named \"Slice: file\"; scripts can't make export slices")));
        if (rows.isEmpty()) {
            Cell ok = new Cell(Level.OK, "converted");
            rows.add(new Row("Everything in this file", "", ok, ok, ok, ok, ok));
        }
        return Collections.unmodifiableList(rows);
    }

    /**
     * For a format the app can't draw (Illustrator, Sketch, Affinity): a look estimate from the table's rows,
     * counting the items that format approximates. Fireworks' own pictures, outlined text and invisible items
     * (slices) look exact, so they don't count.
     */
    static Cell lookEstimate(List<Row> found, int col) {
        int n = 0;
        for (Row r : found) {
            if (r.item.equals("Slices") || col >= r.cells.length) continue;
            Cell c = r.cells[col];
            if (c.level != Level.APPROX && c.level != Level.LOST) continue;
            if (c.text.startsWith("Fireworks image") || c.text.startsWith("outlines")) continue;
            n++;
        }
        return n == 0 ? new Cell(Level.OK, "not drawn here; no approximations")
            : new Cell(n > 5 ? Level.LOST : Level.APPROX, "not drawn here; " + n + " approximation" + (n == 1 ? "" : "s") + " (rows below)");
    }

    /** Blend modes the .ai export keeps native (Fireworks' colour burn differs from Illustrator's, so it uses the Fireworks image). */
    static boolean illustratorBlend(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z]", "").replace("colour", "color");
        return java.util.Set.of("normal", "multiply", "screen", "overlay", "softlight", "hardlight", "colordodge",
            "darken", "lighten", "difference", "exclusion", "hue", "saturation", "color", "luminosity").contains(n);
    }

    /** Fireworks colour adjustments (the .ai export applies them to the object's vector colours). */
    static boolean colourAdjust(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.startsWith("hue/saturation") || n.startsWith("brightness/contrast") || n.startsWith("levels")
            || n.startsWith("curves") || n.startsWith("invert");
    }

    /**
     * What the .ai export makes of an object's effects (as the writer does): shadows, glows, plain blurs as live
     * effects (an inner shadow as a dark inner glow), leading colour adjustments applied to the colours; anything
     * else makes the whole object Fireworks' image.
     */
    static Cell illustratorEffects(List<String> names) {
        if (names.isEmpty()) return new Cell(Level.APPROX, "Fireworks image, editable copy hidden");
        List<String> other = new ArrayList<>();
        boolean leading = true, inner = false;
        int adjusted = 0;
        for (String n : names) {
            String l = n.toLowerCase(java.util.Locale.ROOT);
            if (colourAdjust(n) && leading) { adjusted++; continue; }
            leading = false;
            if (l.contains("knock out") || !nativeEffect(n)) other.add(n);
            else if (l.contains("inner shadow")) inner = true;
        }
        if (!other.isEmpty())
            return new Cell(Level.APPROX, "Fireworks image (because of " + String.join(", ", other) + "), editable copy hidden");
        if (adjusted == names.size()) return new Cell(Level.OK, "applied to the object's colours, which stay editable");
        String t = "native live effects, editable" + (inner ? " (inner shadow as a dark inner glow)" : "")
            + (adjusted > 0 ? "; colour adjustments applied to its colours" : "");
        return new Cell(Level.OK, t);
    }

    /** Effects Sketch, Figma and Affinity draw natively: shadows, glows and plain blurs. */
    static boolean nativeEffect(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.contains("motion") || n.contains("radial") || n.contains("zoom")) return false;
        return n.contains("shadow") || n.contains("glow") || n.contains("blur");
    }

    private static String cap(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    static String esc(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    // ---- table plumbing ----------------------------------------------------------------------------

    private static final class Model extends AbstractTableModel {
        List<Row> rows = Collections.emptyList();
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return HEADERS.length; }
        @Override public String getColumnName(int c) { return HEADERS[c]; }
        @Override public Object getValueAt(int r, int c) { return c == 0 ? rows.get(r) : rows.get(r).cells[c - 1]; }
    }

    /**
     * Paints cells directly (bold item + grey path, or coloured mark + text) on one line. Much faster
     * than HTML labels, which re-parse their markup on every repaint.
     */
    private static final class Renderer extends JComponent implements TableCellRenderer {
        private Object value;
        private boolean selected;
        private Color bg, fg, selFg;
        private Font plain, bold;

        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean focus, int r, int c) {
            value = v; selected = sel;
            bg = sel ? t.getSelectionBackground() : (r % 2 == 0 ? t.getBackground() : new Color(0xf6f6f6));
            fg = t.getForeground(); selFg = t.getSelectionForeground();
            if (plain != t.getFont()) { plain = t.getFont(); bold = plain.deriveFont(Font.BOLD); }
            if (v instanceof Row) { Row row = (Row) v; setToolTipText(row.item + (row.where.isEmpty() ? "" : " — " + row.where)); }
            else setToolTipText(((Cell) v).text);
            return this;
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(bg);
            g.fillRect(0, 0, getWidth(), getHeight());
            Shape clip = g.getClip();
            g.clipRect(0, 0, getWidth() - 4, getHeight());
            int x = 6;
            FontMetrics fm = g.getFontMetrics(plain);
            int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
            if (value instanceof Row) {
                Row row = (Row) value;
                g.setFont(bold);
                g.setColor(selected ? selFg : fg);
                g.drawString(row.item, x, y);
                x += g.getFontMetrics().stringWidth(row.item) + 8;
                if (!row.where.isEmpty()) {
                    g.setFont(plain);
                    g.setColor(selected ? selFg : new Color(0x777777));
                    g.drawString(row.where, x, y);
                }
            } else if (value instanceof Cell) {
                Cell cell = (Cell) value;
                if (cell.fraction >= 0 && !selected) {
                    int bw = (int) Math.round((getWidth() - 6) * Math.min(1, cell.fraction));
                    Color c = cell.level.color;
                    g.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 48));
                    g.fillRect(2, 3, bw, getHeight() - 6);
                    g.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 140));
                    g.fillRect(2, getHeight() - 5, bw, 2);
                }
                if (!cell.level.mark.isEmpty()) {
                    g.setFont(bold);
                    g.setColor(selected ? selFg : cell.level.color);
                    g.drawString(cell.level.mark, x, y);
                    x += g.getFontMetrics().stringWidth(cell.level.mark) + 5;
                }
                g.setFont(plain);
                g.setColor(selected ? selFg : fg);
                g.drawString(cell.text, x, y);
            }
            g.setClip(clip);
        }
    }

    static TableColumn col(JTable t, int i) { return t.getColumnModel().getColumn(i); }
}
