package peerdrive.transport;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import peerdrive.common.ControlType;
import peerdrive.common.Message;
import peerdrive.common.MessageId;
import peerdrive.common.MessageType;
import peerdrive.common.PeerId;

/**
 * Text encoding of the protocol (PROJECT_PLAN.md §5.2.1): one message per line,
 * {@code TYPE|key=value|...|.}
 *
 * <ul>
 *   <li><b>End marker:</b> every line ends with the field {@code .}; a line without it was cut off and is
 *       rejected.</li>
 *   <li><b>Field order:</b> type, {@code ls}, header keys {@code id, to, res, lc, vc}, other fields in sorted key
 *       order, end marker. Encoding is deterministic.</li>
 *   <li><b>Escaping</b> of every value: {@code \} as {@code \\}, {@code |} as {@code \p}, LF as {@code \n}, CR as
 *       {@code \r}. Any other {@code \} sequence is malformed. Keys are never escaped.</li>
 *   <li><b>Binary data</b> in Base64.</li>
 *   <li><b>Peer messages</b> ({@link MessageType}) carry the header {@code id=<sender>.<seq>}, {@code to},
 *       {@code res} (omitted when null), {@code lc} (Lamport date), {@code vc} (vector clock
 *       {@code 1:4,3:7}). Control lines ({@link ControlType}) are plain.</li>
 * </ul>
 *
 * <p>Pure functions, no state: safe from any thread.
 */
public final class LineCodec {

    /** The end-marker field. */
    public static final String END = ".";
    /** Link sequence number, added by {@link SocketTransport} to every queued line. */
    public static final String LS = "ls";
    static final List<String> HEADER = List.of("id", "to", "res", "lc", "vc");
    static final Set<String> RESERVED = Set.of(LS, "id", "to", "res", "lc", "vc");

    private LineCodec() {
    }

    /** Whether {@code type} is a peer message type (decoded into a {@link Message}). */
    public static boolean isPeerMessage(String type) {
        for (MessageType t : MessageType.values()) {
            if (t.name().equals(type)) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- lines

    public static String encode(Line line) {
        StringBuilder text = new StringBuilder(line.type());
        Map<String, String> fields = line.fields();
        appendField(text, LS, fields.get(LS));
        for (String key : HEADER) {
            appendField(text, key, fields.get(key));
        }
        fields.forEach((key, value) -> {
            if (!key.equals(LS) && !HEADER.contains(key)) {
                appendField(text, key, value);
            }
        });
        return text.append('|').append(END).toString();
    }

    private static void appendField(StringBuilder text, String key, String value) {
        if (value != null) {
            text.append('|').append(key).append('=').append(escape(value));
        }
    }

    /**
     * Decodes one line.
     *
     * @throws LineFormatException if the line is truncated (no end marker), has an unknown type, a field
     *                             without {@code =}, a duplicate key or a malformed escape
     */
    public static Line decode(String text) {
        if (text == null) {
            throw new LineFormatException("no line");
        }
        if (!text.endsWith("|" + END)) {
            throw new LineFormatException("truncated line (no end marker): " + abbreviate(text));
        }
        String[] parts = text.substring(0, text.length() - 2).split("\\|", -1);
        String type = parts[0];
        if (!ControlType.isControl(type) && !isPeerMessage(type)) {
            throw new LineFormatException("unknown type: " + abbreviate(type));
        }
        TreeMap<String, String> fields = new TreeMap<>();
        for (int i = 1; i < parts.length; i++) {
            String field = parts[i];
            int eq = field.indexOf('=');
            if (eq < 1) {
                throw new LineFormatException("field without key=value: " + abbreviate(field));
            }
            String key = field.substring(0, eq);
            if (fields.put(key, unescape(field.substring(eq + 1))) != null) {
                throw new LineFormatException("duplicate field: " + key);
            }
        }
        try {
            return new Line(type, fields);
        } catch (IllegalArgumentException e) {
            throw new LineFormatException(e.getMessage(), e);
        }
    }

    static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '|' -> out.append("\\p");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    static String unescape(String value) {
        if (value.indexOf('\\') < 0) {
            return value;
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (i + 1 >= value.length()) {
                throw new LineFormatException("dangling escape at end of value");
            }
            char next = value.charAt(++i);
            switch (next) {
                case '\\' -> out.append('\\');
                case 'p' -> out.append('|');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                default -> throw new LineFormatException("invalid escape \\" + next);
            }
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- peer messages

    /** Turns a peer message into a line: header fields, then the payload. */
    public static Line toLine(Message message) {
        TreeMap<String, String> fields = new TreeMap<>();
        message.payload().forEach((key, value) -> {
            if (RESERVED.contains(key)) {
                throw new IllegalArgumentException("payload key '" + key + "' is reserved");
            }
            fields.put(key, value);
        });
        fields.put("id", message.from().value() + "." + message.id().seq());
        fields.put("to", String.valueOf(message.to().value()));
        if (message.resource() != null) {
            fields.put("res", message.resource());
        }
        fields.put("lc", String.valueOf(message.lamport()));
        fields.put("vc", formatVector(message.vector()));
        return new Line(message.type().name(), fields);
    }

    /** Turns a line of a peer-message type back into a {@link Message}. @throws LineFormatException */
    public static Message toMessage(Line line) {
        if (!isPeerMessage(line.type())) {
            throw new LineFormatException("not a peer message: " + line.type());
        }
        try {
            String id = line.require("id");
            int dot = id.indexOf('.');
            if (dot < 1) {
                throw new LineFormatException("invalid id: " + id);
            }
            MessageId messageId = new MessageId(PeerId.of(Integer.parseInt(id.substring(0, dot))),
                    Long.parseLong(id.substring(dot + 1)));
            Map<String, String> payload = new HashMap<>(line.fields());
            RESERVED.forEach(payload::remove);
            return new Message(messageId, MessageType.valueOf(line.type()), PeerId.of(line.intValue("to")),
                    line.get("res"), line.intValue("lc"), parseVector(line.require("vc")), payload);
        } catch (IllegalArgumentException e) { // NumberFormatException, invalid PeerId, negative date
            throw new LineFormatException(line.type() + ": invalid header: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- composite values

    /** Vector clock or version vector as {@code 1:4,3:7} (sorted by PeerId; empty string when empty). */
    public static String formatVector(Map<PeerId, Integer> vector) {
        StringBuilder text = new StringBuilder();
        new TreeMap<>(vector).forEach((peer, value) -> {
            if (!text.isEmpty()) {
                text.append(',');
            }
            text.append(peer.value()).append(':').append(value);
        });
        return text.toString();
    }

    public static Map<PeerId, Integer> parseVector(String text) {
        Map<PeerId, Integer> vector = new TreeMap<>();
        if (text.isEmpty()) {
            return vector;
        }
        for (String entry : text.split(",", -1)) {
            int colon = entry.indexOf(':');
            if (colon < 1) {
                throw new LineFormatException("invalid vector entry: " + entry);
            }
            try {
                int value = Integer.parseInt(entry.substring(colon + 1));
                if (value < 0) {
                    throw new LineFormatException("negative vector entry: " + entry);
                }
                vector.put(PeerId.of(Integer.parseInt(entry.substring(0, colon))), value);
            } catch (IllegalArgumentException e) {
                throw new LineFormatException("invalid vector entry: " + entry, e);
            }
        }
        return vector;
    }

    /** List of PeerIds as {@code 1,3,5}. */
    public static String formatIds(Iterable<PeerId> ids) {
        StringBuilder text = new StringBuilder();
        for (PeerId id : ids) {
            if (!text.isEmpty()) {
                text.append(',');
            }
            text.append(id.value());
        }
        return text.toString();
    }

    public static List<PeerId> parseIds(String text) {
        List<PeerId> ids = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return ids;
        }
        try {
            for (String part : text.split(",", -1)) {
                ids.add(PeerId.of(Integer.parseInt(part)));
            }
        } catch (IllegalArgumentException e) {
            throw new LineFormatException("invalid id list: " + text, e);
        }
        return ids;
    }

    public static String encodeBytes(byte[] data) {
        return Base64.getEncoder().encodeToString(data);
    }

    public static byte[] decodeBytes(String text) {
        try {
            return Base64.getDecoder().decode(text);
        } catch (IllegalArgumentException e) {
            throw new LineFormatException("invalid Base64", e);
        }
    }

    static String abbreviate(String text) {
        return text.length() <= 80 ? text : text.substring(0, 77) + "...";
    }
}
