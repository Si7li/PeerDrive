package peerdrive.gui;

import java.awt.GraphicsEnvironment;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.ButtonGroup;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import peerdrive.peer.PeerMain;

/**
 * Part 2 GUI entry point (PROJECT_PLAN.md M2.9): one window per peer.
 *
 * <pre>
 * java -cp target/classes peerdrive.gui.PeerGui                      (asks for name, port, ...)
 * java -cp target/classes peerdrive.gui.PeerGui --name A --port 6001 --dir peerA --bootstrap
 * java -cp target/classes peerdrive.gui.PeerGui --name B --port 6002 --dir peerB --chunk-delay-ms 30
 * java -cp target/classes peerdrive.gui.PeerGui --demo               (peers A, B, C, D in one program)
 * </pre>
 *
 * The options are the same as {@code PeerMain}'s. With {@code --demo}, the four peers of the demo scenario run in
 * one program, each in its own window (handy on one screen; separate programs are closer to a real deployment).
 */
public final class PeerGui {

    private PeerGui() {
    }

    public static void main(String[] args) {
        if (args.length == 1 && args[0].equals("--demo")) {
            SwingUtilities.invokeLater(PeerGui::demo);
            return;
        }
        if (args.length == 0) {
            SwingUtilities.invokeLater(PeerGui::askAndStart);
            return;
        }
        PeerMain.Options options;
        try {
            options = PeerMain.parse(args);
        } catch (PeerMain.HelpRequested e) {
            System.out.println(PeerMain.usage().replace("peerdrive.peer.PeerMain", "peerdrive.gui.PeerGui")
                    + "\n  --demo                    (alone) start peers A, B, C and D, one window each");
            return;
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.err.println();
            System.err.println(PeerMain.usage());
            System.exit(2);
            return;
        }
        SwingUtilities.invokeLater(() -> {
            Gui.lookAndFeel();
            open(options, null, () -> System.exit(0));
        });
    }

    private static void open(PeerMain.Options options, Rectangle bounds, Runnable onClosed) {
        PeerWindow window = new PeerWindow(options.config(), options.verbose(), onClosed);
        window.show(bounds);
        window.startPeer();
    }

    /** Start dialog when no option is given. */
    private static void askAndStart() {
        Gui.lookAndFeel();
        JTextField name = new JTextField("A", 10);
        JTextField port = new JTextField("6001", 6);
        JTextField dir = new JTextField("", 12);
        JRadioButton bootstrap = new JRadioButton("First peer: becomes P1 and the tracker", true);
        JRadioButton multicast = new JRadioButton("Find the tracker on the network (multicast)");
        JRadioButton join = new JRadioButton("Join a running peer at");
        JTextField contact = new JTextField("localhost:6001", 14);
        ButtonGroup mode = new ButtonGroup();
        mode.add(bootstrap);
        mode.add(multicast);
        mode.add(join);
        JTextField chunkDelay = new JTextField("0", 5);
        JCheckBox verbose = new JCheckBox("Show chunk messages in the log");

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(3, 3, 3, 3);
        c.anchor = GridBagConstraints.WEST;
        int row = 0;
        row = line(form, c, row, "Name", name);
        row = line(form, c, row, "TCP port", port);
        row = line(form, c, row, "Folder (empty: peer<name>)", dir);
        c.gridx = 0;
        c.gridy = row++;
        c.gridwidth = 2;
        form.add(bootstrap, c);
        c.gridy = row++;
        form.add(multicast, c);
        JPanel joinRow = new JPanel();
        joinRow.add(join);
        joinRow.add(contact);
        c.gridy = row++;
        form.add(joinRow, c);
        c.gridwidth = 1;
        row = line(form, c, row, "Chunk delay ms (demo)", chunkDelay);
        c.gridx = 0;
        c.gridy = row;
        c.gridwidth = 2;
        form.add(verbose, c);

        while (true) {
            int answer = JOptionPane.showConfirmDialog(null, form, "Start a PeerDrive peer",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
            if (answer != JOptionPane.OK_OPTION) {
                System.exit(0);
                return;
            }
            List<String> args = new ArrayList<>(List.of("--name", name.getText().strip(), "--port", port.getText().strip()));
            if (!dir.getText().isBlank()) {
                args.addAll(List.of("--dir", dir.getText().strip()));
            }
            if (bootstrap.isSelected()) {
                args.add("--bootstrap");
            } else if (join.isSelected()) {
                args.addAll(List.of("--join", contact.getText().strip()));
            }
            if (!chunkDelay.getText().isBlank() && !chunkDelay.getText().strip().equals("0")) {
                args.addAll(List.of("--chunk-delay-ms", chunkDelay.getText().strip()));
            }
            if (verbose.isSelected()) {
                args.add("--verbose");
            }
            try {
                PeerMain.Options options = PeerMain.parse(args.toArray(String[]::new));
                open(options, null, () -> System.exit(0));
                return;
            } catch (IllegalArgumentException e) {
                JOptionPane.showMessageDialog(null, e.getMessage(), "Invalid options", JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    private static int line(JPanel form, GridBagConstraints c, int row, String label, JTextField field) {
        c.gridwidth = 1;
        c.gridx = 0;
        c.gridy = row;
        form.add(new JLabel(label), c);
        c.gridx = 1;
        form.add(field, c);
        return row + 1;
    }

    /**
     * The demo scenario's four peers, one window each, tiled on the screen. A is started first (bootstrap); the
     * others start a moment later. B and C download slowly so the parallel download is visible; C joins through B
     * to show the redirect.
     */
    private static void demo() {
        Gui.lookAndFeel();
        String[][] peers = {
            {"--name", "A", "--port", "6001", "--dir", "peerA", "--bootstrap"},
            {"--name", "B", "--port", "6002", "--dir", "peerB", "--join", "localhost:6001", "--chunk-delay-ms", "30"},
            {"--name", "C", "--port", "6003", "--dir", "peerC", "--join", "localhost:6002", "--chunk-delay-ms", "30"},
            {"--name", "D", "--port", "6004", "--dir", "peerD", "--join", "localhost:6001"},
        };
        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        int w = screen.width / 2;
        int h = screen.height / 2;
        AtomicInteger open = new AtomicInteger(peers.length);
        Runnable closed = () -> {
            if (open.decrementAndGet() == 0) {
                System.exit(0);
            }
        };
        for (int i = 0; i < peers.length; i++) {
            PeerMain.Options options = PeerMain.parse(peers[i]);
            Rectangle bounds = new Rectangle(screen.x + (i % 2) * w, screen.y + (i / 2) * h, w, h);
            PeerWindow window = new PeerWindow(options.config(), options.verbose(), closed);
            window.show(bounds);
            // A must be the tracker before the others look for it: stagger the starts.
            javax.swing.Timer start = new javax.swing.Timer(i == 0 ? 0 : 1500 + 700 * i, e -> window.startPeer());
            start.setRepeats(false);
            start.start();
        }
    }
}
