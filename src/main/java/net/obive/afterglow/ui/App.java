package net.obive.afterglow.ui;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.view.FloatSize;
import com.github.weisj.jsvg.view.ViewBox;
import net.obive.afterglow.Conversion;
import net.obive.afterglow.svg.SvgConverter;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Desktop window: drop Fireworks PNGs, see the results, drag the SVG/PDF/AI out. Every file dropped goes in the
 * Files list; the selected file is shown, and selecting several combines their results and exports.
 */
public final class App extends JFrame {
    private static final Color OK = new Color(0x2e7d32), BAD = new Color(0xc62828);

    private final CardLayout cards = new CardLayout();
    private final JPanel center = new JPanel(cards);
    private final JLabel status = new JLabel(" ");
    private final JComboBox<SvgConverter.Mode> modeBox = new JComboBox<>(SvgConverter.Mode.values());
    private final javax.swing.JCheckBox animateBox = new javax.swing.JCheckBox("Animate frames");
    private final JComboBox<String> pageBox = new JComboBox<>();
    /** Zoom and scroll position shared by every preview, so tabs and the two-up view line up. */
    private final Preview.View view = new Preview.View();
    private final Preview svgView = new Preview(view), originalView = new Preview(view), pdfView = new Preview(view), sketchView = new Preview(view);
    private final Preview leftView = new Preview(view), rightView = new Preview(view);
    private static final String[] SOURCES = {"Fireworks original", "Converted SVG", "Converted PDF", "Converted Sketch"};
    private static final String NEEDS_SKETCH = "Requires Sketch to be installed";
    private final JComboBox<String> leftSource = new JComboBox<>(SOURCES), rightSource = new JComboBox<>(SOURCES);
    private BufferedImage shownOriginal;
    /** Shown in place of the original when Fireworks saved no picture of the current page. */
    private String originalMessage;
    private PdfPreview shownPdf;
    private BlendPreview shownSvg;
    /** Sketch's own 2x render of the Sketch export (sketchtool), when Sketch is installed. */
    private BufferedImage shownSketch;
    private double shownSketchDensity = 2;
    private BufferedImage shownSketch1x;
    private final JLabel zoomLabel = new JLabel("Fit");
    private final ResultGrid grid = new ResultGrid();
    private final List<ExportIcon> exportIcons = new ArrayList<>();

    private final DropHandler dropHandler = new DropHandler();
    /** True while one of our export icons is being dragged, so our own drop targets ignore it. */
    static volatile boolean draggingOut;
    private final FontPanel fontPanel;
    /** The conversion on show when one file is selected; null when none or several are. */
    private Conversion conv;
    private final FilesPanel filesPanel;
    /** Converts the files one at a time, so dropping many doesn't run out of memory. */
    private final java.util.concurrent.ExecutorService converter = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "convert");
        t.setDaemon(true);
        return t;
    });
    /**
     * Works out each page's previews and table rows right after the file converts, one page at a time, so a file
     * shows as done only when selecting it shows everything at once.
     */
    private final java.util.concurrent.ExecutorService measurer = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "measure");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    /** The size, match and editability rows of the table on show (one file), or null. */
    private ResultGrid.Row[] pageRows;
    /** The PDF bytes the PDF tab is showing, so it isn't reloaded on every update. */
    private byte[] shownPdfBytes;
    /** With several files selected: the converted ones, the table's measured rows and the merged rows. */
    private List<Doc> combinedDocs;
    private ResultGrid.Row[] combinedRows;
    private List<ResultGrid.Row> combinedFound;
    /** The file on show when one is selected. */
    private Doc shownDoc;
    /** True while the page menu is being refilled, so it doesn't show each page as it is added. */
    private boolean fillingPages;
    /** Bumped whenever the selection is shown again, so measurements for an older selection stop. */
    private volatile int selectionGen;
    private final JLabel failLabel = new JLabel("", SwingConstants.CENTER);
    private final JLabel multiLabel = new JLabel("", SwingConstants.CENTER);
    private final CardLayout topCards = new CardLayout();
    private final JPanel topPanel = new JPanel(topCards);

    /** One file in the Files list, with its conversion once it has run. */
    static final class Doc {
        final Path file;
        volatile Conversion conv;
        volatile Throwable error;
        ExportFiles exports;
        /** Bumped for each new conversion (other mode, fonts) so a stale result is dropped. */
        volatile int gen;
        volatile boolean removed;
        /** True while the converter is working on this file (false while it waits its turn). */
        volatile boolean running;
        /** What has been worked out for each page of the conversion, so selecting the file again is instant. */
        final Map<Conversion.Page, PageCache> cache = new java.util.concurrent.ConcurrentHashMap<>();
        Doc(Path file) { this.file = file; }
        PageCache cache(Conversion.Page p) { return cache.computeIfAbsent(p, k -> new PageCache()); }
        /** Converted, and every page's previews and table rows worked out. */
        boolean measured() {
            Conversion c = conv;
            if (c == null) return false;
            for (Conversion.Page p : c.pages) {
                PageCache pc = cache.get(p);
                if (pc == null || !pc.done) return false;
            }
            return true;
        }
        @Override public String toString() { return file.getFileName().toString(); }
    }

    /** One page's previews and measured rows, kept until the file is converted again. */
    static final class PageCache {
        /** Set by whoever measures the page first: the queue after converting, or showing it before the queue got there. */
        final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
        /** Everything below has been worked out. */
        volatile boolean done;
        /** Bytes of the original and each export, plain and gzip-compressed, by format; -1 = unknown. For adding up. */
        volatile long[] raw, gz;
        volatile BlendPreview svg;
        /** The PDF export's bytes; each showing gets its own {@link PdfPreview}, since the tab closes the one it replaces. */
        volatile byte[] pdf;
        volatile BufferedImage sketch, sketch1x;
        volatile double sketchDensity = 2;
        volatile String sketchMessage;
        volatile ResultGrid.Cell[] quality, edit;
        volatile String[] sizes;
    }
    /** One temp folder for the whole run; each conversion writes its export files in a folder inside it. */
    private Path tempRoot;
    /** The export files of the conversion on show, written once and shared by the size row, drags and Save. */
    private volatile ExportFiles exportFiles;

    /** File (Open…, and Exit off macOS) and Help (updates, and About off macOS). */
    private JMenuBar menuBar() {
        JMenuBar bar = new JMenuBar();
        JMenu file = new JMenu("File");
        JMenuItem open = new JMenuItem("Open…");
        open.setAccelerator(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_O, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()));
        open.addActionListener(e -> chooseFile());
        file.add(open);
        if (!System.getProperty("os.name", "").toLowerCase().contains("mac")) {
            file.addSeparator();
            JMenuItem exit = new JMenuItem("Exit");
            exit.addActionListener(e -> dispatchEvent(new java.awt.event.WindowEvent(this, java.awt.event.WindowEvent.WINDOW_CLOSING)));
            file.add(exit);
        }
        bar.add(file);
        bar.add(UpdateUi.helpMenu(this));
        return bar;
    }

    /**
     * The window and Dock/taskbar icon when run from Gradle or the command-line launcher (the packaged apps
     * get theirs from jpackage).
     */
    private void setAppIcon() {
        java.net.URL u = App.class.getResource("/net/obive/afterglow/icon.png");
        if (u == null) return;
        Image icon = Toolkit.getDefaultToolkit().getImage(u);
        setIconImage(icon);
        try {
            if (Taskbar.isTaskbarSupported() && Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_IMAGE)) Taskbar.getTaskbar().setIconImage(icon);
        } catch (UnsupportedOperationException | SecurityException ignored) { }
    }

    public App() {
        super("Afterglow");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setAppIcon();
        setTransferHandler(dropHandler);
        fontPanel = new FontPanel(this::reconvertAll, dropHandler);
        filesPanel = new FilesPanel(this::refreshSelection, this::removed, dropHandler);

        JButton open = new JButton("Open…");
        open.addActionListener(e -> chooseFile());
        modeBox.setSelectedItem(SvgConverter.Mode.HYBRID);
        modeBox.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean s, boolean f) {
                String n = v == null ? "" : v.toString();
                return super.getListCellRendererComponent(l, n.isEmpty() ? n : n.charAt(0) + n.substring(1).toLowerCase(), i, s, f);
            }
        });
        modeBox.setToolTipText(ResultGrid.MODE_HELP);
        modeBox.addActionListener(e -> reconvertAll());
        pageBox.addActionListener(e -> { if (!fillingPages) showPage(); });

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
        top.add(open);
        top.add(new JLabel("Mode:"));
        Dimension md = modeBox.getPreferredSize();
        modeBox.setPreferredSize(new Dimension(md.width + 24, md.height)); // some look and feels clip "Hybrid"
        top.add(modeBox);
        animateBox.setToolTipText("Keep every animation frame in the SVG and play them with the document's frame delays "
                + "(the preview, PDF and AI show frame 1)");
        animateBox.addActionListener(e -> reconvertAll());
        top.add(animateBox);
        top.add(new JLabel("Page:"));
        top.add(pageBox);
        pageBox.setEnabled(false);
        JButton features = new JButton("Features…");
        features.setToolTipText("Every Fireworks feature, and whether the converter fully supports it");
        features.addActionListener(e -> FeaturesDialog.show(this));
        top.add(features);
        afSlices.setToolTipText("<html>Affinity scripts can't make export slices. After running the Affinity script, pick the .af it saved:<br>"
                + "this writes a copy with the Fireworks slices added as real Affinity export slices.</html>");
        afSlices.addActionListener(e -> addAffinitySlices());
        // The .af export now carries the slices itself; the button stays for .af files made by the older script.
        if (Boolean.getBoolean("fw.afSlicesButton")) top.add(afSlices);

        setJMenuBar(menuBar());

        center.add(dropHint(), "empty");
        center.add(resultPanel(), "result");
        JLabel busy = new JLabel("Converting…", SwingConstants.CENTER);
        busy.setFont(busy.getFont().deriveFont(18f));
        center.add(busy, "busy");
        failLabel.setBorder(new EmptyBorder(20, 20, 20, 20));
        center.add(failLabel, "failed");

        for (Export.Format f : Export.Format.values()) {
            ExportIcon ic = new ExportIcon(f);
            exportIcons.add(ic);
            grid.setIcon(f, ic);
        }
        setExportEnabled(false);

        JPanel bottom = new JPanel(new BorderLayout());
        status.setBorder(new EmptyBorder(4, 10, 6, 10));
        bottom.add(status, BorderLayout.SOUTH);

        // Zoom controls at the right end of the toolbar.
        JPanel topRow = new JPanel(new BorderLayout());
        topRow.add(top, BorderLayout.CENTER);
        JComponent zoom = zoomBar();
        zoom.setBorder(new EmptyBorder(6, 0, 6, 8));
        topRow.add(zoom, BorderLayout.EAST);
        getContentPane().add(topRow, BorderLayout.NORTH);
        JSplitPane left = new JSplitPane(JSplitPane.VERTICAL_SPLIT, filesPanel, fontPanel);
        left.setResizeWeight(0.5);
        left.setContinuousLayout(true);
        left.setBorder(null);
        JSplitPane main = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, center);
        main.setResizeWeight(0);
        main.setContinuousLayout(true);
        getContentPane().add(main, BorderLayout.CENTER);
        getContentPane().add(bottom, BorderLayout.SOUTH);
        setSize(1200, 800);
        setLocationByPlatform(true);
    }

    private JComponent dropHint() {
        JLabel l = new JLabel("<html><div style='text-align:center'><span style='font-size:20pt'>Drop Fireworks PNGs here</span>"
                + "<br><br>or use Open… above. Pick a file in the Files list to see it,<br>or several to combine their results.</div></html>", SwingConstants.CENTER);
        l.setForeground(Color.GRAY);
        JPanel p = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(Color.LIGHT_GRAY);
                g2.setStroke(new BasicStroke(3, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1, new float[]{12, 10}, 0));
                g2.drawRoundRect(30, 30, getWidth() - 60, getHeight() - 60, 30, 30);
                g2.dispose();
            }
        };
        p.add(l);
        return p;
    }

    private JComponent resultPanel() {
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Fireworks original", originalView);
        tabs.addTab("Converted SVG", svgView);
        tabs.addTab("Converted PDF", pdfView);
        tabs.addTab("Converted Sketch", sketchView);
        if (SketchTool.find() == null) {
            int i = tabs.indexOfComponent(sketchView);
            tabs.setEnabledAt(i, false);
            tabs.setToolTipTextAt(i, NEEDS_SKETCH);
            // Not every look and feel greys out a disabled tab's title.
            JLabel title = new JLabel("Converted Sketch");
            title.setEnabled(false);
            tabs.setTabComponentAt(i, title);
        } else tabs.setToolTipTextAt(tabs.indexOfComponent(sketchView), "The Sketch export as Sketch itself draws it (sketchtool)");
        tabs.addTab("Side by side", twoUp());
        // Tables have their own drop handling, which would refuse files dropped on them.
        tabs.setTransferHandler(dropHandler);
        grid.setTransferHandlerForDrops(dropHandler);
        // Several files selected: no preview, just a note; the table below combines them.
        multiLabel.setForeground(Color.GRAY);
        multiLabel.setBorder(new EmptyBorder(20, 20, 20, 20));
        topPanel.add(tabs, "tabs");
        topPanel.add(multiLabel, "multi");
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, topPanel, grid);
        split.setResizeWeight(0.55);
        topPanel.setPreferredSize(new Dimension(900, 420));
        split.setContinuousLayout(true);
        return split;
    }

    /**
     * Buttons joined into one segmented bar, like the zoom buttons ([Select All | Clear | Remove]), at the
     * right of a row.
     */
    static JComponent buttonGroup(JButton... buttons) {
        JPanel bar = new JPanel();
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.setOpaque(false);
        int h = 0;
        for (int i = 0; i < buttons.length; i++) {
            JButton b = buttons[i];
            b.setFocusable(false);
            b.putClientProperty("JButton.buttonType", "segmented");
            b.putClientProperty("JButton.segmentPosition",
                    buttons.length == 1 ? "only" : i == 0 ? "first" : i == buttons.length - 1 ? "last" : "middle");
            b.setMargin(new Insets(2, 8, 2, 8));
            h = Math.max(h, b.getPreferredSize().height);
        }
        for (JButton b : buttons) {
            Dimension d = new Dimension(b.getPreferredSize().width, h);
            b.setPreferredSize(d); b.setMinimumSize(d); b.setMaximumSize(d);
            bar.add(b);
        }
        JPanel row = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 4));
        row.add(bar);
        // Never narrower than the bar, so the list's side can't be dragged so thin that it clips the buttons.
        Dimension p = row.getPreferredSize();
        row.setMinimumSize(p);
        return row;
    }

    /** Zoom out, zoom in, fit and 1:1 (one document pixel per screen pixel); the wheel zooms too, dragging scrolls. */
    private JComponent zoomBar() {
        JPanel bar = new JPanel();
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.setOpaque(false);
        JButton out = new JButton("\u2212"), in = new JButton("+"), fit = new JButton("Fit"), one = new JButton("1:1");
        out.setToolTipText("Zoom out (or scroll the mouse wheel over the preview)");
        in.setToolTipText("Zoom in (or scroll the mouse wheel over the preview)");
        fit.setToolTipText("Fit the whole page in the window");
        one.setToolTipText("Actual pixels: one Fireworks pixel per screen pixel");
        out.addActionListener(e -> visiblePreview().zoomBy(1 / 1.25));
        in.addActionListener(e -> visiblePreview().zoomBy(1.25));
        fit.addActionListener(e -> view.fit());
        one.addActionListener(e -> visiblePreview().actualPixels());
        String[] modes = {"1\u00d7", "2\u00d7", "Sharp (slow)"};
        JComboBox<String> px = new JComboBox<>(modes);
        px.setSelectedIndex(view.pixelScale == 1 ? 0 : view.pixelScale == 2 ? 1 : 2);
        px.setToolTipText("<html>How the converted SVG and PDF are drawn when zoomed in:<br>"
                + "<b>1\u00d7 / 2\u00d7 pixels</b>: rendered once at the page's own size (or twice it) and the pixels enlarged, "
                + "like Fireworks' zoom: instant<br>"
                + "<b>Sharp</b>: re-rendered at every zoom level (slow on pages with many effects)</html>");
        px.addActionListener(e -> { view.pixelScale = new int[]{1, 2, 0}[px.getSelectedIndex()]; view.changed(); });
        px.setFocusable(false);
        px.setFont(px.getFont().deriveFont(px.getFont().getSize2D() - 1));
        JLabel pxLabel = new JLabel("Preview resolution:");
        pxLabel.setToolTipText(px.getToolTipText());
        pxLabel.setLabelFor(px);
        pxLabel.setFont(px.getFont());
        pxLabel.setForeground(new Color(0x666666));
        // One segmented bar on macOS ([- | + | Fit | 1:1]), - and + half as wide as Fit and 1:1.
        String[] pos = {"first", "middle", "middle", "last"};
        JButton[] buttons = {out, in, fit, one};
        Dimension size = new Dimension(0, 0);
        for (int i = 0; i < buttons.length; i++) {
            JButton b = buttons[i];
            b.setFocusable(false);
            b.putClientProperty("JButton.buttonType", "segmented");
            b.putClientProperty("JButton.segmentPosition", pos[i]);
            b.setMargin(new Insets(2, 8, 2, 8));
            Dimension d = b.getPreferredSize();
            size = new Dimension(Math.max(size.width, d.width), Math.max(size.height, d.height));
        }
        // Half of Fit's width, but never narrower than the sign needs with the segment's own padding.
        out.setMargin(new Insets(2, 2, 2, 2)); in.setMargin(new Insets(2, 2, 2, 2));
        int natural = Math.max(out.getPreferredSize().width, in.getPreferredSize().width);
        Dimension half = new Dimension(Math.max(size.width / 2, natural), size.height);
        for (JButton b : buttons) {
            Dimension d = b == out || b == in ? half : size;
            b.setPreferredSize(d); b.setMinimumSize(d); b.setMaximumSize(d);
            b.setMargin(new Insets(2, 2, 2, 2));
        }
        out.setFont(out.getFont().deriveFont(Font.BOLD));
        in.setFont(in.getFont().deriveFont(Font.BOLD));
        zoomLabel.setFont(zoomLabel.getFont().deriveFont(Font.BOLD));
        zoomLabel.setToolTipText("Zoom level; Fit shows the whole page");
        Dimension zl = new Dimension(52, size.height);
        zoomLabel.setPreferredSize(zl); zoomLabel.setMinimumSize(zl); zoomLabel.setMaximumSize(zl);
        zoomLabel.setHorizontalAlignment(SwingConstants.RIGHT);
        view.onChange = () -> zoomLabel.setText(view.zoom <= 0 ? "Fit" : Math.round(view.zoom * 100 * visiblePreview().deviceScale()) + "%");
        bar.add(pxLabel); bar.add(Box.createHorizontalStrut(4)); bar.add(px);
        bar.add(Box.createHorizontalStrut(18));
        bar.add(zoomLabel); bar.add(Box.createHorizontalStrut(6));
        bar.add(out); bar.add(in); bar.add(fit); bar.add(one);
        px.setMaximumSize(px.getPreferredSize());
        return bar;
    }

    /** A preview on screen now (for the zoom buttons' centre and the screen's pixel density). */
    private Preview visiblePreview() {
        for (Preview p : new Preview[]{originalView, svgView, pdfView, sketchView, leftView, rightView}) if (p.isShowing()) return p;
        return originalView;
    }

    /** Two previews next to each other, each showing the original, the SVG or the PDF, zoomed and scrolled together. */
    private JComponent twoUp() {
        leftSource.setSelectedIndex(0);
        rightSource.setSelectedIndex(1);
        if (SketchTool.find() == null) for (JComboBox<String> c : List.of(leftSource, rightSource)) disableSketchItem(c);
        leftSource.addActionListener(e -> refreshTwoUp());
        rightSource.addActionListener(e -> refreshTwoUp());
        JPanel l = new JPanel(new BorderLayout()), r = new JPanel(new BorderLayout());
        l.add(leftSource, BorderLayout.NORTH); l.add(leftView, BorderLayout.CENTER);
        r.add(rightSource, BorderLayout.NORTH); r.add(rightView, BorderLayout.CENTER);
        JSplitPane sp = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, l, r);
        sp.setResizeWeight(0.5);
        sp.setContinuousLayout(true);
        return sp;
    }

    /** Without Sketch the "Converted Sketch" choice is shown greyed out (with the reason) and can't be picked. */
    private static void disableSketchItem(JComboBox<String> c) {
        int sk = 3;
        ListCellRenderer<? super String> base = c.getRenderer();
        c.setRenderer((list, value, index, selected, focus) -> {
            boolean off = index == sk;
            Component r = base.getListCellRendererComponent(list, value, index, selected && !off, focus && !off);
            r.setEnabled(!off);
            if (r instanceof JComponent) ((JComponent) r).setToolTipText(off ? NEEDS_SKETCH : null);
            return r;
        });
        int[] last = {c.getSelectedIndex()};
        c.addActionListener(e -> {
            if (c.getSelectedIndex() == sk) c.setSelectedIndex(last[0]);
            else last[0] = c.getSelectedIndex();
        });
    }

    private void refreshTwoUp() {
        show(leftView, leftSource.getSelectedIndex());
        show(rightView, rightSource.getSelectedIndex());
    }

    private void show(Preview v, int source) {
        if (source == 0) { v.setImage(shownOriginal); v.setMessage(originalMessage); }
        else if (source == 3) v.setImage(shownSketch, shownSketchDensity, shownSketch1x);
        else v.setVector(source == 1 ? shownSvg : shownPdf);
    }

    private void setOriginal(BufferedImage i, String whyNone) {
        shownOriginal = i;
        originalMessage = whyNone;
        originalView.setImage(i);
        originalView.setMessage(whyNone);
        refreshTwoUp();
    }

    /**
     * A Fireworks PNG holds a picture of one page only: the page that was open when it was saved. Other pages
     * get a note instead of that picture, which would sit beside a different page's conversion.
     */
    private void setOriginalFor(Conversion.Page p) {
        if (conv.flattened == null) { setOriginal(null, "This file has no Fireworks picture of its page."); return; }
        if (p.showsFlattened) { setOriginal(conv.flattened, null); return; }
        int saved = -1;
        for (int i = 0; i < conv.pages.size(); i++) if (conv.pages.get(i).showsFlattened) saved = i;
        setOriginal(null, "Fireworks only saves a picture of the page\nthat was open when the file was saved"
                + (saved >= 0 ? " (page " + (saved + 1) + ")" : "") + ".\nThere's no original to compare this page with.");
    }

    /** Renders the hidden previews in the background so their tabs show at once when picked. */
    private void prerenderHidden() {
        SwingUtilities.invokeLater(() -> {
            Preview vis = visiblePreview();
            if (!vis.isShowing()) return;
            Dimension size = vis.getSize();
            double ds = vis.deviceScale();
            for (Preview p : new Preview[]{originalView, svgView, pdfView, sketchView}) if (p != vis) p.prerender(size, ds);
            if (leftView.isShowing()) {
                Dimension tab = SwingUtilities.getAncestorOfClass(JSplitPane.class, leftView).getSize();
                if (tab.width > 0) size = tab;
            }
            Dimension half = new Dimension(size.width / 2 - 4, size.height - leftSource.getPreferredSize().height);
            for (Preview p : new Preview[]{leftView, rightView}) if (p != vis) p.prerender(half, ds);
        });
    }
    private void setSketch(BufferedImage i, double density, BufferedImage oneX) { shownSketch = i; shownSketchDensity = density; shownSketch1x = oneX; sketchView.setImage(i, density, oneX); refreshTwoUp(); prerenderHidden(); }
    private void setSvgPreview(BlendPreview d) { shownSvg = d; svgView.setVector(d); refreshTwoUp(); prerenderHidden(); }
    private void setPdf(PdfPreview d) {
        PdfPreview old = shownPdf;
        shownPdf = d;
        pdfView.setVector(d);
        refreshTwoUp();
        prerenderHidden();
        if (old != null && old != d) old.close();
    }

    // ---- conversion -------------------------------------------------------------------------

    private void chooseFile() {
        FileDialog fd = new FileDialog(this, "Open Fireworks PNGs", FileDialog.LOAD);
        fd.setFilenameFilter((dir, name) -> name.toLowerCase().endsWith(".png"));
        fd.setMultipleMode(true);
        fd.setVisible(true);
        List<Path> chosen = new ArrayList<>();
        for (File f : fd.getFiles()) chosen.add(f.toPath());
        addFiles(chosen);
    }

    private static String esc(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    public void open(Path file) { addFiles(Collections.singletonList(file)); }

    /**
     * Adds files to the Files list (a folder adds the PNGs in it), converts the new ones and selects
     * everything that was added, so one file shows on its own and several show combined. A file already
     * in the list is selected again rather than added twice; our own exports dragged back in are skipped.
     */
    void addFiles(List<Path> files) {
        List<Path> flat = new ArrayList<>();
        for (Path f : files) {
            Path a = f.toAbsolutePath().normalize();
            if (tempRoot != null && a.startsWith(tempRoot)) continue;
            if (Files.isDirectory(a)) {
                try (java.util.stream.Stream<Path> in = Files.list(a)) {
                    in.filter(x -> x.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".png"))
                      .sorted().forEach(flat::add);
                } catch (IOException ignored) { }
            } else flat.add(a);
        }
        List<Doc> pick = new ArrayList<>();
        for (Path f : flat) {
            Doc d = null;
            for (Doc o : filesPanel.all()) if (o.file.equals(f)) d = o;
            if (d == null) {
                d = new Doc(f);
                filesPanel.add(d);
                convert(d);
            }
            if (!pick.contains(d)) pick.add(d);
        }
        if (pick.isEmpty()) return;
        filesPanel.select(pick);
        refreshSelection();
    }

    /** Converts one file in the background with the current mode, animation and fonts. */
    private void convert(Doc d) {
        int gen = ++d.gen;
        d.conv = null;
        d.error = null;
        if (d.exports != null) d.exports.discard(); // out of date now
        d.exports = null;
        d.cache.clear();
        filesPanel.changed(d);
        SvgConverter.Options opt = new SvgConverter.Options();
        opt.mode = (SvgConverter.Mode) modeBox.getSelectedItem();
        opt.animate = animateBox.isSelected();
        converter.submit(() -> {
            if (d.gen != gen || d.removed) return; // superseded before it started
            d.running = true;
            SwingUtilities.invokeLater(() -> filesPanel.changed(d));
            Conversion c = null;
            Throwable err = null;
            try { c = Conversion.run(d.file, opt); } catch (Exception | Error e) { err = e; } finally { d.running = false; }
            final Conversion done = c;
            final Throwable failed = err;
            SwingUtilities.invokeLater(() -> {
                if (d.gen != gen || d.removed) return;
                d.conv = done;
                d.error = failed;
                d.exports = done == null ? null : new ExportFiles(done);
                if (done != null) for (Conversion.Page p : done.pages) measurer.submit(() -> measurePage(d, p));
                filesPanel.changed(d);
                if (filesPanel.selected().contains(d)) refreshSelection();
            });
        });
    }

    /** Mode, animation or fonts changed: every file is converted again. */
    private void reconvertAll() {
        List<Doc> all = filesPanel.all();
        if (all.isEmpty()) return;
        for (Doc d : all) convert(d);
        refreshSelection();
    }

    /** Files taken off the list. */
    private void removed(List<Doc> gone) {
        for (Doc d : gone) {
            d.removed = true;
            if (d.exports != null) d.exports.discard();
            d.exports = null;
        }
    }

    /** Shows what is selected in the Files list: nothing, one file, or several combined. */
    private void refreshSelection() {
        selectionGen++;
        List<Doc> sel = filesPanel.selected();
        if (sel.size() > 1) { showCombined(sel); return; }
        conv = null;
        shownDoc = null;
        pageRows = null;
        combinedDocs = null;
        exportFiles = null;
        setExportEnabled(false);
        pageBox.removeAllItems();
        pageBox.setEnabled(false);
        topCards.show(topPanel, "tabs");
        if (sel.isEmpty()) {
            setTitle("Afterglow");
            cards.show(center, "empty");
            fontPanel.setUsed(Collections.emptyMap());
            status.setText(filesPanel.all().isEmpty() ? " " : "Select a file in the Files list");
            return;
        }
        Doc d = sel.get(0);
        setTitle("Afterglow – " + d.file.getFileName());
        if (d.conv != null) { show(d); return; }
        fontPanel.setUsed(Collections.emptyMap());
        if (d.error == null) {
            cards.show(center, "busy");
            status.setText("Converting " + d.file.getFileName() + "…");
            return;
        }
        Throwable c = d.error;
        boolean notFw = c instanceof net.obive.afterglow.NotFireworksException;
        String summary = notFw ? ((net.obive.afterglow.NotFireworksException) c).summary : "Afterglow couldn't convert this file.";
        String detail = c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage();
        failLabel.setText("<html><body style='width:420px'><span style='font-size:14pt'><b>" + esc(d.file.getFileName().toString())
                + "</b></span><br><br>" + esc(summary) + "<br><br><span style='color:#808080'>Technical detail: " + esc(detail) + "</span></body></html>");
        cards.show(center, "failed");
        status.setText("Could not convert " + d.file.getFileName());
    }

    private void show(Doc d) {
        Conversion c = d.conv;
        conv = c;
        shownDoc = d;
        exportFiles = d.exports;
        fillingPages = true;
        try {
            pageBox.removeAllItems();
            for (Conversion.Page p : c.pages) pageBox.addItem(p.title);
        } finally {
            fillingPages = false;
        }
        pageBox.setEnabled(c.pages.size() > 1);

        showPage();
        cards.show(center, "result");
        setExportEnabled(true);
    }

    private void showPage() {
        Conversion.Page p = page();
        if (p == null || shownDoc == null) return;
        setOriginalFor(p);
        setSvgPreview(null);
        setSketch(null, 2, null);
        setPdf(null);
        shownPdfBytes = null;
        svgView.setMessage("Preparing the SVG…");
        pdfView.setMessage("Preparing the PDF…");
        sketchView.setMessage(SketchTool.find() == null ? NEEDS_SKETCH
            : p.showsFlattened ? "Waiting for Sketch to draw it…" : "Sketch draws only the page Fireworks saved an image of");
        List<ResultGrid.Row> found = ResultGrid.rowsFor(p, fontPanel::has);
        fontPanel.setUsed(p.fonts);
        long problems = found.stream().filter(r -> r.cells[1].level != ResultGrid.Level.OK || r.cells[2].level != ResultGrid.Level.OK).count();
        List<ResultGrid.Row> rows = new ArrayList<>();
        ResultGrid.Row sizeRow = ResultGrid.sizeRow();
        rows.add(sizeRow);
        ResultGrid.Row qualityRow = ResultGrid.qualityRow();
        rows.add(qualityRow);
        ResultGrid.Row editRow = ResultGrid.editabilityRow();
        rows.add(editRow);
        rows.add(ResultGrid.modeRow((SvgConverter.Mode) modeBox.getSelectedItem(), p));
        rows.addAll(found);
        grid.setRows(rows, problems == 0 ? "Everything converted" : "Not converted exactly (" + problems + ")");
        pageRows = new ResultGrid.Row[]{sizeRow, qualityRow, editRow};
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : p.stats.entrySet()) sb.append(e.getValue()).append(' ').append(e.getKey()).append(", ");
        status.setText(conv.source.getFileName() + ": " + (sb.length() > 2 ? sb.substring(0, sb.length() - 2) : "empty")
                + "  ·  preview drawn with JSVG; browsers and Illustrator may differ slightly");
        Doc d = shownDoc;
        paintPage(d, p);
        // Still waiting its turn in the queue: measure it now, since it's on show.
        if (!d.cache(p).started.get())
            new Thread(() -> measurePage(d, p), "measure-shown") {{ setDaemon(true); }}.start();
    }

    /** Puts what has been worked out for the page on show into the table and the previews. */
    private void paintPage(Doc d, Conversion.Page p) {
        if (shownDoc != d || page() != p || pageRows == null) return;
        PageCache pc = d.cache(p);
        if (pc.sizes != null) grid.setSizes(pageRows[0], pc.sizes);
        if (pc.quality != null) grid.setCells(pageRows[1], pc.quality);
        if (pc.edit != null) grid.setCells(pageRows[2], pc.edit);
        if (pc.svg != null && shownSvg != pc.svg) setSvgPreview(pc.svg);
        byte[] pdf = pc.pdf;
        if (pdf != null && shownPdfBytes != pdf) {
            shownPdfBytes = pdf;
            try { setPdf(new PdfPreview(pdf)); } catch (IOException e) { pdfView.setMessage("Could not show the PDF"); }
        }
        if (pc.sketch != null) { if (shownSketch != pc.sketch) setSketch(pc.sketch, pc.sketchDensity, pc.sketch1x); }
        else if (pc.sketchMessage != null) sketchView.setMessage(pc.sketchMessage);
    }

    /** A page has more results: update the Files list, and the table if the page or a selection with it is on show. */
    private void measured(Doc d, Conversion.Page p) {
        filesPanel.changed(d);
        paintPage(d, p);
        if (combinedDocs != null && combinedDocs.contains(d)) fillCombined();
    }

    /**
     * Works out one page's previews and table rows, off the Swing thread, keeping them in the page's cache:
     * the SVG preview, editability, the size of every export (writing the exports, ready for dragging), then how
     * closely the SVG, PDF and (when Sketch is installed) the Sketch export match Fireworks' own image. Each step
     * is shown as soon as it is done. Runs once per page; stops if the file is converted again or removed.
     */
    private void measurePage(Doc d, Conversion.Page p) {
        PageCache pc = d.cache(p);
        if (!pc.started.compareAndSet(false, true)) return;
        final Conversion c = d.conv;
        final ExportFiles files = d.exports;
        final int gen = d.gen;
        if (c == null || files == null || !c.pages.contains(p)) return;
        java.util.function.BooleanSupplier stale = () -> d.gen != gen || d.removed;
        Runnable update = () -> SwingUtilities.invokeLater(() -> measured(d, p));
        Export.Format[] fs = Export.Format.values();
        try {
            try { pc.svg = BlendPreview.prepare(p.svg); } catch (Exception | Error ignored) { } // splitting for blend modes takes a moment
            update.run();
            if (stale.getAsBoolean()) return;

            pc.edit = Editability.cells(c, p);
            update.run();

            // Sizes. Each export is written once, into the conversion's temp folder, and kept there: dragging an
            // icon out or saving hands over the same file instead of writing it again.
            String[] sizes = new String[fs.length];
            java.util.Arrays.fill(sizes, "measuring…");
            long[] raw = new long[fs.length], gz = new long[fs.length];
            java.util.Arrays.fill(raw, -1);
            java.util.Arrays.fill(gz, -1);
            for (int k = 0; k < fs.length; k++) {
                if (stale.getAsBoolean()) return;
                try {
                    byte[] b = Files.readAllBytes(fs[k] == Export.Format.PNG ? c.source : files.get(fs[k], p));
                    raw[k] = b.length;
                    gz[k] = gzipSize(b);
                    sizes[k] = human(raw[k]) + " (" + human(gz[k]) + ")" + (fs[k].wholeDocument() ? " (whole document)" : "");
                } catch (Exception | Error e) {
                    sizes[k] = "unknown";
                }
                pc.sizes = sizes.clone();
                update.run();
            }
            pc.raw = raw;
            pc.gz = gz;

            // Match with Fireworks.
            ResultGrid.Cell[] q = new ResultGrid.Cell[fs.length];
            q[0] = new ResultGrid.Cell(ResultGrid.Level.INFO, "reference");
            Path pdfFile = null;
            try { pdfFile = files.get(Export.Format.PDF, p); pc.pdf = Files.readAllBytes(pdfFile); } catch (Exception | Error ignored) { }
            BufferedImage ref = c.flattened;
            if (ref == null || !p.showsFlattened) {
                ResultGrid.Cell none = new ResultGrid.Cell(ResultGrid.Level.INFO, "no Fireworks image of this page to compare");
                for (int k = 1; k < q.length; k++) q[k] = none;
                pc.quality = q;
                return;
            }
            List<ResultGrid.Row> found = ResultGrid.rowsFor(p, fontPanel::has);
            int w = ref.getWidth(), h = ref.getHeight();
            for (int k = 3; k < q.length; k++) q[k] = ResultGrid.lookEstimate(found, k);
            q[2] = new ResultGrid.Cell(ResultGrid.Level.INFO, "measuring…");
            try { q[1] = Quality.cell(Quality.match(ref, Quality.renderSvg(svgFor(p, Export.Format.SVG), w, h)), ""); }
            catch (Exception | Error e) { q[1] = new ResultGrid.Cell(ResultGrid.Level.INFO, "could not be measured"); }
            pc.quality = q.clone();
            update.run();
            if (stale.getAsBoolean()) return;
            try { q[2] = Quality.cell(Quality.match(ref, Quality.renderPdf(pdfFile, w, h)), ""); }
            catch (Exception | Error e) { q[2] = new ResultGrid.Cell(ResultGrid.Level.INFO, "could not be measured"); }
            pc.quality = q.clone();
            update.run();
            if (SketchTool.find() != null && !stale.getAsBoolean()) {
                // Sketch installed: draw the Sketch export with Sketch itself and compare it like the SVG and PDF.
                ResultGrid.Cell estimate = q[4];
                q[4] = new ResultGrid.Cell(ResultGrid.Level.INFO, "measuring with Sketch…");
                pc.sketchMessage = "Sketch is drawing it…";
                pc.quality = q.clone();
                update.run();
                try {
                    BufferedImage[] sk = SketchTool.render(c);
                    if (sk == null) q[4] = estimate;
                    else {
                        q[4] = Quality.cell(Quality.match(ref, sk[0]), "");
                        pc.sketchDensity = sk[1] != null ? 2 : 1;
                        pc.sketch1x = sk[0];
                        pc.sketch = sk[1] != null ? sk[1] : sk[0];
                    }
                } catch (Exception | Error e) {
                    q[4] = estimate;
                    pc.sketchMessage = "Sketch couldn't draw it: " + e.getMessage();
                }
            }
            pc.quality = q;
        } finally {
            pc.done = true;
            update.run();
        }
    }

    // ---- several files selected ------------------------------------------------------------------

    /** The selected files that have converted, in list order. */
    private List<Doc> readySelection() {
        List<Doc> out = new ArrayList<>();
        for (Doc d : filesPanel.selected()) if (d.conv != null && d.exports != null) out.add(d);
        return out;
    }

    /**
     * Several files selected: one table that combines their rows (every page of each file), with sizes added
     * up and match and editability averaged; the export icons hand over the exports of all of them.
     */
    private void showCombined(List<Doc> sel) {
        conv = null;
        shownDoc = null;
        exportFiles = null;
        pageBox.removeAllItems();
        pageBox.setEnabled(false);
        List<Doc> ready = new ArrayList<>();
        int waiting = 0, failed = 0;
        for (Doc d : sel) {
            if (d.conv != null && d.exports != null) ready.add(d);
            else if (d.error != null) failed++;
            else waiting++;
        }
        setTitle("Afterglow – " + sel.size() + " files");
        multiLabel.setText("<html><div style='text-align:center'><span style='font-size:16pt'>" + sel.size() + " files selected</span><br><br>"
                + "The table below combines their results, and the export icons save or drag out the exports of all of them.<br>"
                + "Select a single file to preview it."
                + (waiting > 0 ? "<br><br>Still converting " + waiting + (waiting == 1 ? " file" : " files") + "; it joins the table when done." : "")
                + (failed > 0 ? "<br><br>" + failed + (failed == 1 ? " file" : " files") + " could not be converted and " + (failed == 1 ? "is" : "are") + " left out." : "")
                + "</div></html>");
        topCards.show(topPanel, "multi");
        cards.show(center, "result");
        setExportEnabled(!ready.isEmpty());

        Map<String, Boolean> fonts = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<String> labels = new ArrayList<>();
        List<List<ResultGrid.Row>> sets = new ArrayList<>();
        SvgConverter.Mode mode = (SvgConverter.Mode) modeBox.getSelectedItem();
        for (Doc d : ready) {
            for (int i = 0; i < d.conv.pages.size(); i++) {
                Conversion.Page p = d.conv.pages.get(i);
                fonts.putAll(p.fonts);
                List<ResultGrid.Row> rows = new ArrayList<>();
                rows.add(ResultGrid.modeRow(mode, p));
                rows.addAll(ResultGrid.rowsFor(p, fontPanel::has));
                sets.add(rows);
                labels.add(d.file.getFileName() + (d.conv.pages.size() > 1 ? " page " + (i + 1) : ""));
            }
        }
        fontPanel.setUsed(fonts);
        List<ResultGrid.Row> found = mergeRows(labels, sets);
        long problems = found.stream().filter(r -> !r.item.endsWith(" mode"))
                .filter(r -> r.cells[1].level != ResultGrid.Level.OK || r.cells[2].level != ResultGrid.Level.OK).count();
        List<ResultGrid.Row> rows = new ArrayList<>();
        ResultGrid.Row sizeRow = ResultGrid.sizeRow();
        ResultGrid.Row qualityRow = ResultGrid.qualityRow();
        ResultGrid.Row editRow = ResultGrid.editabilityRow();
        rows.add(sizeRow);
        rows.add(qualityRow);
        rows.add(editRow);
        rows.addAll(found);
        String n = ready.size() + " of " + sel.size() + " files";
        grid.setRows(rows, (problems == 0 ? "Everything converted" : "Not converted exactly (" + problems + ")") + " · " + n);
        status.setText(sel.size() + " files selected" + (waiting > 0 ? ", " + waiting + " still converting" : "")
                + (failed > 0 ? ", " + failed + " could not be converted" : ""));
        pageRows = null;
        combinedDocs = ready;
        combinedRows = new ResultGrid.Row[]{sizeRow, qualityRow, editRow};
        combinedFound = found;
        fillCombined();
    }

    /**
     * Fills the combined table's measured rows from the pages measured so far: sizes added up (the original and
     * whole-document formats once per file), match and editability averaged. Marked "so far" until every page is in.
     */
    private void fillCombined() {
        if (combinedDocs == null || combinedRows == null) return;
        Export.Format[] fs = Export.Format.values();
        int pages = 0, measuredPages = 0;
        double[] eSum = new double[fs.length], qSum = new double[fs.length];
        int[] eN = new int[fs.length], qN = new int[fs.length];
        long[] raw = new long[fs.length], gz = new long[fs.length];
        boolean anyCompared = false;
        for (Doc d : combinedDocs) {
            Conversion c = d.conv;
            if (c == null) continue;
            for (int i = 0; i < c.pages.size(); i++) {
                pages++;
                Conversion.Page p = c.pages.get(i);
                PageCache pc = d.cache.get(p);
                if (pc == null || !pc.done) continue;
                measuredPages++;
                boolean firstPage = i == 0;
                if (pc.edit != null)
                    for (int k = 1; k < fs.length; k++)
                        if ((k <= 2 || firstPage) && pc.edit[k].fraction >= 0) { eSum[k] += pc.edit[k].fraction; eN[k]++; }
                if (pc.raw != null)
                    for (int k = 0; k < fs.length; k++) {
                        if ((fs[k] == Export.Format.PNG || fs[k].wholeDocument()) && !firstPage) continue;
                        if (pc.raw[k] >= 0) { raw[k] += pc.raw[k]; gz[k] += pc.gz[k]; }
                    }
                if (pc.quality != null && p.showsFlattened && c.flattened != null) {
                    anyCompared = true;
                    for (int k : new int[]{1, 2, 4})
                        if (pc.quality[k].fraction >= 0) { qSum[k] += pc.quality[k].fraction; qN[k]++; }
                }
            }
        }
        boolean complete = measuredPages == pages;
        String sofar = complete ? "" : " so far";
        ResultGrid.Cell wait = new ResultGrid.Cell(ResultGrid.Level.INFO, "measuring…");
        String[] sizes = new String[fs.length];
        ResultGrid.Cell[] edit = new ResultGrid.Cell[fs.length], q = new ResultGrid.Cell[fs.length];
        for (int k = 0; k < fs.length; k++)
            sizes[k] = measuredPages == 0 ? "measuring…" : human(raw[k]) + " (" + human(gz[k]) + ") total" + sofar;
        edit[0] = new ResultGrid.Cell(ResultGrid.Level.INFO, "the Fireworks files");
        for (int k = 1; k < fs.length; k++) edit[k] = eN[k] == 0 ? wait : Editability.cell(eSum[k] / eN[k], " on average" + sofar);
        q[0] = new ResultGrid.Cell(ResultGrid.Level.INFO, "reference");
        ResultGrid.Cell none = new ResultGrid.Cell(ResultGrid.Level.INFO, "no Fireworks image to compare");
        for (int k = 1; k < fs.length; k++) {
            if (k == 1 || k == 2 || (k == 4 && qN[4] > 0)) {
                q[k] = qN[k] > 0 ? Quality.cell(qSum[k] / qN[k], " on average" + sofar) : complete && !anyCompared ? none : complete ? new ResultGrid.Cell(ResultGrid.Level.INFO, "could not be measured") : wait;
            } else q[k] = ResultGrid.lookEstimate(combinedFound, k);
        }
        grid.setSizes(combinedRows[0], sizes);
        grid.setCells(combinedRows[1], q);
        grid.setCells(combinedRows[2], edit);
    }

    /**
     * Merges the rows of several files into one table: rows with the same item become one row showing the
     * worst result any file had in each format, and naming the files it came from.
     */
    private static List<ResultGrid.Row> mergeRows(List<String> labels, List<List<ResultGrid.Row>> sets) {
        Map<String, ResultGrid.Cell[]> cells = new java.util.LinkedHashMap<>();
        Map<String, java.util.LinkedHashSet<String>> from = new java.util.HashMap<>();
        Map<String, String> firstWhere = new java.util.HashMap<>();
        for (int i = 0; i < sets.size(); i++) {
            for (ResultGrid.Row r : sets.get(i)) {
                ResultGrid.Cell[] have = cells.get(r.item);
                if (have == null) {
                    cells.put(r.item, r.cells.clone());
                    firstWhere.put(r.item, r.where);
                    from.put(r.item, new java.util.LinkedHashSet<>());
                } else {
                    for (int c = 0; c < have.length && c < r.cells.length; c++)
                        if (rank(r.cells[c].level) > rank(have[c].level)) have[c] = r.cells[c];
                }
                from.get(r.item).add(labels.get(i));
            }
        }
        List<ResultGrid.Row> out = new ArrayList<>();
        for (Map.Entry<String, ResultGrid.Cell[]> e : cells.entrySet()) {
            List<String> names = new ArrayList<>(from.get(e.getKey()));
            String where;
            if (e.getKey().endsWith(" mode")) where = firstWhere.get(e.getKey());
            else if (names.size() == 1) {
                String w = firstWhere.get(e.getKey());
                where = names.get(0) + (w == null || w.isEmpty() ? "" : " · " + w);
            } else {
                where = "in " + names.size() + ": " + String.join(", ", names.subList(0, Math.min(3, names.size())))
                        + (names.size() > 3 ? ", …" : "");
            }
            out.add(new ResultGrid.Row(e.getKey(), where, e.getValue()));
        }
        return out;
    }

    private static int rank(ResultGrid.Level l) {
        switch (l) {
            case LOST: return 3;
            case APPROX: return 2;
            case OK: return 1;
            default: return 0;
        }
    }

    /** Every export file of one format for a file: the original, one per page, or one for the whole document. */
    private List<File> exportsOf(Doc d, Export.Format f) throws IOException {
        if (f == Export.Format.PNG) return Collections.singletonList(d.file.toFile());
        if (f.wholeDocument()) return Collections.singletonList(d.exports.get(f, d.conv.pages.get(0)).toFile());
        List<File> out = new ArrayList<>();
        for (Conversion.Page p : d.conv.pages) out.add(d.exports.get(f, p).toFile());
        return out;
    }

    /** What an export icon hands over: the page on show for one file, or every export of every selected file. */
    private List<File> exportFilesFor(Export.Format f) throws IOException {
        if (conv != null) return Collections.singletonList(exportTemp(f));
        List<File> out = new ArrayList<>();
        for (Doc d : readySelection()) out.addAll(exportsOf(d, f));
        return out;
    }

    private static long gzipSize(byte[] b) throws IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(bo) {{ def.setLevel(9); }}) { gz.write(b); }
        return bo.size();
    }

    /** Saves one format's exports of every selected file into a folder the user picks. */
    private void saveAllAs(Export.Format f) {
        List<File> files;
        try {
            files = exportFilesFor(f);
        } catch (IOException | RuntimeException ex) {
            JOptionPane.showMessageDialog(this, "Could not export: " + ex.getMessage(), "Save failed", JOptionPane.ERROR_MESSAGE);
            return;
        }
        if (files.isEmpty()) return;
        File dir = chooseFolder("Choose a folder for the " + files.size() + " " + f.description + (files.size() == 1 ? "" : "s"));
        if (dir == null) return;
        List<String> clash = new ArrayList<>();
        for (File src : files) if (new File(dir, src.getName()).exists()) clash.add(src.getName());
        if (!clash.isEmpty() && JOptionPane.showConfirmDialog(this,
                clash.size() + (clash.size() == 1 ? " file already exists" : " files already exist") + " in " + dir.getName() + ":\n"
                        + String.join("\n", clash.subList(0, Math.min(8, clash.size()))) + (clash.size() > 8 ? "\n…" : "") + "\n\nReplace "
                        + (clash.size() == 1 ? "it?" : "them?"),
                "Replace files?", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        try {
            for (File src : files)
                Files.copy(src.toPath(), new File(dir, src.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            status.setText("Saved " + files.size() + " file" + (files.size() == 1 ? "" : "s") + " in " + dir);
        } catch (IOException | RuntimeException ex) {
            JOptionPane.showMessageDialog(this, "Could not save: " + ex.getMessage(), "Save failed", JOptionPane.ERROR_MESSAGE);
        }
    }

    private File chooseFolder(String title) {
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac")) {
            System.setProperty("apple.awt.fileDialogForDirectories", "true");
            try {
                FileDialog fd = new FileDialog(this, title, FileDialog.LOAD);
                Doc first = filesPanel.selected().isEmpty() ? null : filesPanel.selected().get(0);
                if (first != null && first.file.getParent() != null) fd.setDirectory(first.file.getParent().toString());
                fd.setVisible(true);
                return fd.getFile() == null ? null : new File(fd.getDirectory(), fd.getFile());
            } finally {
                System.setProperty("apple.awt.fileDialogForDirectories", "false");
            }
        }
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle(title);
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        return fc.showSaveDialog(this) == JFileChooser.APPROVE_OPTION ? fc.getSelectedFile() : null;
    }

    private static String sizeText(byte[] b) throws IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(bo) {{ def.setLevel(9); }}) { gz.write(b); }
        return human(b.length) + " (" + human(bo.size()) + ")";
    }

    private static String human(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format("%.0f KB", n / 1024.0);
        return String.format("%.1f MB", n / 1048576.0);
    }

    private Conversion.Page page() {
        if (conv == null || conv.pages.isEmpty()) return null;
        int i = Math.max(0, pageBox.getSelectedIndex());
        return conv.pages.get(Math.min(i, conv.pages.size() - 1));
    }

    private String exportName(Export.Format f) {
        return exportName(conv, f, Math.max(0, pageBox.getSelectedIndex()));
    }

    private static String exportName(Conversion c, Export.Format f, int page) {
        String n = c.baseName;
        if (c.pages.size() > 1 && !f.wholeDocument()) n += "-page" + (page + 1);
        return n.replaceAll("[\\\\/:*?\"<>|]", "_") + "." + f.ext;
    }

    /** Writes the export into a per-conversion temp folder (for dragging) and returns it. */
    private File exportTemp(Export.Format f) throws IOException {
        if (f == Export.Format.PNG) return conv.source.toFile(); // drag out the original as-is
        return exportFiles.get(f, page()).toFile();
    }

    private synchronized Path tempRoot() throws IOException {
        if (tempRoot == null) {
            tempRoot = Files.createTempDirectory("afterglow");
            tempRoot.toFile().deleteOnExit();
        }
        return tempRoot;
    }

    /**
     * A conversion's export files, each written once in the background (by the size row) or on first use, and
     * then kept, so a drag or Save that comes after the size row has measured a format doesn't write it again.
     * A caller that needs a file another thread is still writing waits for that write instead of starting one.
     * A new conversion (another file, other fonts, another mode) gets a new set.
     */
    private final class ExportFiles {
        private final Conversion conv;
        private final Map<String, java.util.concurrent.CompletableFuture<Path>> files = new java.util.concurrent.ConcurrentHashMap<>();
        private Path dir;
        private volatile boolean discarded;

        ExportFiles(Conversion conv) { this.conv = conv; }

        /** Deletes the files and their folder; a write still under way deletes its file when it finishes. */
        void discard() {
            discarded = true;
            for (java.util.concurrent.CompletableFuture<Path> f : files.values()) {
                Path out = f.getNow(null);
                if (out != null) quietDelete(out);
            }
            synchronized (this) { if (dir != null) quietDelete(dir); }
        }

        private void quietDelete(Path f) {
            try { Files.deleteIfExists(f); } catch (IOException ignored) { } // the folder may still hold a file being written
        }

        Path get(Export.Format f, Conversion.Page p) throws IOException {
            int page = conv.pages.indexOf(p);
            String key = f.wholeDocument() ? f.name() : f.name() + "#" + page;
            java.util.concurrent.CompletableFuture<Path> mine = new java.util.concurrent.CompletableFuture<>();
            java.util.concurrent.CompletableFuture<Path> had = files.putIfAbsent(key, mine);
            if (had == null) {
                try {
                    Path out = dir().resolve(exportName(conv, f, page));
                    out.toFile().deleteOnExit();
                    if (f.wholeDocument()) Export.writeDocument(conv, f, out);
                    else Export.write(svgFor(p, f), p.title, f, out);
                    mine.complete(out);
                    if (discarded) { quietDelete(out); quietDelete(dir()); }
                } catch (IOException | RuntimeException | Error e) {
                    files.remove(key, mine); // let the next caller try again
                    mine.completeExceptionally(e);
                    throw e;
                }
                return mine.join();
            }
            try {
                return had.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable t = e.getCause();
                if (t instanceof IOException) throw (IOException) t;
                if (t instanceof RuntimeException) throw (RuntimeException) t;
                if (t instanceof Error) throw (Error) t;
                throw new IOException(t);
            }
        }

        private synchronized Path dir() throws IOException {
            if (dir == null) {
                dir = Files.createTempDirectory(tempRoot(), "conversion");
                dir.toFile().deleteOnExit();
            }
            return dir;
        }
    }

    /** The SVG export embeds the fonts the user dropped in; PDF/AI use them through Java instead. */
    private String svgFor(Conversion.Page p, Export.Format f) {
        return f == Export.Format.SVG ? fontPanel.embed(p.svg, p.fonts.keySet()) : f == Export.Format.PDF ? p.pdfSvg() : p.svg;
    }

    private void saveAs(Export.Format f) {
        if (conv == null) { saveAllAs(f); return; }
        FileDialog fd = new FileDialog(this, "Save " + f.description, FileDialog.SAVE);
        fd.setDirectory(conv.source.toAbsolutePath().getParent().toString());
        fd.setFile(exportName(f));
        fd.setVisible(true);
        if (fd.getFile() == null) return;
        String name = fd.getFile();
        if (!name.toLowerCase().endsWith("." + f.ext)) name += "." + f.ext;
        Path out = new File(fd.getDirectory(), name).toPath();
        try {
            Files.copy(exportTemp(f).toPath(), out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            status.setText("Saved " + out);
        } catch (IOException | RuntimeException ex) {
            JOptionPane.showMessageDialog(this, "Could not save: " + ex.getMessage(), "Save failed", JOptionPane.ERROR_MESSAGE);
        }
    }

    private final JButton afSlices = new JButton("Add Slices to .af…");

    private void setExportEnabled(boolean on) {
        for (ExportIcon i : exportIcons) i.setEnabled(on);
        afSlices.setEnabled(on);
    }

    /** Adds this file's slices to an .af document the Affinity script saved; writes NAME-slices.af beside it. */
    private void addAffinitySlices() {
        if (conv == null) return;
        FileDialog fd = new FileDialog(this, "Pick the Affinity document the script saved", FileDialog.LOAD);
        fd.setDirectory(System.getProperty("user.home") + java.io.File.separator + "Desktop");
        fd.setFile(conv.baseName + ".af");
        fd.setFilenameFilter((d, n) -> n.toLowerCase(java.util.Locale.ROOT).endsWith(".af"));
        fd.setVisible(true);
        if (fd.getFile() == null) return;
        Path doc = java.nio.file.Paths.get(fd.getDirectory(), fd.getFile());
        Path out = doc.resolveSibling(doc.getFileName().toString().replaceFirst("(?i)\\.af$", "") + "-slices.af");
        try {
            net.obive.afterglow.affinityscript.AffinityWriter aw = net.obive.afterglow.affinityscript.AffinityWriter.of(conv.fw);
            aw.mode(conv.mode);
            java.util.List<net.obive.afterglow.affinityscript.AffinityWriter.Slice> sl = aw.slices(conv.baseName);
            if (sl.isEmpty()) { JOptionPane.showMessageDialog(this, "This Fireworks file has no slices."); return; }
            Files.write(out, net.obive.afterglow.af.AffinitySlices.add(Files.readAllBytes(doc), sl));
            JOptionPane.showMessageDialog(this, "Wrote " + out.getFileName() + " with " + sl.size() + " slice" + (sl.size() == 1 ? "" : "s") + ".");
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Could not add slices: " + ex.getMessage(), "Affinity slices", JOptionPane.ERROR_MESSAGE);
        }
    }

    // ---- drop target --------------------------------------------------------------------------

    private final class DropHandler extends TransferHandler {
        @Override public boolean canImport(TransferSupport s) {
            // Lists and tables would highlight the cell under the pointer; the drop is for the whole window.
            if (s.isDrop()) s.setShowDropLocation(false);
            // Our own export icons being dragged out are not something to open.
            return !draggingOut && s.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
        }
        @Override public boolean importData(TransferSupport s) {
            try {
                @SuppressWarnings("unchecked")
                List<File> files = (List<File>) s.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
                if (files.isEmpty()) return false;
                // Font files go to the font list; everything else goes in the Files list.
                List<Path> fonts = new ArrayList<>(), docs = new ArrayList<>();
                for (File f : files) (FontPanel.isFontFile(f.toPath()) ? fonts : docs).add(f.toPath());
                // Ignore drops of our own exports back onto the window.
                if (tempRoot != null) docs.removeIf(p -> p.toAbsolutePath().startsWith(tempRoot));
                if (fonts.isEmpty() && docs.isEmpty()) return false;
                if (!fonts.isEmpty()) fontPanel.addFonts(fonts, true); // converts the listed files again
                if (!docs.isEmpty()) SwingUtilities.invokeLater(() -> addFiles(docs));
                return true;
            } catch (UnsupportedFlavorException | IOException e) {
                return false;
            }
        }
    }

    // ---- preview ------------------------------------------------------------------------------

    /**
     * Shows an SVG document or a bitmap scaled to fit, over a checkerboard. Rendering the SVG is slow
     * (filters, big embedded bitmaps), so it is rendered off the Swing thread into a cached image;
     * while the window is being resized the old image is stretched, and the real render follows
     * once resizing pauses.
     */
    /**
     * A page preview. All previews share one {@link View}, so zoom and scroll stay the same across the tabs
     * and the two sides of the two-up view. The mouse wheel zooms around the pointer; dragging scrolls.
     */
    static final class Preview extends JComponent {
        /** Zoom and scroll position shared by several previews. */
        static final class View {
            /** Logical screen pixels per document pixel; 0 = fit the page in the window. */
            double zoom;
            /** Document point shown at the centre of each preview (when zoomed in further than fit). */
            double cx, cy;
            /**
             * Vector previews: render at most this many pixels per page pixel and enlarge those pixels past it,
             * like Fireworks' zoom (1 or 2); 0 = re-render sharp at every zoom level.
             */
            int pixelScale = 2;
            Runnable onChange;
            private final List<Preview> previews = new ArrayList<>();

            void fit() { zoom = 0; changed(); }

            void changed() {
                for (Preview p : previews) p.repaint();
                if (onChange != null) onChange.run();
            }
        }

        /** Largest render kept in memory: vector pages are rendered whole up to this size, then enlarged. */
        private static final long MAX_PIXELS = 16L << 20;
        /**
         * Most device pixels per page pixel a vector render uses; past it the render is enlarged. JSVG's blur
         * filters need buffers that grow with the square of the zoom, so very deep zooms ran out of memory.
         * Lowered further for this preview if a render still runs out of memory.
         */
        private double maxVectorScale = 8;
        private final View view;
        private VectorContent svg;
        private BufferedImage img;
        private double imgDensity = 1;
        /** The same picture drawn at 1x by its maker (Sketch), shown instead of img in "1x pixels" mode. */
        private BufferedImage img1x;
        /** The picture the cache was last drawn from (img or img1x). */
        private BufferedImage shownImg;
        /** Rendered content: the part (cacheX, cacheY, cacheW x cacheH) of the page drawn at cacheFullW x cacheFullH device pixels. */
        private BufferedImage cache;
        private int cacheFullW, cacheFullH, cacheX, cacheY, cacheW, cacheH, generation;
        private int[] pending;               // fullW, fullH, x, y, w, h of the render asked for
        /** GPU copy of the cache: scaling it while resizing is far cheaper than scaling the BufferedImage. */
        private java.awt.image.VolatileImage gpu;
        private BufferedImage gpuSource;
        private final Timer debounce = new Timer(300, e -> renderAsync());
        private Point dragFrom;
        private static final TexturePaint CHECKER;
        static {
            BufferedImage c = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = c.createGraphics();
            g.setColor(Color.WHITE); g.fillRect(0, 0, 16, 16);
            g.setColor(new Color(0xdddddd)); g.fillRect(8, 0, 8, 8); g.fillRect(0, 8, 8, 8);
            g.dispose();
            CHECKER = new TexturePaint(c, new Rectangle(0, 0, 16, 16));
        }

        Preview(View view) {
            this.view = view;
            view.previews.add(this);
            debounce.setRepeats(false);
            addMouseWheelListener(e -> zoomAt(Math.pow(1.25, -e.getPreciseWheelRotation()), e.getX(), e.getY()));
            MouseAdapter drag = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { dragFrom = e.getPoint(); }
                @Override public void mouseReleased(MouseEvent e) { dragFrom = null; }
                @Override public void mouseDragged(MouseEvent e) {
                    if (dragFrom == null || view.zoom <= 0) return;
                    view.cx -= (e.getX() - dragFrom.x) / view.zoom;
                    view.cy -= (e.getY() - dragFrom.y) / view.zoom;
                    dragFrom = e.getPoint();
                    clampCentre();
                    view.changed();
                }
            };
            addMouseListener(drag);
            addMouseMotionListener(drag);
        }

        /** Shown in the middle while there is nothing to draw (e.g. "Rendering the PDF…"). */
        private String message;
        /** Repaints the "Rendering…" badge while a render is on its way. */
        private final Timer busyTick = new Timer(350, e -> { if (busy()) repaint(); else ((Timer) e.getSource()).stop(); });

        void setMessage(String m) { message = m; repaint(); }

        void setVector(VectorContent d) { if (d != null && d == svg) return; svg = d; img = null; shownImg = null; invalidateCache(); }
        void setImage(BufferedImage i) { setImage(i, 1); }
        /** density: image pixels per page pixel (2 for a 2x render). */
        void setImage(BufferedImage i, double density) { setImage(i, density, null); }
        /** oneX: the same picture at 1x (density 1), used when the pixel mode asks for 1x pixels. */
        void setImage(BufferedImage i, double density, BufferedImage oneX) {
            if (i != null && i == img && density == imgDensity && oneX == img1x) return;   // same content: keep the render
            img = i; imgDensity = density; img1x = oneX; shownImg = null; svg = null; invalidateCache();
        }

        /** The picture to draw: at most as many pixels per page pixel as the pixel mode shows (like the SVG and PDF). */
        private BufferedImage pickImage() {
            return img1x != null && view.pixelScale > 0 && view.pixelScale < imgDensity ? img1x : img;
        }

        /** A render was asked for and hasn't arrived yet. */
        private boolean busy() {
            int[] p = pending;
            if (p == null) return false;
            return cache == null || cacheFullW != p[0] || cacheFullH != p[1] || cacheX != p[2] || cacheY != p[3] || cacheW != p[4] || cacheH != p[5];
        }

        /**
         * Starts this (hidden) preview's render as if it were shown at the given size, so switching to it is
         * instant. Hidden tabs have no size of their own until shown.
         */
        void prerender(Dimension size, double deviceScale) {
            if (isShowing() || size.width <= 0 || size.height <= 0 || (svg == null && img == null)) return;
            setSize(size);
            BufferedImage scratch = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = scratch.createGraphics();
            g.scale(deviceScale, deviceScale);
            g.setClip(0, 0, 1, 1);
            try { paintPreview(g); } finally { g.dispose(); }
        }

        private void invalidateCache() {
            generation++;
            maxVectorScale = 8;
            cache = null;
            pending = null;
            cacheFullW = cacheFullH = 0;
            repaint();
        }

        /** Content size in document units. */
        private float[] contentSize() {
            if (svg != null) { FloatSize s = svg.size(); return new float[]{s.width, s.height}; }
            if (img != null) return new float[]{(float) (img.getWidth() / imgDensity), (float) (img.getHeight() / imgDensity)};
            return null;
        }

        private double fitScale(float[] wh) {
            int pad = 16;
            return Math.min(4, Math.min((getWidth() - 2 * pad) / wh[0], (getHeight() - 2 * pad) / wh[1]));
        }

        private double scale(float[] wh) { return view.zoom > 0 ? view.zoom : fitScale(wh); }

        /** Device pixels per logical pixel on this preview's screen (2 on Retina). */
        double deviceScale() {
            GraphicsConfiguration gc = getGraphicsConfiguration();
            return gc == null ? 1 : gc.getDefaultTransform().getScaleX();
        }

        /** Where the page is drawn, in logical pixels. */
        private Rectangle target() {
            float[] wh = contentSize();
            if (wh == null) return null;
            double s = scale(wh);
            if (s <= 0) return null;
            int dw = Math.max(1, (int) Math.round(wh[0] * s)), dh = Math.max(1, (int) Math.round(wh[1] * s));
            int x = view.zoom <= 0 || dw <= getWidth() ? (getWidth() - dw) / 2 : (int) Math.round(getWidth() / 2.0 - view.cx * s);
            int y = view.zoom <= 0 || dh <= getHeight() ? (getHeight() - dh) / 2 : (int) Math.round(getHeight() / 2.0 - view.cy * s);
            return new Rectangle(x, y, dw, dh);
        }

        /** Keeps the page on screen: no scrolling past its edges. */
        private void clampCentre() {
            float[] wh = contentSize();
            if (wh == null || view.zoom <= 0) return;
            double hw = getWidth() / 2.0 / view.zoom, hh = getHeight() / 2.0 / view.zoom;
            view.cx = hw * 2 >= wh[0] ? wh[0] / 2.0 : Math.max(hw, Math.min(wh[0] - hw, view.cx));
            view.cy = hh * 2 >= wh[1] ? wh[1] / 2.0 : Math.max(hh, Math.min(wh[1] - hh, view.cy));
        }

        /** Zooms by f, keeping the document point under (px, py) where it is. */
        void zoomAt(double f, int px, int py) {
            float[] wh = contentSize();
            Rectangle r = target();
            if (wh == null || r == null) return;
            double s = scale(wh);
            double ds = deviceScale();
            double s2 = Math.max(Math.min(fitScale(wh), 0.05), Math.min(32 / ds, s * f));
            // Zooming out past the fit size goes back to fit.
            if (f < 1 && s2 <= fitScale(wh)) { view.fit(); return; }
            double docX = (px - r.x) / s, docY = (py - r.y) / s;
            view.zoom = s2;
            view.cx = docX + (getWidth() / 2.0 - px) / s2;
            view.cy = docY + (getHeight() / 2.0 - py) / s2;
            clampCentre();
            view.changed();
        }

        void zoomBy(double f) { zoomAt(f, getWidth() / 2, getHeight() / 2); }

        /** One document pixel per device pixel, keeping the centre where it is. */
        void actualPixels() {
            float[] wh = contentSize();
            if (wh == null) return;
            if (view.zoom <= 0) { view.cx = wh[0] / 2.0; view.cy = wh[1] / 2.0; }
            view.zoom = 1 / deviceScale();
            clampCentre();
            view.changed();
        }

        /**
         * One render thread for all previews. A render takes ~0.3-1 s, so requests made while one is
         * running are coalesced: only the newest is rendered next, and stale ones are dropped.
         */
        private static final java.util.concurrent.ExecutorService RENDERER =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "preview-render");
                    t.setDaemon(true);
                    t.setPriority(Thread.MIN_PRIORITY);
                    return t;
                });
        private final java.util.concurrent.atomic.AtomicReference<int[]> request = new java.util.concurrent.atomic.AtomicReference<>();

        private void renderAsync() {
            final int[] p = pending;
            if (p == null) return;
            final int gen = generation;
            final VectorContent d = svg;
            final BufferedImage src = shownImg != null ? shownImg : img;
            int[] req = {gen};
            request.set(req);
            RENDERER.execute(() -> {
                if (request.get() != req) return; // a newer request superseded this one
                long t0 = System.nanoTime();
                BufferedImage out;
                boolean oom = false;
                try {
                    if (d != null) out = d.render(p[0], p[1], p[2], p[3], p[4], p[5]);
                    else {
                        out = new BufferedImage(p[4], p[5], BufferedImage.TYPE_INT_ARGB_PRE);
                        Graphics2D g = out.createGraphics();
                        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                        g.translate(-p[2], -p[3]);
                        if (src != null) g.drawImage(src, 0, 0, p[0], p[1], null);
                        g.dispose();
                    }
                } catch (OutOfMemoryError ex) {
                    out = null;
                    oom = true;
                } catch (RuntimeException ex) {
                    out = new BufferedImage(Math.max(1, p[4]), Math.max(1, p[5]), BufferedImage.TYPE_INT_ARGB_PRE);
                    Graphics2D g = out.createGraphics();
                    g.setColor(BAD);
                    g.drawString("Preview failed: " + ex, 10, 20);
                    g.dispose();
                }
                BufferedImage done = out;
                boolean lowMemory = oom;
                if (TIMING) System.err.printf("render %dx%d of %dx%d: %.0f ms%n", p[4], p[5], p[0], p[1], (System.nanoTime() - t0) / 1e6);
                SwingUtilities.invokeLater(() -> {
                    if (gen != generation) return; // content changed meanwhile
                    if (lowMemory) {
                        // Try again at half the resolution, enlarged on screen.
                        float[] wh = contentSize();
                        if (wh != null) maxVectorScale = Math.max(0.25, Math.min(maxVectorScale, p[0] / wh[0]) / 2);
                        pending = null;
                        repaint();
                        return;
                    }
                    cache = done;
                    cacheFullW = p[0]; cacheFullH = p[1]; cacheX = p[2]; cacheY = p[3]; cacheW = p[4]; cacheH = p[5];
                    repaint();
                });
            });
        }

        private java.awt.image.VolatileImage gpuCopy() {
            GraphicsConfiguration gc = getGraphicsConfiguration();
            if (gc == null || cache == null) return null;
            try {
                for (int attempt = 0; attempt < 2; attempt++) {
                    if (gpu == null || gpu.getWidth() != cache.getWidth() || gpu.getHeight() != cache.getHeight()) {
                        if (gpu != null) gpu.flush();
                        gpu = gc.createCompatibleVolatileImage(cache.getWidth(), cache.getHeight(), Transparency.TRANSLUCENT);
                        gpuSource = null;
                    }
                    int st = gpu.validate(gc);
                    if (st == java.awt.image.VolatileImage.IMAGE_INCOMPATIBLE) { gpu.flush(); gpu = null; continue; }
                    if (st == java.awt.image.VolatileImage.IMAGE_RESTORED || gpuSource != cache) {
                        Graphics2D vg = gpu.createGraphics();
                        vg.setComposite(AlphaComposite.Src);
                        vg.drawImage(cache, 0, 0, null);
                        vg.dispose();
                        gpuSource = cache;
                    }
                    if (!gpu.contentsLost()) return gpu;
                }
            } catch (RuntimeException ignored) { }
            return null;
        }

        private static boolean contains(int x, int y, int w, int h, Rectangle v) {
            return v.x >= x && v.y >= y && v.x + v.width <= x + w && v.y + v.height <= y + h;
        }

        private static final boolean TIMING = Boolean.getBoolean("fw.previewTiming");

        @Override protected void paintComponent(Graphics g0) {
            long t0 = System.nanoTime();
            try { paintPreview(g0); }
            finally { if (TIMING) System.err.printf("paint %.1f ms%n", (System.nanoTime() - t0) / 1e6); }
        }

        private void paintPreview(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setColor(new Color(0x9a9a9a));
            g.fillRect(0, 0, getWidth(), getHeight());
            Rectangle r = target();
            int cursor = view.zoom > 0 ? Cursor.MOVE_CURSOR : Cursor.DEFAULT_CURSOR;
            if (getCursor().getType() != cursor) setCursor(Cursor.getPredefinedCursor(cursor));
            if (r == null) {
                if (message != null) {
                    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    g.setColor(Color.WHITE);
                    FontMetrics fm = g.getFontMetrics();
                    String[] lines = message.split("\n"); // one centred line each
                    int y = getHeight() / 2 - (lines.length - 1) * fm.getHeight() / 2;
                    for (String line : lines) {
                        g.drawString(line, (getWidth() - fm.stringWidth(line)) / 2, y);
                        y += fm.getHeight();
                    }
                }
                g.dispose();
                return;
            }
            g.setPaint(CHECKER);
            g.fillRect(r.x, r.y, r.width, r.height);
            // Device pixels (Retina / Windows scaling).
            double ds = g.getTransform().getScaleX();
            int pw = (int) Math.round(r.width * ds), ph = (int) Math.round(r.height * ds);
            // Size the page is rendered at: the screen size, or less for vector pixel previews and very deep zooms.
            float[] wh = contentSize();
            // JSVG needs about 30 bytes per pixel of the whole page at the render size (its filters work on
            // whole objects, not the visible part), so the page's render size is capped by a pixel budget.
            // The whole page is rendered at once (up to MAX_PIXELS), so scrolling never waits for a render.
            double budget = Math.min(MAX_PIXELS, Runtime.getRuntime().maxMemory() / 64.0);
            double maxK = Math.min(maxVectorScale, Math.sqrt(budget / ((double) wh[0] * wh[1])));
            if (view.pixelScale > 0) maxK = Math.min(view.pixelScale, maxK);
            int fw = pw, fh = ph;
            if (svg != null && pw > wh[0] * maxK) {
                fw = Math.max(1, (int) Math.round(wh[0] * maxK));
                fh = Math.max(1, (int) Math.round(wh[1] * maxK));
            }
            if (img != null) {
                BufferedImage im = pickImage();
                if (im != shownImg) { boolean first = shownImg == null; shownImg = im; if (!first) invalidateCache(); }
            }
            if (img != null && pw >= shownImg.getWidth()) {
                // Enlarged bitmap: show its pixels as crisp squares, like Fireworks.
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
                g.drawImage(shownImg, r.x, r.y, r.width, r.height, null);
                g.dispose();
                return;
            }
            if (cache != null) {
                if (cacheFullW == pw && cacheFullH == ph) {
                    // Exact size: draw device pixels 1:1, no scaling work.
                    Graphics2D d = (Graphics2D) g.create();
                    d.translate(r.x, r.y);
                    d.scale(1 / ds, 1 / ds);
                    d.drawImage(cache, cacheX, cacheY, null);
                    d.dispose();
                } else {
                    // Mid-resize or mid-zoom: cheap stretch of the last render until the new one is ready.
                    double kx = r.width / (double) cacheFullW, ky = r.height / (double) cacheFullH;
                    Graphics2D d = (Graphics2D) g.create();
                    d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, view.pixelScale > 0 && cacheFullW < pw
                            ? RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    d.translate(r.x + cacheX * kx, r.y + cacheY * ky);
                    d.scale(kx, ky);
                    java.awt.image.VolatileImage v = gpuCopy();
                    d.drawImage(v != null ? v : cache, 0, 0, null);
                    d.dispose();
                }
            }
            // The visible part of the page, in device pixels from its top left.
            Rectangle vis = r.intersection(new Rectangle(0, 0, getWidth(), getHeight()));
            if (vis.isEmpty()) { g.dispose(); return; }
            vis = new Rectangle((int) Math.floor((vis.x - r.x) * ds), (int) Math.floor((vis.y - r.y) * ds),
                    (int) Math.ceil(vis.width * ds), (int) Math.ceil(vis.height * ds));
            if (fw != pw) {
                // In the render's own pixels.
                double k = fw / (double) pw;
                vis = new Rectangle((int) Math.floor(vis.x * k), (int) Math.floor(vis.y * k),
                        (int) Math.ceil(vis.width * k) + 1, (int) Math.ceil(vis.height * k) + 1);
            }
            vis = vis.intersection(new Rectangle(0, 0, fw, fh));
            boolean covered = cache != null && cacheFullW == fw && cacheFullH == fh && contains(cacheX, cacheY, cacheW, cacheH, vis);
            boolean asked = pending != null && pending[0] == fw && pending[1] == fh && contains(pending[2], pending[3], pending[4], pending[5], vis);
            if (!covered && !asked) {
                int[] want;
                if ((long) fw * fh <= MAX_PIXELS) want = new int[]{fw, fh, 0, 0, fw, fh};
                else {
                    // Zoomed far in: render what is visible plus half a screen around it, for scrolling.
                    Rectangle m = new Rectangle(vis.x - vis.width / 2, vis.y - vis.height / 2, vis.width * 2, vis.height * 2)
                            .intersection(new Rectangle(0, 0, fw, fh));
                    want = new int[]{fw, fh, m.x, m.y, m.width, m.height};
                }
                pending = want;
                if (cache == null) { debounce.stop(); renderAsync(); } // first render: no waiting
                else debounce.restart();
            }
            if (busy()) {
                // Feedback while the render is on its way: a small badge in the bottom left corner.
                if (!busyTick.isRunning() && isShowing()) busyTick.start();
                String dots = "...".substring(0, (int) (System.currentTimeMillis() / 350 % 4));
                String t = "Rendering" + dots;
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                FontMetrics fm = g.getFontMetrics();
                int bw = fm.stringWidth("Rendering...") + 16, bh = fm.getHeight() + 6, bx = 8, by = getHeight() - bh - 8;
                g.setColor(new Color(0, 0, 0, 150));
                g.fillRoundRect(bx, by, bw, bh, bh, bh);
                g.setColor(Color.WHITE);
                g.drawString(t, bx + 8, by + 3 + fm.getAscent());
            }
            g.dispose();
        }
    }

    // ---- drag-out export icons -------------------------------------------------------------------

    final class ExportIcon extends JLabel {
        final Export.Format format;

        ExportIcon(Export.Format f) {
            this.format = f;
            setIcon(new DocIcon(f.label, color(f), false));
            setDisabledIcon(new DocIcon(f.label, color(f), true));
            setText("." + f.ext);
            setHorizontalTextPosition(SwingConstants.CENTER);
            setVerticalTextPosition(SwingConstants.BOTTOM);
            setToolTipText(f == Export.Format.AFFINITY_SCRIPT
                    ? "<html>Affinity script (.js): run it from Affinity's Scripting panel (Window &gt; Scripting) and Affinity builds<br>"
                      + "the document itself and saves it as an .af on the Desktop. A fallback for the .af icon.<br>"
                      + "Drag it out, or click to choose where to save it.</html>"
                    : "<html>Drag to Finder/Explorer or another app to save the " + f.description
                    + ",<br>or click to choose where to save it.</html>");
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setTransferHandler(new TransferHandler() {
                @Override public int getSourceActions(JComponent c) { return COPY; }
                @Override protected Transferable createTransferable(JComponent c) {
                    try {
                        List<File> f = exportFilesFor(format);
                        if (f.isEmpty()) return null;
                        draggingOut = true;
                        return new FileTransferable(f);
                    } catch (IOException | RuntimeException ex) {
                        status.setText("Export failed: " + ex.getMessage());
                        return null;
                    }
                }
                @Override protected void exportDone(JComponent source, Transferable data, int action) {
                    draggingOut = false;
                    if (action != NONE && data != null) status.setText("Saved " + format.description + " by drag and drop");
                }
            });
            MouseAdapter m = new MouseAdapter() {
                private Point down;
                @Override public void mousePressed(MouseEvent e) { down = e.getPoint(); }
                @Override public void mouseDragged(MouseEvent e) {
                    if (!isEnabled() || down == null) return;
                    if (down.distance(e.getPoint()) > 5) {
                        down = null;
                        getTransferHandler().exportAsDrag(ExportIcon.this, e, TransferHandler.COPY);
                    }
                }
                @Override public void mouseReleased(MouseEvent e) {
                    if (isEnabled() && down != null && contains(e.getPoint())) saveAs(format);
                    down = null;
                }
            };
            addMouseListener(m);
            addMouseMotionListener(m);
        }

        private Color color(Export.Format f) {
            switch (f) {
                case PDF: return new Color(0xd32f2f);
                case AI: return new Color(0xe65100);
                case PNG: return new Color(0x2e7d32);
                case SKETCH: return new Color(0xf9a825);
                case AFFINITY: return new Color(0x6a1b9a);
                case AFFINITY_SCRIPT: return new Color(0x8e24aa);
                default: return new Color(0x1565c0);
            }
        }
    }

    static final class FileTransferable implements Transferable {
        private final List<File> files;
        FileTransferable(File f) { files = Collections.singletonList(f); }
        FileTransferable(List<File> f) { files = new ArrayList<>(f); }
        @Override public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[]{DataFlavor.javaFileListFlavor}; }
        @Override public boolean isDataFlavorSupported(DataFlavor f) { return DataFlavor.javaFileListFlavor.equals(f); }
        @Override public Object getTransferData(DataFlavor f) throws UnsupportedFlavorException {
            if (!isDataFlavorSupported(f)) throw new UnsupportedFlavorException(f);
            return files;
        }
    }

    /** A small document icon with a folded corner and a coloured format label. */
    static final class DocIcon implements Icon {
        private final String label;
        private final Color color;
        private final boolean disabled;
        DocIcon(String label, Color color, boolean disabled) { this.label = label; this.color = color; this.disabled = disabled; }
        @Override public int getIconWidth() { return 44; }
        @Override public int getIconHeight() { return 54; }
        @Override public void paintIcon(Component c, Graphics g0, int x, int y) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (disabled) g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.35f));
            int w = 38, h = 50, fold = 11, ox = x + 3, oy = y + 2;
            Polygon page = new Polygon(new int[]{ox, ox + w - fold, ox + w, ox + w, ox},
                    new int[]{oy, oy, oy + fold, oy + h, oy + h}, 5);
            g.setColor(Color.WHITE);
            g.fill(page);
            g.setColor(new Color(0x8a8a8a));
            g.draw(page);
            g.setColor(new Color(0xe0e0e0));
            g.fillPolygon(new int[]{ox + w - fold, ox + w - fold, ox + w}, new int[]{oy, oy + fold, oy + fold}, 3);
            g.setColor(new Color(0x8a8a8a));
            g.drawPolygon(new int[]{ox + w - fold, ox + w - fold, ox + w}, new int[]{oy, oy + fold, oy + fold}, 3);
            g.setColor(color);
            g.fillRoundRect(ox - 3, oy + h - 22, w + 2, 15, 5, 5);
            g.setColor(Color.WHITE);
            float fs = 11;
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 11));
            while (fs > 6 && g.getFontMetrics().stringWidth(label) > w) g.setFont(g.getFont().deriveFont(fs -= 0.5f)); // "SKETCH"
            FontMetrics fm = g.getFontMetrics();
            g.drawString(label, ox - 2 + (w - fm.stringWidth(label)) / 2, oy + h - 11);
            g.dispose();
        }
    }

    // ---- entry point -----------------------------------------------------------------------------

    /** Aqua on macOS, Windows on Windows, GTK on Linux desktops (Java reports Metal there). */
    static void setNativeLookAndFeel() {
        String laf = UIManager.getSystemLookAndFeelClassName();
        if (laf.endsWith("MetalLookAndFeel") && System.getProperty("os.name", "").toLowerCase().contains("linux"))
            laf = "com.sun.java.swing.plaf.gtk.GTKLookAndFeel";
        try {
            UIManager.setLookAndFeel(laf);
        } catch (Exception e) {
            System.err.println("Could not use the native look and feel (" + laf + "): " + e);
        }
    }

    public static void main(String[] args) {
        System.setProperty("apple.awt.application.name", "Afterglow");
        System.setProperty("apple.laf.useScreenMenuBar", "true");
        SwingUtilities.invokeLater(() -> {
            setNativeLookAndFeel();
            App app = new App();
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_OPEN_FILE)) {
                // Files dropped on the Dock icon or opened with the app on macOS.
                Desktop.getDesktop().setOpenFileHandler(e -> {
                    List<Path> files = new ArrayList<>();
                    for (File f : e.getFiles()) files.add(f.toPath());
                    SwingUtilities.invokeLater(() -> app.addFiles(files));
                });
            }
            app.setVisible(true);
            List<Path> files = new ArrayList<>();
            for (String a : args) if (!a.startsWith("-")) files.add(new File(a).toPath());
            if (!files.isEmpty()) app.addFiles(files);
            UpdateUi.startup(app);
        });
    }
}
