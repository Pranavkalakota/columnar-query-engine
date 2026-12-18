package columnar.storage.parquet;

import columnar.storage.colfile.ChunkStats;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/** Parquet column statistics as zone maps; null means unknown. */
final class ParquetStats {

    private ParquetStats() {
    }

    static ChunkStats of(TStruct s, int physical, int rows) {
        if (s == null || !s.has(3)) {
            return null;
        }
        int nulls = (int) Math.min(((Number) s.fields().get(3)).longValue(), rows);
        boolean exact = s.has(6) && s.has(5);
        boolean string = physical == ParquetSchema.BYTE_ARRAY;
        byte[] min = exact ? s.bytes(6) : string ? null : s.bytes(2);
        byte[] max = exact ? s.bytes(5) : string ? null : s.bytes(1);
        if (min == null || max == null) {
            return nulls == rows ? new ChunkStats(nulls, false, null, null) : null;
        }
        Object lo = value(physical, min);
        Object hi = value(physical, max);
        if (lo == null || hi == null) {
            return null;
        }
        boolean floating = physical == ParquetSchema.FLOAT || physical == ParquetSchema.DOUBLE;
        return new ChunkStats(nulls, floating, lo, hi);
    }

    private static Object value(int physical, byte[] b) {
        ByteBuffer in = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        return switch (physical) {
            case ParquetSchema.BOOLEAN -> b.length == 1 ? (Object) (b[0] != 0) : null;
            case ParquetSchema.INT32 -> b.length == 4 ? (Object) in.getInt() : null;
            case ParquetSchema.INT64 -> b.length == 8 ? (Object) in.getLong() : null;
            case ParquetSchema.FLOAT -> b.length == 4 ? (Object) (double) in.getFloat() : null;
            case ParquetSchema.DOUBLE -> b.length == 8 ? (Object) in.getDouble() : null;
            default -> utf8(b);
        };
    }

    /** A truncated bound may end mid-character; then it says nothing. */
    private static String utf8(byte[] b) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
