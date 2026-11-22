package com.proofix.runner.facts;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.proofix.runner.facts.model.Facts;

import java.nio.charset.StandardCharsets;

/**
 * Serializes facts.json deterministically: fixed property order, LF line endings on every
 * platform (Jackson defaults to the system separator), UTF-8, trailing newline.
 */
public final class FactsWriter {
    private FactsWriter() {}

    private static final ObjectWriter WRITER;
    private static final ObjectWriter IN_ORDER;

    static {
        DefaultIndenter lf = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withSeparators(Separators.createDefaultInstance()
                        .withObjectFieldValueSpacing(Separators.Spacing.AFTER));
        printer.indentObjectsWith(lf);
        printer.indentArraysWith(lf);
        WRITER = new ObjectMapper()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .writer(printer);
        IN_ORDER = new ObjectMapper().writer(printer);
    }

    public static byte[] toBytes(Facts facts) {
        return toBytes((Object) facts);
    }

    /** Any value in the same deterministic layout; map keys sorted. */
    public static byte[] toBytes(Object value) {
        return write(WRITER, value);
    }

    /**
     * The same layout, but map entries keep their insertion order (`ask` answers are built in a
     * fixed order from sorted data, so the bytes are still deterministic).
     */
    public static byte[] toBytesInOrder(Object value) {
        return write(IN_ORDER, value);
    }

    private static byte[] write(ObjectWriter writer, Object value) {
        try {
            String json = writer.writeValueAsString(value) + "\n";
            return json.getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("json serialization failed", e);
        }
    }
}
