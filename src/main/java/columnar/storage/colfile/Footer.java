package columnar.storage.colfile;

import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/** The footer: schema, then each row group's chunks. */
record Footer(Schema schema, List<RowGroup> groups) {

    record RowGroup(int rowCount, List<ChunkMeta> chunks) {
    }

    /** Serialized form, ending in a CRC32C of everything before it. */
    byte[] toBytes() {
        ByteBuffer out = ByteBuffer.allocate(1 << 12).order(ByteOrder.LITTLE_ENDIAN);
        out = putInt(out, schema.size());
        for (Field field : schema.fields()) {
            out = putString(out, field.name());
            out = putString(out, field.type().name());
            // Bit 0 is NULL-ability; the next byte holds the scale.
            out = putInt(out, (field.nullable() ? 1 : 0) | field.scale() << 8);
        }
        out = putInt(out, groups.size());
        for (RowGroup group : groups) {
            out = putInt(out, group.rowCount());
            for (int c = 0; c < schema.size(); c++) {
                ChunkMeta chunk = group.chunks().get(c);
                ChunkStats stats = chunk.stats();
                out = room(out, 48).putLong(chunk.offset()).putInt(chunk.length())
                        .putInt(chunk.encoding().ordinal()).putInt(chunk.codec().ordinal()).putInt(chunk.rawLength())
                        .putInt(stats.nullCount())
                        .putInt(stats.hasNaN() ? 1 : 0).putInt(chunk.crc()).putInt(stats.min() == null ? 0 : 1);
                if (stats.min() != null) {
                    out = putValue(out, schema.type(c), stats.min());
                    out = putValue(out, schema.type(c), stats.max());
                }
            }
        }
        CRC32C crc = new CRC32C();
        crc.update(out.array(), 0, out.position());
        out = putInt(out, (int) crc.getValue());
        byte[] bytes = new byte[out.position()];
        System.arraycopy(out.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }

    static Footer parse(byte[] bytes) throws CorruptFileException {
        if (bytes.length < 4) {
            throw new CorruptFileException("footer is " + bytes.length + " bytes");
        }
        ByteBuffer in = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, bytes.length - 4);
        if ((int) crc.getValue() != in.getInt(bytes.length - 4)) {
            throw new CorruptFileException("footer checksum mismatch");
        }
        try {
            List<Field> fields = new ArrayList<>();
            for (int c = count(in); c > 0; c--) {
                String name = getString(in);
                DataType type = DataType.valueOf(getString(in));
                int flags = in.getInt();
                fields.add(new Field(name, type, (flags & 1) != 0, flags >>> 8));
            }
            Schema schema = Schema.of(fields);
            List<RowGroup> groups = new ArrayList<>();
            for (int g = count(in); g > 0; g--) {
                int rows = count(in);
                List<ChunkMeta> chunks = new ArrayList<>();
                for (int c = 0; c < schema.size(); c++) {
                    long offset = in.getLong();
                    int length = count(in);
                    Encoding encoding = Encoding.values()[in.getInt()];
                    Codec codec = Codec.values()[in.getInt()];
                    int rawLength = count(in);
                    int nulls = count(in);
                    boolean nan = in.getInt() != 0;
                    int chunkCrc = in.getInt();
                    boolean hasStats = in.getInt() != 0;
                    Object min = hasStats ? getValue(in, schema.type(c)) : null;
                    Object max = hasStats ? getValue(in, schema.type(c)) : null;
                    chunks.add(new ChunkMeta(offset, length, encoding, codec, rawLength,
                            new ChunkStats(nulls, nan, min, max), chunkCrc));
                }
                groups.add(new RowGroup(rows, chunks));
            }
            if (in.remaining() != 4) {
                throw new CorruptFileException(in.remaining() - 4 + " stray bytes after the footer");
            }
            return new Footer(schema, groups);
        } catch (BufferUnderflowException | IllegalArgumentException | IndexOutOfBoundsException e) {
            throw new CorruptFileException("footer is malformed: " + e);
        }
    }

    private static int count(ByteBuffer in) throws CorruptFileException {
        int n = in.getInt();
        if (n < 0) {
            throw new CorruptFileException("negative count " + n + " in footer");
        }
        return n;
    }

    private static ByteBuffer room(ByteBuffer out, int bytes) {
        if (out.remaining() >= bytes) {
            return out;
        }
        ByteBuffer bigger = ByteBuffer.allocate(Math.max(out.capacity() * 2, out.position() + bytes))
                .order(ByteOrder.LITTLE_ENDIAN);
        return bigger.put(out.array(), 0, out.position());
    }

    private static ByteBuffer putInt(ByteBuffer out, int value) {
        return room(out, 4).putInt(value);
    }

    private static ByteBuffer putString(ByteBuffer out, String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        return room(out, 4 + utf8.length).putInt(utf8.length).put(utf8);
    }

    private static String getString(ByteBuffer in) throws CorruptFileException {
        int length = count(in);
        if (length > in.remaining()) {
            throw new CorruptFileException("a " + length + "-byte string runs past the footer");
        }
        byte[] utf8 = new byte[length];
        in.get(utf8);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    private static ByteBuffer putValue(ByteBuffer out, DataType type, Object value) {
        return switch (type) {
            case INT32, DATE -> room(out, 4).putInt((Integer) value);
            case INT64, DECIMAL -> room(out, 8).putLong((Long) value);
            case DOUBLE -> room(out, 8).putDouble((Double) value);
            case BOOLEAN -> putInt(out, (Boolean) value ? 1 : 0);
            case VARCHAR -> putString(out, (String) value);
        };
    }

    private static Object getValue(ByteBuffer in, DataType type) throws CorruptFileException {
        return switch (type) {
            case INT32, DATE -> in.getInt();
            case INT64, DECIMAL -> in.getLong();
            case DOUBLE -> in.getDouble();
            case BOOLEAN -> in.getInt() != 0;
            case VARCHAR -> getString(in);
        };
    }
}
