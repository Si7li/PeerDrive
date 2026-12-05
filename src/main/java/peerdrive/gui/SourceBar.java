package peerdrive.gui;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.util.Map;
import javax.swing.JComponent;
import peerdrive.common.PeerId;
import peerdrive.peer.DownloadProgress;

/**
 * Progress bar of one download, split by source: one coloured segment per peer the chunks came from (plus the
 * chunks reused from the local copy), so the parallel download from several peers is visible.
 */
final class SourceBar extends JComponent {

    private static final long serialVersionUID = 1L;

    private static final Color[] PALETTE = {
        new Color(0x25, 0x63, 0xeb), new Color(0x16, 0xa3, 0x4a), new Color(0xd9, 0x77, 0x06),
        new Color(0x93, 0x33, 0xea), new Color(0xdb, 0x27, 0x77), new Color(0x08, 0x91, 0xb2),
        new Color(0x65, 0xa3, 0x0d), new Color(0xdc, 0x26, 0x26),
    };
    static final Color REUSED = new Color(0x9c, 0xa3, 0xaf);
    private static final Color EMPTY = new Color(0xe5, 0xe7, 0xeb);

    private DownloadProgress progress;

    SourceBar() {
        setPreferredSize(new Dimension(220, 14));
        setMinimumSize(new Dimension(60, 14));
    }

    static Color colorOf(PeerId source) {
        return PALETTE[(source.value() - 1) % PALETTE.length];
    }

    void setProgress(DownloadProgress newProgress) {
        this.progress = newProgress;
        repaint();
    }

    @Override
    protected void paintComponent(Graphics graphics) {
        Graphics2D g = (Graphics2D) graphics.create();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth();
            int h = getHeight();
            g.setColor(EMPTY);
            g.fillRoundRect(0, 0, w, h, 6, 6);
            if (progress == null || progress.total() == 0) {
                return;
            }
            double perChunk = (double) w / progress.total();
            double x = 0;
            x = segment(g, x, progress.reused() * perChunk, h, REUSED);
            for (Map.Entry<PeerId, Integer> e : progress.bySource().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey()).toList()) {
                x = segment(g, x, e.getValue() * perChunk, h, colorOf(e.getKey()));
            }
            if (progress.state() == DownloadProgress.State.FAILED) {
                g.setColor(Gui.BAD);
                g.drawRoundRect(0, 0, w - 1, h - 1, 6, 6);
            }
        } finally {
            g.dispose();
        }
    }

    private static double segment(Graphics2D g, double x, double width, int h, Color color) {
        if (width > 0) {
            g.setColor(color);
            g.fillRect((int) Math.round(x), 0, (int) Math.ceil(width), h);
        }
        return x + width;
    }
}
