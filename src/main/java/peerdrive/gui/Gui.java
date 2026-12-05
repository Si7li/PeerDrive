package peerdrive.gui;

import java.awt.Color;
import java.awt.Font;
import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.UIManager;
import javax.swing.border.Border;

/** Small helpers shared by the windows: look and feel, fonts, colours. */
final class Gui {

    static final Font MONO = new Font(Font.MONOSPACED, Font.PLAIN, 12);
    static final Color GOOD = new Color(0x15, 0x80, 0x3d);
    static final Color BAD = new Color(0xb9, 0x1c, 0x1c);
    static final Color WARN = new Color(0xb4, 0x53, 0x09);
    static final Color INFO = new Color(0x1d, 0x4e, 0xd8);
    static final Color MUTED = new Color(0x6b, 0x72, 0x80);
    static final Color TRACKER_ROW = new Color(0xfe, 0xf3, 0xc7);
    static final Color SELF_ROW = new Color(0xe0, 0xf2, 0xfe);
    static final Color SUSPECT_ROW = new Color(0xfe, 0xe2, 0xe2);

    private Gui() {
    }

    /** Nimbus when available (consistent on Linux, Windows and macOS), otherwise the default look. */
    static void lookAndFeel() {
        try {
            for (UIManager.LookAndFeelInfo info : UIManager.getInstalledLookAndFeels()) {
                if ("Nimbus".equals(info.getName())) {
                    UIManager.setLookAndFeel(info.getClassName());
                    return;
                }
            }
        } catch (ReflectiveOperationException | javax.swing.UnsupportedLookAndFeelException e) {
            // keep the default look and feel
        }
    }

    static Border titled(String title) {
        return BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(title),
                BorderFactory.createEmptyBorder(2, 4, 4, 4));
    }

    static JLabel bold(String text) {
        JLabel label = new JLabel(text);
        label.setFont(label.getFont().deriveFont(Font.BOLD));
        return label;
    }

    /** A small coloured legend entry: a square of the colour, then the text. */
    static JLabel legend(Color color, String text) {
        JLabel label = new JLabel(text);
        label.setIcon(new javax.swing.Icon() {
            @Override
            public void paintIcon(java.awt.Component c, java.awt.Graphics g, int x, int y) {
                g.setColor(color);
                g.fillRoundRect(x, y + 1, 12, 12, 4, 4);
            }

            @Override
            public int getIconWidth() {
                return 12;
            }

            @Override
            public int getIconHeight() {
                return 14;
            }
        });
        label.setIconTextGap(5);
        return label;
    }
}
