package net.obive.afterglow.ui;

import com.github.weisj.jsvg.view.FloatSize;

import java.awt.image.BufferedImage;

/** Vector page content a preview can render sharp at any zoom: the converted SVG or the exported PDF. */
interface VectorContent {
    /** Page size in document units (Fireworks pixels). */
    FloatSize size();

    /** Renders the part (x, y, w, h) of the page drawn at fullW x fullH pixels, as premultiplied ARGB. */
    BufferedImage render(int fullW, int fullH, int x, int y, int w, int h);
}
