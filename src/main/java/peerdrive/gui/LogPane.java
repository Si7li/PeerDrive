package peerdrive.gui;

import java.awt.Color;
import javax.swing.JTextPane;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;
import javax.swing.text.Element;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;

/** Read-only coloured log, keeping the last {@value #MAX_LINES} lines. Used from the Swing thread only. */
final class LogPane extends JTextPane {

    private static final long serialVersionUID = 1L;
    static final int MAX_LINES = 3000;

    LogPane() {
        setEditable(false);
        setFont(Gui.MONO);
    }

    void append(String line, Color color, boolean bold) {
        Document doc = getDocument();
        SimpleAttributeSet style = new SimpleAttributeSet();
        StyleConstants.setForeground(style, color);
        StyleConstants.setBold(style, bold);
        StyleConstants.setFontFamily(style, Gui.MONO.getFamily());
        StyleConstants.setFontSize(style, Gui.MONO.getSize());
        try {
            doc.insertString(doc.getLength(), line + "\n", style);
            Element root = doc.getDefaultRootElement();
            int extra = root.getElementCount() - MAX_LINES;
            if (extra > 0) {
                doc.remove(0, root.getElement(extra - 1).getEndOffset());
            }
        } catch (BadLocationException e) {
            // cannot happen: offsets come from the document itself
        }
        setCaretPosition(doc.getLength());
    }

    void clear() {
        setText("");
    }
}
