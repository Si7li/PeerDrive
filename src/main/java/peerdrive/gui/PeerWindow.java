package peerdrive.gui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import peerdrive.clock.VectorClock;
import peerdrive.common.Manifest;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;
import peerdrive.common.PeerInfo;
import peerdrive.common.Threads;
import peerdrive.events.EventFormat;
import peerdrive.events.EventListener;
import peerdrive.events.EventMark;
import peerdrive.events.EventRecord;
import peerdrive.peer.DownloadProgress;
import peerdrive.peer.Peer;
import peerdrive.peer.PeerConfig;
import peerdrive.peer.PeerEvent;
import peerdrive.peer.PeerListener;
import peerdrive.peer.TrackerUnavailableException;

/**
 * Window of one peer (PROJECT_PLAN.md M2.9), built only on the peer's public methods and its two listeners
 * ({@link PeerListener} for peer events, {@link EventListener} for clock events): members with the tracker
 * highlighted, the catalog, lock / edit / release, per-source download progress, election status and the live
 * log.
 *
 * <p>Threads (Ch4): listeners are called from peer threads, so they only hand the event to the Swing thread with
 * {@code invokeLater}. Commands that block (lock, get, share, the catalog request to the tracker) run on a
 * background pool and report back with {@code invokeLater}. Cheap local state (members, clocks, lock states,
 * download progress) is read every 400 ms by a Swing timer.
 */
final class PeerWindow implements PeerListener, EventListener {

    private static final Pattern CHUNK_LINE = Pattern.compile(".*: chunk \\d+ from P\\d+ \\(\\d+/\\d+\\)$");
    private static final long PREVIEW_LIMIT = 256 * 1024;

    private final PeerConfig config;
    private final boolean verbose;
    private final Runnable onClosed;
    private final JFrame frame;
    private volatile Peer peer;
    private volatile boolean stopped;

    private final ExecutorService commands = Executors.newCachedThreadPool(Threads.named("gui-command"));
    private final ExecutorService catalogRequests = Executors.newSingleThreadExecutor(Threads.named("gui-catalog"));
    private final AtomicBoolean catalogQueued = new AtomicBoolean();
    private final Timer refresh = new Timer(400, e -> refreshLocalState());
    private final Timer catalogTimer = new Timer(3000, e -> requestCatalog());

    // Header.
    private final JLabel title = new JLabel();
    private final JLabel role = new JLabel();
    private final JLabel tracker = new JLabel();
    private final JLabel clock = new JLabel();
    private final JButton quit = new JButton("Quit (LEAVE)");
    private final JButton crash = new JButton("Crash (no LEAVE)");

    // Members and downloads.
    private final MembersModel members = new MembersModel();
    private final JTable membersTable = new JTable(members);
    private final JPanel downloads = new JPanel();
    private final Map<String, DownloadRow> downloadRows = new LinkedHashMap<>();

    // Files and editor.
    private final FilesModel files = new FilesModel();
    private final JTable filesTable = new JTable(files);
    private final JLabel catalogStatus = new JLabel(" ");
    private final JButton share = new JButton("Share file...");
    private final JButton newFile = new JButton("New file...");
    private final JButton get = new JButton("Get");
    private final JButton subscribe = new JButton("Subscribe");
    private final JButton lock = new JButton("Lock");
    private final JButton release = new JButton("Release (publish)");
    private final JLabel editorTitle = new JLabel("Select a file");
    private final JTextArea editor = new JTextArea();
    private final JTextField appendText = new JTextField();
    private final JButton append = new JButton("Append line");
    private final JLabel lockStatus = new JLabel(" ");
    private String previewKey = "";

    // Log.
    private final LogPane log = new LogPane();
    private final JCheckBox showChunks = new JCheckBox("Chunk messages");
    private final JCheckBox showClocks = new JCheckBox("Clock events (Lamport / vector)", true);

    /** Last catalog received from the tracker, or null before the first answer. */
    private List<Peer.FileEntry> catalog = List.of();

    PeerWindow(PeerConfig config, boolean verbose, Runnable onClosed) {
        this.config = Objects.requireNonNull(config, "config");
        this.verbose = verbose;
        this.onClosed = onClosed;
        this.frame = new JFrame("PeerDrive - " + config.name());
        showChunks.setSelected(verbose);
        build();
    }

    // ================================================================= layout

    private void build() {
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                close();
            }
        });
        frame.setLayout(new BorderLayout());
        frame.add(header(), BorderLayout.NORTH);

        JSplitPane center = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftColumn(), filesAndEditor());
        center.setResizeWeight(0.28);
        center.setBorder(BorderFactory.createEmptyBorder());
        JSplitPane main = new JSplitPane(JSplitPane.VERTICAL_SPLIT, center, logPanel());
        main.setResizeWeight(0.62);
        main.setBorder(BorderFactory.createEmptyBorder());
        frame.add(main, BorderLayout.CENTER);
        frame.setSize(1180, 780);
        updateHeader();
        updateButtons();
    }

    private JPanel header() {
        title.setFont(title.getFont().deriveFont(Font.BOLD, 18f));
        role.setFont(role.getFont().deriveFont(Font.BOLD, 13f));
        role.setOpaque(true);
        role.setBorder(BorderFactory.createEmptyBorder(2, 8, 2, 8));
        tracker.setFont(tracker.getFont().deriveFont(13f));
        clock.setFont(Gui.MONO);

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        left.add(title);
        left.add(role);
        left.add(tracker);
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        quit.setToolTipText("Leave cleanly: the tracker removes this peer at once");
        crash.setToolTipText("Stop every thread and socket without saying goodbye: the others must detect it");
        crash.setForeground(Gui.BAD);
        quit.addActionListener(e -> close());
        crash.addActionListener(e -> crash());
        right.add(quit);
        right.add(crash);

        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(8, 8, 4, 8));
        panel.add(left, BorderLayout.WEST);
        panel.add(right, BorderLayout.EAST);
        JPanel clockRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 2));
        clockRow.add(clock);
        panel.add(clockRow, BorderLayout.SOUTH);
        return panel;
    }

    private JPanel leftColumn() {
        membersTable.setRowHeight(22);
        membersTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        membersTable.setDefaultRenderer(Object.class, new MemberRenderer());
        membersTable.getColumnModel().getColumn(0).setPreferredWidth(36);
        membersTable.getColumnModel().getColumn(1).setPreferredWidth(60);
        membersTable.getColumnModel().getColumn(2).setPreferredWidth(130);
        membersTable.getColumnModel().getColumn(3).setPreferredWidth(110);
        JPopupMenu menu = new JPopupMenu();
        JMenuItem ping = new JMenuItem("Ping (watch the clocks)");
        ping.addActionListener(e -> pingSelectedMember());
        menu.add(ping);
        membersTable.setComponentPopupMenu(menu);
        membersTable.setToolTipText("Right-click a member to ping it");
        JPanel membersPanel = new JPanel(new BorderLayout());
        membersPanel.setBorder(Gui.titled("Members"));
        membersPanel.add(new JScrollPane(membersTable), BorderLayout.CENTER);

        downloads.setLayout(new BoxLayout(downloads, BoxLayout.Y_AXIS));
        JPanel downloadsPanel = new JPanel(new BorderLayout());
        downloadsPanel.setBorder(Gui.titled("Downloads (colour = source peer)"));
        JPanel holder = new JPanel(new BorderLayout());
        holder.add(downloads, BorderLayout.NORTH);
        downloadsPanel.add(new JScrollPane(holder), BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, membersPanel, downloadsPanel);
        split.setResizeWeight(0.55);
        split.setBorder(BorderFactory.createEmptyBorder());
        JPanel panel = new JPanel(new BorderLayout());
        panel.add(split, BorderLayout.CENTER);
        panel.setMinimumSize(new Dimension(260, 200));
        return panel;
    }

    private JSplitPane filesAndEditor() {
        filesTable.setRowHeight(22);
        filesTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        filesTable.setDefaultRenderer(Object.class, new FileRenderer());
        int[] widths = {130, 90, 70, 80, 90, 150, 70, 170};
        for (int i = 0; i < widths.length; i++) {
            filesTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
        filesTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                updateButtons();
                updatePreview(true);
            }
        });
        filesTable.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && get.isEnabled()) {
                    get.doClick();
                }
            }
        });

        share.addActionListener(e -> shareFile());
        newFile.addActionListener(e -> newFile());
        get.addActionListener(e -> withSelected(name -> run("get " + name, () -> peer.get(name))));
        subscribe.addActionListener(e -> withSelected(this::toggleSubscription));
        lock.addActionListener(e -> withSelected(this::lockFile));
        release.addActionListener(e -> withSelected(name -> run("release " + name, () -> {
            Manifest published = peer.release(name);
            if (published == null) {
                SwingUtilities.invokeLater(() -> log.append("(no edit: nothing published)", Gui.MUTED, false));
            }
        })));
        get.setToolTipText("Download the latest version, chunks from every holder in parallel (double-click a row)");
        lock.setToolTipText("Ricart-Agrawala lock on this file: waits for a REPLY from every other member");
        release.setToolTipText("Publish the edits as a new version (subscribers download it) and release the lock");

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        for (JButton b : List.of(share, newFile, get, subscribe, lock, release)) {
            buttons.add(b);
        }
        buttons.add(Box.createHorizontalStrut(8));
        catalogStatus.setForeground(Gui.MUTED);
        buttons.add(catalogStatus);

        JPanel filesPanel = new JPanel(new BorderLayout());
        filesPanel.setBorder(Gui.titled("Files (catalog of the tracker)"));
        filesPanel.add(buttons, BorderLayout.NORTH);
        filesPanel.add(new JScrollPane(filesTable), BorderLayout.CENTER);

        editor.setEditable(false);
        editor.setFont(Gui.MONO);
        editorTitle.setFont(editorTitle.getFont().deriveFont(Font.BOLD));
        lockStatus.setFont(lockStatus.getFont().deriveFont(Font.BOLD));
        append.addActionListener(e -> appendLine());
        appendText.addActionListener(e -> appendLine());
        JPanel appendRow = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(2, 2, 2, 2);
        c.gridx = 0;
        appendRow.add(new JLabel("New line:"), c);
        c.gridx = 1;
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        appendRow.add(appendText, c);
        c.gridx = 2;
        c.weightx = 0;
        c.fill = GridBagConstraints.NONE;
        appendRow.add(append, c);
        JPanel south = new JPanel(new BorderLayout());
        south.add(lockStatus, BorderLayout.NORTH);
        south.add(appendRow, BorderLayout.SOUTH);

        JPanel editorPanel = new JPanel(new BorderLayout(0, 4));
        editorPanel.setBorder(Gui.titled("Local copy"));
        editorPanel.add(editorTitle, BorderLayout.NORTH);
        editorPanel.add(new JScrollPane(editor), BorderLayout.CENTER);
        editorPanel.add(south, BorderLayout.SOUTH);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, filesPanel, editorPanel);
        split.setResizeWeight(0.5);
        split.setBorder(BorderFactory.createEmptyBorder());
        return split;
    }

    private JPanel logPanel() {
        JPanel options = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        options.add(new JLabel("Show:"));
        options.add(showClocks);
        options.add(showChunks);
        JButton clear = new JButton("Clear");
        clear.addActionListener(e -> log.clear());
        options.add(clear);
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(Gui.titled("Log"));
        panel.add(options, BorderLayout.NORTH);
        panel.add(new JScrollPane(log), BorderLayout.CENTER);
        return panel;
    }

    // ============================================================== lifecycle

    void show(Rectangle bounds) {
        if (bounds != null) {
            frame.setBounds(bounds);
        } else {
            frame.setLocationByPlatform(true);
        }
        frame.setVisible(true);
    }

    /** Starts the peer on a background thread (discovery and registration may take a moment). */
    void startPeer() {
        log.append("Starting peer " + config.name() + " on port " + config.port() + ", folder "
                + config.dir().toAbsolutePath() + " ...", Gui.MUTED, false);
        Thread starter = new Thread(() -> {
            try {
                Peer started = Peer.start(config, this);
                SwingUtilities.invokeLater(() -> attach(started));
            } catch (IOException | RuntimeException e) {
                SwingUtilities.invokeLater(() -> failedToStart(e.getMessage()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "gui-start-" + config.name());
        starter.setDaemon(true);
        starter.start();
    }

    private void attach(Peer started) {
        if (stopped) {
            started.quit();
            return;
        }
        peer = started;
        started.events().subscribe(this);
        refresh.start();
        catalogTimer.start();
        requestCatalog();
        refreshLocalState();
    }

    private void failedToStart(String reason) {
        stopped = true;
        log.append("Could not start: " + reason, Gui.BAD, true);
        updateHeader();
        updateButtons();
        JOptionPane.showMessageDialog(frame, "Could not start peer " + config.name() + ":\n" + reason,
                "PeerDrive", JOptionPane.ERROR_MESSAGE);
    }

    /** Quit cleanly (LEAVE) if the peer runs, then close the window. */
    private void close() {
        Peer p = peer;
        stopped = true;
        refresh.stop();
        catalogTimer.stop();
        if (p != null && !p.isClosed()) {
            log.append("Leaving...", Gui.MUTED, false);
            quit.setEnabled(false);
            crash.setEnabled(false);
            commands.execute(() -> {
                p.quit();
                SwingUtilities.invokeLater(this::dispose);
            });
        } else {
            dispose();
        }
    }

    private void dispose() {
        commands.shutdownNow();
        catalogRequests.shutdownNow();
        frame.dispose();
        if (onClosed != null) {
            onClosed.run();
        }
    }

    /** Stops the peer without LEAVE, as Ctrl+C does in the CLI; the window stays open to show what happened. */
    private void crash() {
        Peer p = peer;
        if (p == null) {
            return;
        }
        stopped = true;
        refresh.stop();
        catalogTimer.stop();
        commands.execute(() -> {
            p.close();
            SwingUtilities.invokeLater(() -> {
                log.append("CRASHED: every thread and socket stopped, no LEAVE sent. The other peers must detect it"
                        + " (heartbeats) and elect a new tracker if this peer was the tracker.", Gui.BAD, true);
                updateHeader();
                updateButtons();
            });
        });
    }

    // ============================================================= listeners

    @Override
    public void onPeerEvent(PeerEvent event) {
        SwingUtilities.invokeLater(() -> showPeerEvent(event));
    }

    @Override
    public void onEvent(EventRecord event) {
        boolean ra = event.mark() != EventMark.NONE || event.message() == null
                || event.message().type() == MessageType.REQUEST || event.message().type() == MessageType.REPLY
                || event.message().type() == MessageType.PING;
        String line = "[" + event.process() + "] " + pad(event.name(), 6) + pad("H=(" + event.process().value() + ","
                + event.lamport() + ")", 10) + pad("V=" + VectorClock.format(event.vector()), 18)
                + pad(EventFormat.label(event), 6) + EventFormat.body(event);
        SwingUtilities.invokeLater(() -> {
            if (showClocks.isSelected() && (ra || showChunks.isSelected())) {
                Color color = switch (event.mark()) {
                    case CS_ENTER, CS_EXIT -> Gui.BAD;
                    case CS_DEFER, CS_REQUEST -> Gui.WARN;
                    case NONE -> Gui.MUTED;
                };
                log.append(line, color, event.mark() == EventMark.CS_ENTER || event.mark() == EventMark.CS_DEFER);
            }
        });
    }

    private void showPeerEvent(PeerEvent event) {
        boolean chunk = event.kind() == PeerEvent.Kind.DOWNLOAD && CHUNK_LINE.matcher(event.text()).matches();
        if (!chunk || showChunks.isSelected()) {
            Color color = switch (event.kind()) {
                case MEMBERSHIP -> Gui.INFO;
                case TRACKER, ELECTION -> Gui.WARN;
                case LOCK -> new Color(0x6d, 0x28, 0xd9);
                case FILE -> Gui.GOOD;
                case DOWNLOAD -> new Color(0x0e, 0x74, 0x90);
                case WARNING -> Gui.WARN;
                case ERROR -> Gui.BAD;
                case NETWORK -> Gui.MUTED;
                case INFO -> Color.DARK_GRAY;
            };
            boolean bold = event.kind() == PeerEvent.Kind.ELECTION || event.kind() == PeerEvent.Kind.TRACKER
                    || event.kind() == PeerEvent.Kind.ERROR;
            log.append("[" + event.kind().name().toLowerCase() + "] " + event.text(), color, bold);
        }
        switch (event.kind()) {
            case FILE, MEMBERSHIP, TRACKER -> requestCatalog();
            case DOWNLOAD -> {
                if (event.text().startsWith("download of ")) {
                    requestCatalog();
                }
            }
            default -> {
            }
        }
        if (peer != null) {
            refreshLocalState();
        }
    }

    private static String pad(String text, int width) {
        return text + " ".repeat(Math.max(0, width - text.length())) + " ";
    }

    // =============================================================== commands

    @FunctionalInterface
    private interface Command {
        void run() throws Exception;
    }

    /** Runs a blocking command on the background pool; errors go to the log. */
    private void run(String description, Command command) {
        Peer p = peer;
        if (p == null || p.isClosed()) {
            return;
        }
        commands.execute(() -> {
            try {
                command.run();
            } catch (TrackerUnavailableException e) {
                SwingUtilities.invokeLater(() -> log.append(description + ": tracker unavailable (" + e.getMessage()
                        + ")", Gui.BAD, true));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> log.append(description + ": " + e.getMessage(), Gui.BAD, true));
            } finally {
                SwingUtilities.invokeLater(() -> {
                    requestCatalog();
                    refreshLocalState();
                });
            }
        });
    }

    private void withSelected(java.util.function.Consumer<String> action) {
        String name = selectedFile();
        if (name != null) {
            action.accept(name);
        }
    }

    private String selectedFile() {
        int row = filesTable.getSelectedRow();
        return row < 0 ? null : files.row(row).name();
    }

    private void shareFile() {
        JFileChooser chooser = new JFileChooser(new File("."));
        chooser.setDialogTitle("Share a file with the other peers");
        if (chooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path path = chooser.getSelectedFile().toPath();
        run("share " + path.getFileName(), () -> {
            Manifest shared = peer.share(path);
            SwingUtilities.invokeLater(() -> selectWhenListed(shared.name()));
        });
    }

    private void newFile() {
        String name = JOptionPane.showInputDialog(frame,
                "Name of the new file (it is created when you release the lock):", "notes.txt");
        if (name == null || name.isBlank()) {
            return;
        }
        String file = name.strip();
        try {
            Manifest.requireValidName(file);
        } catch (IllegalArgumentException e) {
            JOptionPane.showMessageDialog(frame, e.getMessage(), "Invalid name", JOptionPane.ERROR_MESSAGE);
            return;
        }
        lockFile(file);
        selectWhenListed(file);
    }

    private void lockFile(String name) {
        run("lock " + name, () -> peer.lock(name));
        // The lock state appears in the table at the next refresh.
        SwingUtilities.invokeLater(this::refreshLocalState);
    }

    private void toggleSubscription(String name) {
        boolean subscribed = peer.subscriptions().contains(name);
        run((subscribed ? "unsubscribe " : "subscribe ") + name, () -> {
            if (subscribed) {
                peer.unsubscribe(name);
            } else {
                peer.subscribe(name);
            }
        });
    }

    private void appendLine() {
        String name = selectedFile();
        String text = appendText.getText();
        if (name == null || text.isBlank() || peer == null || !peer.holdsLock(name)) {
            return;
        }
        appendText.setText("");
        run("edit " + name, () -> {
            peer.edit(name, text);
            SwingUtilities.invokeLater(() -> updatePreview(true));
        });
    }

    private void pingSelectedMember() {
        int row = membersTable.getSelectedRow();
        if (row < 0 || peer == null) {
            return;
        }
        PeerId target = members.row(row).id();
        run("ping " + target, () -> peer.ping(target));
    }

    private String pendingSelection;

    private void selectWhenListed(String name) {
        pendingSelection = name;
        files.selectIfPresent();
    }

    // ================================================================ refresh

    private void requestCatalog() {
        Peer p = peer;
        if (p == null || p.isClosed() || !catalogQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            catalogRequests.execute(() -> {
                catalogQueued.set(false);
                try {
                    List<Peer.FileEntry> answer = p.files();
                    SwingUtilities.invokeLater(() -> {
                        catalog = answer;
                        catalogStatus.setText(" ");
                        files.rebuild();
                    });
                } catch (TrackerUnavailableException e) {
                    SwingUtilities.invokeLater(() -> catalogStatus.setText("catalog not refreshed: no tracker right now"));
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            catalogQueued.set(false);
        }
    }

    /** Local state only: no network call, safe on the Swing thread. */
    private void refreshLocalState() {
        Peer p = peer;
        if (p == null) {
            return;
        }
        updateHeader();
        members.update(p);
        updateDownloads(p.downloads());
        files.rebuild();
        updateButtons();
        updatePreview(false);
    }

    private void updateHeader() {
        Peer p = peer;
        String me = config.name() + (p == null || p.self() == null ? "" : " (" + p.self().id() + ")");
        title.setText("Peer " + me + "  port " + config.port());
        if (stopped && (p == null || p.isClosed())) {
            setRole(p == null ? "NOT STARTED" : "STOPPED", Color.WHITE, Gui.BAD);
            tracker.setText(p == null ? "" : "this peer is down");
            tracker.setForeground(Gui.BAD);
            return;
        }
        if (p == null) {
            setRole("CONNECTING...", Color.DARK_GRAY, new Color(0xe5, 0xe7, 0xeb));
            tracker.setText("looking for the tracker");
            tracker.setForeground(Gui.MUTED);
            return;
        }
        if (p.isTracker()) {
            setRole("TRACKER", new Color(0x78, 0x35, 0x0f), new Color(0xfd, 0xe6, 0x8a));
        } else {
            setRole("MEMBER", new Color(0x1e, 0x3a, 0x8a), new Color(0xdb, 0xea, 0xfe));
        }
        PeerId leader = p.leader();
        if (p.electionRunning() || leader == null) {
            tracker.setText("ELECTION IN PROGRESS (bully)" + (leader == null ? ": no tracker right now" : ""));
            tracker.setForeground(Gui.WARN);
        } else {
            String name = p.peers().stream().filter(i -> i.id().equals(leader)).map(PeerInfo::name).findFirst().orElse("?");
            tracker.setText("Tracker: " + leader + " " + name + (p.suspected().isEmpty() ? ""
                    : "    suspected: " + p.suspected()));
            tracker.setForeground(p.suspected().isEmpty() ? Color.DARK_GRAY : Gui.WARN);
        }
        clock.setText(p.clockText());
    }

    private void setRole(String text, Color fg, Color bg) {
        role.setText(text);
        role.setForeground(fg);
        role.setBackground(bg);
    }

    private void updateDownloads(List<DownloadProgress> progress) {
        Set<String> seen = new TreeSet<>();
        for (DownloadProgress d : progress) {
            seen.add(d.file());
            DownloadRow row = downloadRows.computeIfAbsent(d.file(), f -> {
                DownloadRow created = new DownloadRow();
                downloads.add(created.panel);
                downloads.revalidate();
                return created;
            });
            row.update(d);
        }
        downloadRows.entrySet().removeIf(e -> {
            if (!seen.contains(e.getKey())) {
                downloads.remove(e.getValue().panel);
                downloads.revalidate();
                return true;
            }
            return false;
        });
    }

    private void updateButtons() {
        Peer p = peer;
        boolean running = p != null && !p.isClosed() && !stopped;
        String name = selectedFile();
        FileRow row = name == null ? null : files.byName(name);
        boolean busy = running && p.lockStates().values().stream()
                .anyMatch(s -> s.startsWith("REQUESTING") || s.startsWith("CRITICAL_SECTION"));
        boolean holds = running && name != null && p.holdsLock(name);

        share.setEnabled(running);
        newFile.setEnabled(running && !busy);
        get.setEnabled(running && row != null && row.catalog() != null && !"up to date".equals(row.myCopy())
                && !row.myCopy().startsWith("edited"));
        subscribe.setEnabled(running && name != null);
        subscribe.setText(running && name != null && p.subscriptions().contains(name) ? "Unsubscribe" : "Subscribe");
        lock.setEnabled(running && name != null && !busy);
        release.setEnabled(holds);
        append.setEnabled(holds);
        appendText.setEnabled(holds);
        quit.setEnabled(running);
        crash.setEnabled(running);
        crash.setForeground(running ? Gui.BAD : Gui.MUTED); // a custom colour hides the disabled look

        if (!running || name == null) {
            lockStatus.setText(" ");
        } else if (holds) {
            lockStatus.setForeground(Gui.BAD);
            lockStatus.setText("You hold the lock on " + name + ": append lines, then Release to publish a new version.");
        } else {
            String state = p.lockStates().get(name);
            if (state != null && state.startsWith("REQUESTING")) {
                lockStatus.setForeground(Gui.WARN);
                lockStatus.setText("Waiting for the lock: " + friendlyLock(state));
            } else {
                lockStatus.setForeground(Gui.MUTED);
                lockStatus.setText("Lock the file to edit it.");
            }
        }
    }

    private void updatePreview(boolean force) {
        Peer p = peer;
        String name = selectedFile();
        if (p == null || name == null) {
            editorTitle.setText("Select a file");
            editor.setText("");
            previewKey = "";
            return;
        }
        Path path = p.currentCopy(name);
        boolean edited = p.hasUnpublishedEdits(name);
        long size;
        long modified;
        try {
            size = Files.exists(path) ? Files.size(path) : -1;
            modified = Files.exists(path) ? Files.getLastModifiedTime(path).toMillis() : 0;
        } catch (IOException e) {
            size = -1;
            modified = 0;
        }
        String key = name + "|" + path + "|" + size + "|" + modified;
        if (!force && key.equals(previewKey)) {
            return;
        }
        previewKey = key;
        Manifest local = p.localManifest(name);
        String version = local == null ? "" : " version " + VectorClock.format(local.version());
        editorTitle.setText(name + (edited ? ": working copy with unpublished edits" : size < 0 ? ": no local copy"
                : ":" + version + ", " + human(size)));
        editorTitle.setForeground(edited ? Gui.BAD : Color.DARK_GRAY);
        if (size < 0) {
            editor.setText(local == null ? "(not downloaded: press Get)" : "");
        } else if (size > PREVIEW_LIMIT || !looksLikeText(path)) {
            editor.setText("(binary or large file, " + human(size) + ": no preview)");
        } else {
            try {
                editor.setText(Files.readString(path, StandardCharsets.UTF_8));
            } catch (IOException e) {
                editor.setText("(cannot read: " + e.getMessage() + ")");
            }
        }
        editor.setCaretPosition(editor.getDocument().getLength());
    }

    private static boolean looksLikeText(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            byte[] start = in.readNBytes(4096);
            for (byte b : start) {
                if (b == 0) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.1f MB", bytes / (1024.0 * 1024));
    }

    /** {@code REQUESTING (request (12,1), waiting for [P2])} becomes readable text. */
    static String friendlyLock(String state) {
        if (state == null) {
            return "";
        }
        return state.replaceFirst("REQUESTING \\(request (\\(\\d+,\\d+\\)), waiting for (\\[[^\\]]*\\])\\)",
                        "requested at $1, waiting for a REPLY from $2")
                .replace("NOT_REQUESTING", "free")
                .replace("CRITICAL_SECTION", "held by me")
                .replace("REQUESTING", "requested")
                .replace("deferred", "deferred REPLY to");
    }

    // ================================================================= models

    /** Members, read from the peer's local view. */
    private static final class MembersModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private static final String[] COLUMNS = {"Id", "Name", "Address", "Role"};
        private List<PeerInfo> rows = List.of();
        private PeerId leader;
        private PeerId self;
        private Set<PeerId> suspected = Set.of();

        void update(Peer peer) {
            List<PeerInfo> now = peer.peers();
            PeerId newLeader = peer.leader();
            Set<PeerId> newSuspected = peer.suspected();
            PeerId newSelf = peer.self() == null ? null : peer.self().id();
            if (now.equals(rows) && Objects.equals(newLeader, leader) && newSuspected.equals(suspected)
                    && Objects.equals(newSelf, self)) {
                return;
            }
            rows = now;
            leader = newLeader;
            suspected = newSuspected;
            self = newSelf;
            fireTableDataChanged();
        }

        PeerInfo row(int i) {
            return rows.get(i);
        }

        String roleOf(PeerInfo info) {
            List<String> parts = new ArrayList<>();
            if (info.id().equals(leader)) {
                parts.add("TRACKER");
            }
            if (info.id().equals(self)) {
                parts.add("me");
            }
            if (suspected.contains(info.id())) {
                parts.add("SUSPECTED");
            }
            return String.join(", ", parts);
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
            PeerInfo info = rows.get(row);
            return switch (column) {
                case 0 -> info.id().toString();
                case 1 -> info.name();
                case 2 -> info.host() + ":" + info.port();
                default -> roleOf(info);
            };
        }
    }

    private final class MemberRenderer extends DefaultTableCellRenderer {
        private static final long serialVersionUID = 1L;

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus,
                int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, selected, focus, row, column);
            String role = members.roleOf(members.row(row));
            if (!selected) {
                c.setBackground(role.contains("SUSPECTED") ? Gui.SUSPECT_ROW : role.contains("TRACKER")
                        ? Gui.TRACKER_ROW : role.contains("me") ? Gui.SELF_ROW : Color.WHITE);
                c.setForeground(Color.BLACK);
            }
            c.setFont(c.getFont().deriveFont(role.contains("TRACKER") ? Font.BOLD : Font.PLAIN));
            return c;
        }
    }

    /** One row of the files table: catalog entry and/or local state. */
    private record FileRow(String name, Manifest catalog, List<PeerId> holders, List<PeerId> subscribers,
            String myCopy, boolean subscribed, String lock) {
    }

    private final class FilesModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private static final String[] COLUMNS = {"File", "Version", "Size", "Holders", "Subscribers", "My copy",
            "Subscribed", "Lock"};
        private List<FileRow> rows = List.of();

        void rebuild() {
            Peer p = peer;
            if (p == null) {
                return;
            }
            String selected = selectedFile();
            Map<String, FileRow> byName = new LinkedHashMap<>();
            Map<String, String> locks = p.lockStates();
            Set<String> subscriptions = p.subscriptions();
            for (Peer.FileEntry entry : catalog) {
                String name = entry.manifest().name();
                byName.put(name, row(p, name, entry.manifest(), entry.holders(), entry.subscribers(), locks, subscriptions));
            }
            // Files known only locally: a new file being locked or edited, or a subscription to a future file.
            Set<String> localOnly = new TreeSet<>(locks.keySet());
            localOnly.addAll(subscriptions);
            for (String name : localOnly) {
                byName.computeIfAbsent(name, n -> row(p, n, null, List.of(), List.of(), locks, subscriptions));
            }
            List<FileRow> now = new ArrayList<>(byName.values());
            if (now.equals(rows)) {
                return;
            }
            boolean sameNames = now.size() == rows.size() && now.stream().map(FileRow::name).toList()
                    .equals(rows.stream().map(FileRow::name).toList());
            rows = now;
            if (sameNames) {
                fireTableRowsUpdated(0, rows.size() - 1);
            } else {
                fireTableDataChanged();
                reselect(selected);
            }
            selectIfPresent();
        }

        private FileRow row(Peer p, String name, Manifest catalogManifest, List<PeerId> holders,
                List<PeerId> subscribers, Map<String, String> locks, Set<String> subscriptions) {
            Manifest local = p.localManifest(name);
            String mine;
            if (p.hasUnpublishedEdits(name)) {
                mine = "edited, not published";
            } else if (local == null) {
                mine = catalogManifest == null ? "new (not published)" : "not downloaded";
            } else if (catalogManifest != null && catalogManifest.isNewerThan(local)) {
                mine = "older " + VectorClock.format(local.version());
            } else {
                mine = "up to date";
            }
            String lockText = p.holdsLock(name) ? "held by me" : friendlyLock(locks.get(name));
            return new FileRow(name, catalogManifest, holders, subscribers, mine, subscriptions.contains(name), lockText);
        }

        void reselect(String name) {
            if (name == null) {
                return;
            }
            for (int i = 0; i < rows.size(); i++) {
                if (rows.get(i).name().equals(name)) {
                    filesTable.getSelectionModel().setSelectionInterval(i, i);
                    return;
                }
            }
        }

        void selectIfPresent() {
            if (pendingSelection != null && byName(pendingSelection) != null) {
                reselect(pendingSelection);
                pendingSelection = null;
            }
        }

        FileRow row(int i) {
            return rows.get(i);
        }

        FileRow byName(String name) {
            return rows.stream().filter(r -> r.name().equals(name)).findFirst().orElse(null);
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
            FileRow r = rows.get(row);
            Manifest m = r.catalog();
            return switch (column) {
                case 0 -> r.name();
                case 1 -> m == null ? "-" : VectorClock.format(m.version());
                case 2 -> m == null ? "-" : human(m.size());
                case 3 -> r.holders().stream().map(PeerId::toString).collect(Collectors.joining(" "));
                case 4 -> r.subscribers().stream().map(PeerId::toString).collect(Collectors.joining(" "));
                case 5 -> r.myCopy();
                case 6 -> r.subscribed() ? "yes" : "";
                default -> r.lock();
            };
        }
    }

    private final class FileRenderer extends DefaultTableCellRenderer {
        private static final long serialVersionUID = 1L;

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focus,
                int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, selected, focus, row, column);
            FileRow r = files.row(row);
            if (!selected) {
                c.setBackground(r.lock().startsWith("held") ? new Color(0xfe, 0xe2, 0xe2)
                        : r.lock().startsWith("requested") ? Gui.TRACKER_ROW : Color.WHITE);
                Color fg = Color.BLACK;
                if (column == 5) {
                    fg = r.myCopy().equals("up to date") ? Gui.GOOD : r.myCopy().startsWith("edited") ? Gui.BAD : Gui.WARN;
                }
                c.setForeground(fg);
            }
            c.setFont(c.getFont().deriveFont(column == 0 || (column == 7 && !r.lock().isEmpty()) ? Font.BOLD : Font.PLAIN));
            return c;
        }
    }

    /** Label and per-source bar of one download. */
    private static final class DownloadRow {
        final JPanel panel = new JPanel(new BorderLayout(0, 2));
        final JLabel label = new JLabel();
        final SourceBar bar = new SourceBar();
        final JLabel sources = new JLabel();

        DownloadRow() {
            panel.setBorder(BorderFactory.createEmptyBorder(4, 2, 6, 2));
            panel.add(label, BorderLayout.NORTH);
            panel.add(bar, BorderLayout.CENTER);
            panel.add(sources, BorderLayout.SOUTH);
            sources.setFont(sources.getFont().deriveFont(11f));
            panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, 64));
        }

        void update(DownloadProgress d) {
            String state = switch (d.state()) {
                case RUNNING -> "";
                case FINISHED -> "  done, verified";
                case FAILED -> "  FAILED";
            };
            label.setText(d.file() + "  " + d.done() + "/" + d.total() + " chunks" + state);
            label.setForeground(d.state() == DownloadProgress.State.FAILED ? Gui.BAD
                    : d.state() == DownloadProgress.State.FINISHED ? Gui.GOOD : Color.DARK_GRAY);
            bar.setProgress(d);
            StringBuilder text = new StringBuilder("<html>");
            d.bySource().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> text
                    .append("<font color='").append(hex(SourceBar.colorOf(e.getKey()))).append("'>&#9632;</font> ")
                    .append(e.getKey()).append(": ").append(e.getValue()).append("&nbsp;&nbsp; "));
            if (d.reused() > 0) {
                text.append("<font color='").append(hex(SourceBar.REUSED)).append("'>&#9632;</font> reused: ")
                        .append(d.reused());
            }
            sources.setText(text.append("</html>").toString());
        }

        private static String hex(Color c) {
            return String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
        }
    }

    // ================================================================== tests

    /** For tests and screenshots: the frame. */
    JFrame frame() {
        return frame;
    }

    boolean verbose() {
        return verbose;
    }

    /** For tests: the running peer, or {@code null} before it started. */
    Peer peer() {
        return peer;
    }
}
