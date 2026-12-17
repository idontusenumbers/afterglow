package net.obive.afterglow;

import java.io.IOException;

/**
 * The file is not a Fireworks PNG. {@link #summary} is a plain sentence for anyone; {@link #getMessage} the
 * technical reason.
 */
public class NotFireworksException extends IOException {
    public final String summary;

    public NotFireworksException(String summary, String technical) {
        super(technical);
        this.summary = summary;
    }
}
