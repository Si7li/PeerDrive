package peerdrive.gui;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Rectangle;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.AbstractTableModel;
import peerdrive.clock.Ordering;
import peerdrive.clock.VectorClock;
import peerdrive.events.EventFormat;
import peerdrive.events.EventRecord;
import peerdrive.sim.SimConfig;
import peerdrive.sim.SimulationException;
import peerdrive.sim.SimulationResult;
import peerdrive.sim.Simulator;
import peerdrive.sim.SimulatorMain;

/**
 * Part 1 GUI (PROJECT_PLAN.md M1.7): runs the simulator and draws the chronogramme live, with the event table
 * and the end-of-run summary of the CLI.
 *
 * <pre>
 * java -cp target/classes peerdrive.gui.SimulatorGui
 * java -cp target/classes peerdrive.gui.SimulatorGui --n 3 --events 10 --cs-requests 2 --seed 42   (runs at once)
 * </pre>
 *
 * <p>Threads: the simulation runs on its own thread; its events are queued by the event listener (which must
 * be quick) and drained into the chronogramme by a Swing timer on the event dispatch thread.
 */
public final class SimulatorGui {

    private final JFrame frame = new JFrame("PeerDrive simulator: Lamport, Mattern, Ricart-Agrawala");
    private final JSpinner processes = spinner(SimConfig.DEFAULT_PROCESSES, 1, 12);
    private final JSpinner events = spinner(SimConfig.DEFAULT_EVENTS_PER_PROCESS, 0, 300);
    private final JSpinner csRequests = spinner(SimConfig.DEFAULT_CS_REQUESTS, 0, 20);
    private final JSpinner minDelay = spinner(SimConfig.DEFAULT_MIN_DELAY_MS, 0, 10_000);
    private final JSpinner maxDelay = spinner(SimConfig.DEFAULT_MAX_DELAY_MS, 0, 10_000);
    private final JSpinner maxPause = spinner(SimConfig.DEFAULT_MAX_PAUSE_MS, 0, 10_000);
    private final JTextField seed = new JTextField("42", 8);
    private final JButton run = new JButton("Run");
    private final JComboBox<String> layoutChoice = new JComboBox<>(new String[] {
        "Logical time (column = Lamport H)", "Observed order (one event per column)"});
    private final JComboBox<String> labelChoice = new JComboBox<>(new String[] {
        "Lamport dates (i,H)", "Vector clocks [..]", "Names only"});
    private final JCheckBox follow = new JCheckBox("Follow", true);
    private final ChronogramPanel chronogram = new ChronogramPanel();
    private final EventTableModel table = new EventTableModel();
    private final JTable eventTable = new JTable(table);
    private final JTextArea summary = new JTextArea();
    private final JLabel status = new JLabel("Choose the parameters and press Run.");
    private final JLabel selection = new JLabel(" ");

    private final ConcurrentLinkedQueue<EventRecord> incoming = new ConcurrentLinkedQueue<>();
    private final Timer drain = new Timer(40, e -> drainEvents());
    private Thread runner;

    public static void main(String[] args) {
        SimConfig preset;
        try {
            preset = args.length == 0 ? null : SimulatorMain.parse(args);
        } catch (SimulatorMain.HelpRequested e) {
            System.out.println(SimulatorMain.usage().replace("peerdrive.sim.SimulatorMain", "peerdrive.gui.SimulatorGui"));
            return;
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(2);
            return;
        }
        SwingUtilities.invokeLater(() -> {
            Gui.lookAndFeel();
            SimulatorGui gui = new SimulatorGui();
            gui.show();
            if (preset != null) {
                gui.apply(preset);
                gui.start();
            }
        });
    }

    SimulatorGui() {
        frame.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
        frame.setLayout(new BorderLayout());
        frame.add(controls(), BorderLayout.NORTH);

        JScrollPane chronogramScroll = new JScrollPane(chronogram);
        chronogramScroll.getHorizontalScrollBar().setUnitIncrement(24);
        chronogramScroll.getVerticalScrollBar().setUnitIncrement(24);
        chronogramScroll.setBorder(BorderFactory.createEmptyBorder());

        eventTable.setFont(Gui.MONO);
        eventTable.setRowHeight(18);
        eventTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        eventTable.setAutoCreateRowSorter(false);
        int[] widths = {40, 50, 60, 60, 160, 60, 520};
        for (int i = 0; i < widths.length; i++) {
            eventTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
        eventTable.getSelectionModel().addListSelectionListener(e -> {
            int row = eventTable.getSelectedRow();
            if (!e.getValueIsAdjusting() && row >= 0 && table.row(row) != chronogram.selected()) {
                chronogram.select(table.row(row));
            }
        });
        summary.setFont(Gui.MONO);
        summary.setEditable(false);

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Events", new JScrollPane(eventTable));
        tabs.addTab("Summary", new JScrollPane(summary));

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, chronogramScroll, tabs);
        split.setResizeWeight(0.65);
        split.setBorder(BorderFactory.createEmptyBorder());
        frame.add(split, BorderLayout.CENTER);

        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        bottom.add(status, BorderLayout.WEST);
        bottom.add(selection, BorderLayout.EAST);
        frame.add(bottom, BorderLayout.SOUTH);

        chronogram.onSelection(this::selected);
        frame.setSize(new Dimension(1280, 820));
        frame.setLocationByPlatform(true);
    }

    void show() {
        frame.setVisible(true);
    }

    private JPanel controls() {
        JPanel parameters = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        parameters.add(new JLabel("Processes N"));
        parameters.add(processes);
        parameters.add(new JLabel("Actions/process"));
        parameters.add(events);
        parameters.add(new JLabel("CS requests/process"));
        parameters.add(csRequests);
        parameters.add(new JLabel("Delay ms"));
        parameters.add(minDelay);
        parameters.add(new JLabel("to"));
        parameters.add(maxDelay);
        parameters.add(new JLabel("Max pause ms"));
        parameters.add(maxPause);
        parameters.add(new JLabel("Seed"));
        parameters.add(seed);
        JButton random = new JButton("New seed");
        random.addActionListener(e -> seed.setText(String.valueOf(new Random().nextInt(1_000_000))));
        parameters.add(random);
        run.setFont(run.getFont().deriveFont(java.awt.Font.BOLD));
        run.addActionListener(e -> start());
        parameters.add(run);

        JPanel view = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        view.add(new JLabel("Columns"));
        layoutChoice.addActionListener(e -> chronogram.setLayoutMode(layoutChoice.getSelectedIndex() == 0
                ? ChronogramModel.Layout.LAMPORT : ChronogramModel.Layout.OBSERVED));
        view.add(layoutChoice);
        view.add(new JLabel("Labels"));
        labelChoice.addActionListener(e -> chronogram.setLabels(switch (labelChoice.getSelectedIndex()) {
            case 0 -> ChronogramPanel.Labels.LAMPORT;
            case 1 -> ChronogramPanel.Labels.VECTOR;
            default -> ChronogramPanel.Labels.NONE;
        }));
        view.add(labelChoice);
        view.add(follow);
        JButton export = new JButton("Export PNG...");
        export.addActionListener(e -> exportPng());
        view.add(export);
        view.add(Box.createHorizontalStrut(16));
        view.add(new JLabel("Hover an event for details, click it to see what happened before (blue) and after (red) it."));

        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(4, 4, 2, 4));
        panel.add(parameters, BorderLayout.NORTH);
        panel.add(view, BorderLayout.SOUTH);
        return panel;
    }

    private static JSpinner spinner(int value, int min, int max) {
        JSpinner spinner = new JSpinner(new SpinnerNumberModel(value, min, max, 1));
        ((JSpinner.DefaultEditor) spinner.getEditor()).getTextField().setColumns(4);
        return spinner;
    }

    private void apply(SimConfig config) {
        processes.setValue(config.processes());
        events.setValue(config.eventsPerProcess());
        csRequests.setValue(config.csRequests());
        minDelay.setValue(config.minDelayMs());
        maxDelay.setValue(config.maxDelayMs());
        maxPause.setValue(config.maxPauseMs());
        seed.setText(String.valueOf(config.seed()));
    }

    private SimConfig config() {
        long seedValue;
        try {
            seedValue = Long.parseLong(seed.getText().strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("the seed must be an integer");
        }
        return new SimConfig((Integer) processes.getValue(), (Integer) events.getValue(),
                (Integer) csRequests.getValue(), (Integer) minDelay.getValue(), (Integer) maxDelay.getValue(),
                (Integer) maxPause.getValue(), SimConfig.DEFAULT_SEND_PERCENT, seedValue);
    }

    // -------------------------------------------------------------------- run

    private void start() {
        if (runner != null && runner.isAlive()) {
            return;
        }
        SimConfig config;
        try {
            config = config();
        } catch (IllegalArgumentException e) {
            JOptionPane.showMessageDialog(frame, e.getMessage(), "Invalid parameters", JOptionPane.ERROR_MESSAGE);
            return;
        }
        incoming.clear();
        chronogram.setModel(new ChronogramModel(config.processes()));
        table.clear();
        summary.setText("");
        selection.setText(" ");
        run.setEnabled(false);
        status.setForeground(Gui.INFO);
        status.setText("Running: N=" + config.processes() + ", seed " + config.seed() + " ...");

        Simulator simulator = new Simulator(config);
        simulator.events().subscribe(incoming::add);
        drain.start();
        runner = new Thread(() -> {
            SimulationResult result = null;
            String failure = null;
            try {
                result = simulator.run();
            } catch (SimulationException e) {
                failure = e.getMessage() + (e.getCause() == null ? "" : "\n" + e.getCause());
            } catch (InterruptedException e) {
                failure = "interrupted";
            }
            SimulationResult done = result;
            String error = failure;
            SwingUtilities.invokeLater(() -> finished(config, done, error));
        }, "simulation-runner");
        runner.setDaemon(true);
        runner.start();
    }

    private void drainEvents() {
        List<EventRecord> batch = new ArrayList<>();
        EventRecord e;
        while ((e = incoming.poll()) != null) {
            batch.add(e);
        }
        if (batch.isEmpty()) {
            return;
        }
        chronogram.model().addAll(batch);
        table.addAll(batch);
        chronogram.changed();
        if (follow.isSelected() && chronogram.selected() == null) {
            SwingUtilities.invokeLater(() -> {
                Rectangle end = new Rectangle(chronogram.getPreferredSize().width - 10, 0, 10, 10);
                chronogram.scrollRectToVisible(end);
            });
        }
    }

    private void finished(SimConfig config, SimulationResult result, String failure) {
        drain.stop();
        drainEvents();
        run.setEnabled(true);
        if (result == null) {
            status.setForeground(Gui.BAD);
            status.setText("SIMULATION FAILED: " + failure.lines().findFirst().orElse(""));
            summary.setText("SIMULATION FAILED\n\n" + failure);
            return;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            out.printf("PeerDrive simulator: N=%d, events/process=%d, CS requests/process=%d, delay=[%d, %d] ms, "
                    + "seed=%d%n", config.processes(), config.eventsPerProcess(), config.csRequests(),
                    config.minDelayMs(), config.maxDelayMs(), config.seed());
            SimulatorMain.printSummary(out, result);
        }
        summary.setText(bytes.toString(StandardCharsets.UTF_8));
        summary.setCaretPosition(0);
        boolean ok = result.mutex().safe() && result.mutex().live();
        status.setForeground(ok ? Gui.GOOD : Gui.BAD);
        status.setText(String.format("Done: %d events, %d messages, %d out-of-order deliveries. Ricart-Agrawala: "
                + "safety %s, liveness %s, %d messages for %d entries. Click an event to see its causal past and future.",
                result.events().size(), result.messagesSent(), result.outOfOrder().size(),
                result.mutex().safe() ? "OK" : "VIOLATED", result.mutex().live() ? "OK" : "FAILED",
                result.mutex().messages(), result.mutex().entries()));
    }

    private void selected(EventRecord event) {
        if (event == null) {
            selection.setText(" ");
            eventTable.clearSelection();
            return;
        }
        Map<Ordering, Integer> counts = chronogram.model().relationCounts(event);
        selection.setText(String.format("%s  V=%s:  %d events happened before it, %d after it, %d are concurrent",
                event.name(), VectorClock.format(event.vector()), counts.get(Ordering.BEFORE),
                counts.get(Ordering.AFTER), counts.get(Ordering.CONCURRENT)));
        int row = table.indexOf(event);
        if (row >= 0 && eventTable.getSelectedRow() != row) {
            eventTable.getSelectionModel().setSelectionInterval(row, row);
            eventTable.scrollRectToVisible(eventTable.getCellRect(row, 0, true));
        }
    }

    private void exportPng() {
        JFileChooser chooser = new JFileChooser();
        chooser.setSelectedFile(new File("chronogram-seed" + seed.getText().strip() + ".png"));
        chooser.setFileFilter(new FileNameExtensionFilter("PNG image", "png"));
        if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File file = chooser.getSelectedFile();
        if (!file.getName().toLowerCase().endsWith(".png")) {
            file = new File(file.getParentFile(), file.getName() + ".png");
        }
        try {
            chronogram.exportPng(file);
            status.setForeground(Gui.GOOD);
            status.setText("Saved " + file.getAbsolutePath());
        } catch (IOException e) {
            JOptionPane.showMessageDialog(frame, e.getMessage(), "Export failed", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** Point of view for tests: the chronogramme component. */
    ChronogramPanel chronogram() {
        return chronogram;
    }

    // ------------------------------------------------------------ event table

    /** The events in recording order, as the CLI prints them. */
    private static final class EventTableModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private static final String[] COLUMNS = {"#", "Process", "Event", "H", "Vector", "What", "Details"};
        private final List<EventRecord> rows = new ArrayList<>();
        private final Map<EventRecord, Integer> index = new java.util.HashMap<>();

        void clear() {
            rows.clear();
            index.clear();
            fireTableDataChanged();
        }

        void addAll(List<EventRecord> batch) {
            int first = rows.size();
            for (EventRecord e : batch) {
                index.put(e, rows.size());
                rows.add(e);
            }
            fireTableRowsInserted(first, rows.size() - 1);
        }

        EventRecord row(int i) {
            return rows.get(i);
        }

        int indexOf(EventRecord e) {
            return index.getOrDefault(e, -1);
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public Object getValueAt(int row, int column) {
            EventRecord e = rows.get(row);
            return switch (column) {
                case 0 -> row + 1;
                case 1 -> e.process().toString();
                case 2 -> e.name();
                case 3 -> "(" + e.process().value() + "," + e.lamport() + ")";
                case 4 -> VectorClock.format(e.vector());
                case 5 -> EventFormat.label(e);
                default -> EventFormat.body(e);
            };
        }
    }
}
