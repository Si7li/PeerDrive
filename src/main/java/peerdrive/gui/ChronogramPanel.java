package peerdrive.gui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Stroke;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.JComponent;
import javax.swing.ToolTipManager;
import peerdrive.clock.Ordering;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.events.EventFormat;
import peerdrive.events.EventRecord;

/**
 * Swing view of a {@link ChronogramModel} (PROJECT_PLAN.md M1.7): one horizontal line per process, events as
 * dots labelled with their name and date, messages as arrows, Ricart–Agrawala waiting periods and critical
 * sections as coloured bands.
 *
 * <p>Hover an event for its details; click it to colour every other event by its causal relation to it
 * (blue: happened before, red: happened after, faded: concurrent), computed from the vector clocks.
 */
public final class ChronogramPanel extends JComponent {

    private static final long serialVersionUID = 1L;

    /** Text shown under each dot. */
    public enum Labels {
        LAMPORT,
        VECTOR,
        NONE
    }

    private static final int LEFT = 64;
    private static final int RIGHT = 40;
    private static final int TOP = 44;
    private static final int ROW = 104;
    private static final int LEGEND = 34;
    private static final int DOT = 5;

    static final Color BACKGROUND = Color.WHITE;
    static final Color LINE = new Color(0x55, 0x5b, 0x66);
    static final Color TEXT = new Color(0x1f, 0x23, 0x29);
    static final Color MUTED = new Color(0x8a, 0x91, 0x9c);
    static final Color APP = new Color(0x6b, 0x72, 0x80);
    static final Color REQUEST = new Color(0xd9, 0x77, 0x06);
    static final Color REPLY = new Color(0x15, 0x80, 0x3d);
    static final Color OTHER = new Color(0x7c, 0x3a, 0xed);
    static final Color CS = new Color(0xdc, 0x26, 0x26);
    static final Color WAITING = new Color(0xf5, 0x9e, 0x0b);
    static final Color PAST = new Color(0x25, 0x63, 0xeb);
    static final Color FUTURE = new Color(0xdc, 0x26, 0x26);

    private ChronogramModel model = new ChronogramModel();
    private ChronogramModel.Layout layout = ChronogramModel.Layout.LAMPORT;
    private Labels labels = Labels.LAMPORT;
    private EventRecord selected;
    private EventRecord hovered;
    private Consumer<EventRecord> selectionListener = e -> { };

    private final Font nameFont = new Font(Font.SANS_SERIF, Font.BOLD, 11);
    private final Font dateFont = new Font(Font.MONOSPACED, Font.PLAIN, 10);
    private final Font processFont = new Font(Font.SANS_SERIF, Font.BOLD, 13);

    public ChronogramPanel() {
        setOpaque(true);
        setBackground(BACKGROUND);
        ToolTipManager.sharedInstance().registerComponent(this);
        MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                select(eventAt(e.getPoint()));
            }

            @Override
            public void mouseMoved(MouseEvent e) {
                EventRecord now = eventAt(e.getPoint());
                if (now != hovered) {
                    hovered = now;
                    repaint();
                }
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
    }

    // ------------------------------------------------------------------ state

    public ChronogramModel model() {
        return model;
    }

    /** Replaces the model (a new run). */
    public void setModel(ChronogramModel newModel) {
        this.model = newModel;
        this.selected = null;
        this.hovered = null;
        changed();
    }

    /** Call after adding events to the model. */
    public void changed() {
        revalidate();
        repaint();
    }

    public void setLayoutMode(ChronogramModel.Layout newLayout) {
        this.layout = newLayout;
        changed();
    }

    public void setLabels(Labels newLabels) {
        this.labels = newLabels;
        changed();
    }

    public EventRecord selected() {
        return selected;
    }

    /** Selects an event (or none) and scrolls it into view. */
    public void select(EventRecord event) {
        selected = event;
        revalidate();
        if (event != null) {
            Point p = position(event);
            scrollRectToVisible(new Rectangle(p.x - 120, p.y - 60, 240, 120));
        }
        repaint();
        selectionListener.accept(event);
    }

    public void onSelection(Consumer<EventRecord> listener) {
        this.selectionListener = listener;
    }

    // --------------------------------------------------------------- geometry

    /** Column width: wide enough for the widest label under a dot. */
    private int columnWidth() {
        FontMetrics fm = getFontMetrics(dateFont);
        int widest = getFontMetrics(nameFont).stringWidth("e10.99");
        if (labels != Labels.NONE) {
            for (EventRecord e : model.events()) {
                widest = Math.max(widest, fm.stringWidth(dateLabel(e)));
            }
        }
        int min = layout == ChronogramModel.Layout.LAMPORT ? 44 : 34;
        return Math.max(min, widest + 10);
    }

    private Point position(EventRecord event) {
        return new Point(LEFT + model.column(event, layout) * columnWidth(), TOP + model.row(event.process()) * ROW);
    }

    private int rowY(PeerId process) {
        return TOP + model.row(process) * ROW;
    }

    @Override
    public Dimension getPreferredSize() {
        int columns = Math.max(model.columns(layout), 8);
        int rows = Math.max(model.processes().size(), 1);
        int width = Math.max(LEFT + (columns + 1) * columnWidth() + RIGHT, legendWidth() + 20);
        return new Dimension(width, TOP + (rows - 1) * ROW + 52 + LEGEND);
    }

    private EventRecord eventAt(Point point) {
        EventRecord best = null;
        double bestDistance = 10;
        for (EventRecord e : model.events()) {
            double d = position(e).distance(point);
            if (d <= bestDistance) {
                best = e;
                bestDistance = d;
            }
        }
        return best;
    }

    @Override
    public String getToolTipText(MouseEvent mouse) {
        EventRecord e = eventAt(mouse.getPoint());
        if (e == null) {
            return null;
        }
        return "<html><b>" + e.name() + "</b> on " + e.process() + " &nbsp; " + EventFormat.label(e)
                + "<br>Lamport date (" + e.process().value() + "," + e.lamport() + ")"
                + "<br>vector " + peerdrive.clock.VectorClock.format(e.vector())
                + "<br>" + escape(EventFormat.body(e))
                + "<br><i>click: show what happened before / after it</i></html>";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ---------------------------------------------------------------- drawing

    @Override
    protected void paintComponent(Graphics graphics) {
        Graphics2D g = (Graphics2D) graphics.create();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(getBackground());
            Rectangle clip = g.getClipBounds();
            if (clip == null) {
                clip = new Rectangle(getPreferredSize());
            }
            g.fillRect(clip.x, clip.y, clip.width, clip.height);
            draw(g, getPreferredSize().width);
            stickyProcessNames(g);
        } finally {
            g.dispose();
        }
    }

    /** When scrolled to the right, keeps the process names visible on the left edge. */
    private void stickyProcessNames(Graphics2D g) {
        Rectangle visible = getVisibleRect();
        if (visible.x <= 0) {
            return;
        }
        g.setFont(processFont);
        for (PeerId p : model.processes()) {
            int y = rowY(p);
            g.setColor(alpha(BACKGROUND, 230));
            g.fillRoundRect(visible.x + 4, y - 12, 36, 24, 8, 8);
            g.setColor(TEXT);
            g.drawString(p.toString(), visible.x + 10, y + 5);
        }
    }

    private void draw(Graphics2D g, int width) {
        int column = columnWidth();
        // Process lines and names.
        for (PeerId p : model.processes()) {
            int y = rowY(p);
            g.setColor(LINE);
            g.setStroke(new BasicStroke(1.5f));
            g.draw(new Line2D.Double(LEFT - 8, y, width - RIGHT + 16, y));
            arrowHead(g, width - RIGHT + 16, y, width - RIGHT + 4, y, LINE);
            g.setFont(processFont);
            g.setColor(TEXT);
            g.drawString(p.toString(), 14, y + 5);
        }

        // Ricart-Agrawala periods under everything else.
        for (ChronogramModel.Period period : model.periods()) {
            int y = rowY(period.process());
            int x1 = position(period.start()).x;
            EventRecord end = period.end() != null ? period.end() : model.last(period.process());
            int x2 = end == null ? x1 : position(end).x;
            if (period.end() == null) {
                x2 += column / 2; // still open
            }
            if (period.kind() == ChronogramModel.PeriodKind.CRITICAL_SECTION) {
                g.setColor(alpha(CS, 70));
                g.fillRoundRect(x1, y - 8, Math.max(x2 - x1, 2), 16, 8, 8);
                g.setColor(CS);
                g.setFont(nameFont);
                String text = period.resource() == null || period.resource().equals("cs") ? "CS" : "CS " + period.resource();
                g.drawString(text, (x1 + x2 - g.getFontMetrics().stringWidth(text)) / 2, y + 38);
            } else {
                g.setColor(alpha(WAITING, 60));
                g.fillRect(x1, y - 4, Math.max(x2 - x1, 2), 8);
                Stroke old = g.getStroke();
                g.setStroke(new BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10, new float[] {4, 3}, 0));
                g.setColor(WAITING);
                g.drawRect(x1, y - 4, Math.max(x2 - x1, 2), 8);
                g.setStroke(old);
            }
        }

        // Messages.
        for (ChronogramModel.Arrow arrow : model.arrows()) {
            Point from = position(arrow.send());
            Point to = position(arrow.receive());
            Color color = messageColor(arrow.message().type());
            boolean faded = selected != null && !onSelectedPath(arrow);
            color = faded ? alpha(color, 50) : color;
            g.setColor(color);
            g.setStroke(new BasicStroke(arrow.receive() == hovered || arrow.send() == hovered ? 2.2f : 1.3f));
            double angle = Math.atan2(to.y - from.y, to.x - from.x);
            double tx = to.x - Math.cos(angle) * (DOT + 1);
            double ty = to.y - Math.sin(angle) * (DOT + 1);
            g.draw(new Line2D.Double(from.x, from.y, tx, ty));
            arrowHead(g, tx, ty, from.x, from.y, color);
            if (arrow.receive() == hovered || arrow.send() == hovered) {
                g.setFont(dateFont);
                String text = EventFormat.describe(arrow.message());
                g.drawString(text, (from.x + to.x) / 2 + 4, (from.y + to.y) / 2 - 4);
            }
        }

        drawLegend(g);

        // Events.
        FontMetrics nameMetrics = g.getFontMetrics(nameFont);
        FontMetrics dateMetrics = g.getFontMetrics(dateFont);
        for (EventRecord e : model.events()) {
            Point p = position(e);
            Color fill = eventColor(e);
            Color text = TEXT;
            if (selected != null) {
                Ordering relation = ChronogramModel.relation(e, selected);
                switch (relation) {
                    case BEFORE -> fill = text = PAST;
                    case AFTER -> fill = text = FUTURE;
                    case CONCURRENT -> {
                        fill = alpha(fill, 60);
                        text = alpha(TEXT, 70);
                    }
                    case EQUAL -> {
                        g.setColor(TEXT);
                        g.setStroke(new BasicStroke(2f));
                        g.draw(new Ellipse2D.Double(p.x - DOT - 4, p.y - DOT - 4, 2 * DOT + 8, 2 * DOT + 8));
                    }
                }
            }
            g.setColor(fill);
            g.fill(new Ellipse2D.Double(p.x - DOT, p.y - DOT, 2 * DOT, 2 * DOT));
            if (e == hovered) {
                g.setColor(TEXT);
                g.setStroke(new BasicStroke(1.2f));
                g.draw(new Ellipse2D.Double(p.x - DOT - 2, p.y - DOT - 2, 2 * DOT + 4, 2 * DOT + 4));
            }
            g.setColor(text);
            g.setFont(nameFont);
            String name = e.name();
            g.drawString(name, p.x - nameMetrics.stringWidth(name) / 2, p.y - DOT - 6);
            if (labels != Labels.NONE) {
                g.setFont(dateFont);
                String date = dateLabel(e);
                g.drawString(date, p.x - dateMetrics.stringWidth(date) / 2, p.y + DOT + 14);
            }
        }
    }

    private static final Object[][] LEGEND_ENTRIES = {
        {APP, "APP message"}, {REQUEST, "REQUEST"}, {REPLY, "REPLY"},
        {WAITING, "waiting for the REPLYs"}, {CS, "critical section"},
    };

    /** The texts of the legend after the coloured entries, with their colours. */
    private List<Object[]> legendTexts() {
        String dates = labels == Labels.VECTOR ? "dates: vector clock [V1,...,Vn]"
                : labels == Labels.LAMPORT ? "dates: Lamport (i,H)" : "";
        String columns = layout == ChronogramModel.Layout.LAMPORT ? "columns: Lamport time H" : "columns: observed order";
        List<Object[]> texts = new ArrayList<>();
        texts.add(new Object[] {MUTED, columns + (dates.isEmpty() ? "" : ",  " + dates)});
        if (selected != null) {
            texts.add(new Object[] {PAST, "blue: happened before " + selected.name()});
            texts.add(new Object[] {FUTURE, "red: happened after"});
            texts.add(new Object[] {MUTED, "faded: concurrent"});
        }
        return texts;
    }

    private int legendWidth() {
        FontMetrics fm = getFontMetrics(dateFont);
        int x = 14;
        for (Object[] entry : LEGEND_ENTRIES) {
            x += 14 + fm.stringWidth((String) entry[1]) + 18;
        }
        for (Object[] text : legendTexts()) {
            x += fm.stringWidth((String) text[1]) + 16;
        }
        return x;
    }

    /** One line of legend under the last process (also in exported images). */
    private void drawLegend(Graphics2D g) {
        int y = TOP + (Math.max(model.processes().size(), 1) - 1) * ROW + 52 + LEGEND / 2;
        int x = 14;
        g.setFont(dateFont);
        FontMetrics fm = g.getFontMetrics();
        for (Object[] entry : LEGEND_ENTRIES) {
            g.setColor((Color) entry[0]);
            g.fillRoundRect(x, y - 8, 10, 10, 3, 3);
            g.setColor(TEXT);
            g.drawString((String) entry[1], x + 14, y + 1);
            x += 14 + fm.stringWidth((String) entry[1]) + 18;
        }
        for (Object[] text : legendTexts()) {
            g.setColor((Color) text[0]);
            g.drawString((String) text[1], x, y + 1);
            x += fm.stringWidth((String) text[1]) + 16;
        }
    }

    private boolean onSelectedPath(ChronogramModel.Arrow arrow) {
        Ordering s = ChronogramModel.relation(arrow.send(), selected);
        Ordering r = ChronogramModel.relation(arrow.receive(), selected);
        return s != Ordering.CONCURRENT && r != Ordering.CONCURRENT;
    }

    private String dateLabel(EventRecord e) {
        return switch (labels) {
            case LAMPORT -> "(" + e.process().value() + "," + e.lamport() + ")";
            case VECTOR -> vectorLabel(e.vector());
            case NONE -> "";
        };
    }

    /** {@code [2,0,1]}: one entry per process shown, 0 for missing entries. */
    private String vectorLabel(Map<PeerId, Integer> vector) {
        List<String> parts = new ArrayList<>();
        for (PeerId p : model.processes()) {
            parts.add(String.valueOf(vector.getOrDefault(p, 0)));
        }
        return "[" + String.join(",", parts) + "]";
    }

    static Color messageColor(MessageType type) {
        return switch (type) {
            case APP -> APP;
            case REQUEST -> REQUEST;
            case REPLY -> REPLY;
            default -> OTHER;
        };
    }

    private static Color eventColor(EventRecord e) {
        return switch (e.mark()) {
            case CS_ENTER, CS_EXIT -> CS;
            case CS_DEFER -> WAITING;
            case CS_REQUEST -> REQUEST;
            case NONE -> switch (e.kind()) {
                case INTERNAL -> MUTED;
                case SEND -> TEXT;
                case RECEIVE -> new Color(0x47, 0x55, 0x69);
            };
        };
    }

    private static Color alpha(Color c, int alpha) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), alpha);
    }

    /** Arrow head at (x, y) pointing away from (fromX, fromY). */
    private static void arrowHead(Graphics2D g, double x, double y, double fromX, double fromY, Color color) {
        double angle = Math.atan2(y - fromY, x - fromX);
        double size = 8;
        Path2D head = new Path2D.Double();
        head.moveTo(x, y);
        head.lineTo(x - size * Math.cos(angle - 0.4), y - size * Math.sin(angle - 0.4));
        head.lineTo(x - size * Math.cos(angle + 0.4), y - size * Math.sin(angle + 0.4));
        head.closePath();
        g.setColor(color);
        g.fill(head);
    }

    // ----------------------------------------------------------------- export

    /** Renders the whole chronogramme (not only the visible part) to an image. */
    public BufferedImage toImage() {
        Dimension size = getPreferredSize();
        BufferedImage image = new BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(BACKGROUND);
            g.fillRect(0, 0, size.width, size.height);
            draw(g, size.width);
        } finally {
            g.dispose();
        }
        return image;
    }

    /** Saves {@link #toImage()} as a PNG file (for the report). */
    public void exportPng(File file) throws IOException {
        if (!ImageIO.write(toImage(), "png", file)) {
            throw new IOException("no PNG writer available");
        }
    }
}
