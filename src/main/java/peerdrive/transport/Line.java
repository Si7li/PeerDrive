package peerdrive.transport;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * One text line of the protocol: a type and named text fields (PROJECT_PLAN.md §5.2.1). Immutable.
 *
 * <p>Control messages are plain lines; peer messages are turned into lines by
 * {@link LineCodec#toLine(peerdrive.common.Message)}. The order in which fields are written is decided by
 * {@link LineCodec#encode(Line)}, not by this class.
 *
 * @param type   message type, e.g. {@code REGISTER}
 * @param fields field values by key (keys are fixed identifiers: letters, digits, {@code _} and {@code .})
 */
public record Line(String type, SortedMap<String, String> fields) {

    private static final Pattern TYPE = Pattern.compile("[A-Z][A-Z_]*");
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.]+");

    public Line {
        Objects.requireNonNull(type, "type");
        if (!TYPE.matcher(type).matches()) {
            throw new IllegalArgumentException("invalid line type '" + type + "'");
        }
        TreeMap<String, String> copy = new TreeMap<>();
        if (fields != null) {
            fields.forEach((key, value) -> {
                if (!KEY.matcher(key).matches()) {
                    throw new IllegalArgumentException("invalid field key '" + key + "'");
                }
                copy.put(key, Objects.requireNonNull(value, "value of " + key));
            });
        }
        fields = Collections.unmodifiableSortedMap(copy);
    }

    public static Line of(String type) {
        return new Line(type, null);
    }

    public static Line of(Enum<?> type) {
        return of(type.name());
    }

    /** A copy with one more (or a replaced) field. */
    public Line with(String key, Object value) {
        TreeMap<String, String> copy = new TreeMap<>(fields);
        copy.put(key, String.valueOf(value));
        return new Line(type, copy);
    }

    /** A copy with all the given fields added. */
    public Line withAll(Map<String, String> more) {
        TreeMap<String, String> copy = new TreeMap<>(fields);
        copy.putAll(more);
        return new Line(type, copy);
    }

    /** A copy without the field. */
    public Line without(String key) {
        if (!fields.containsKey(key)) {
            return this;
        }
        TreeMap<String, String> copy = new TreeMap<>(fields);
        copy.remove(key);
        return new Line(type, copy);
    }

    public boolean is(Enum<?> t) {
        return type.equals(t.name());
    }

    public boolean has(String key) {
        return fields.containsKey(key);
    }

    /** Value of a field, or {@code null}. */
    public String get(String key) {
        return fields.get(key);
    }

    /** Value of a required field. @throws LineFormatException if it is missing */
    public String require(String key) {
        String value = fields.get(key);
        if (value == null) {
            throw new LineFormatException(type + ": missing field '" + key + "'");
        }
        return value;
    }

    public int intValue(String key) {
        String value = require(key);
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new LineFormatException(type + ": field '" + key + "' is not an integer: " + value);
        }
    }

    public long longValue(String key) {
        String value = require(key);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new LineFormatException(type + ": field '" + key + "' is not an integer: " + value);
        }
    }

    public int intValue(String key, int defaultValue) {
        return has(key) ? intValue(key) : defaultValue;
    }

    @Override
    public String toString() {
        return LineCodec.encode(this);
    }
}
