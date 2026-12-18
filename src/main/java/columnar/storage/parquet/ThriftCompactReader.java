package columnar.storage.parquet;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Thrift's compact protocol, decoded generically; unknown fields are kept. */
public final class ThriftCompactReader {

    static final int STOP = 0;
    static final int TRUE = 1;
    static final int FALSE = 2;
    static final int BYTE = 3;
    static final int I16 = 4;
    static final int I32 = 5;
    static final int I64 = 6;
    static final int DOUBLE = 7;
    static final int BINARY = 8;
    static final int LIST = 9;
    static final int SET = 10;
    static final int MAP = 11;
    static final int STRUCT = 12;
    private static final int MAX_DEPTH = 64;

    private final byte[] buf;
    private final int end;
    private int pos;
    private int depth;

    public ThriftCompactReader(byte[] buf, int offset, int length) {
        this.buf = buf;
        this.pos = offset;
        this.end = offset + length;
    }

    /** Bytes consumed so far, from the start of the array. */
    public int position() {
        return pos;
    }

    public TStruct readStruct() throws ParquetException {
        if (++depth > MAX_DEPTH) {
            throw new ParquetException("thrift structs nest deeper than " + MAX_DEPTH);
        }
        Map<Integer, Object> fields = new HashMap<>();
        int id = 0;
        while (true) {
            int header = readByte();
            int type = header & 0x0f;
            if (type == STOP) {
                break;
            }
            int delta = (header >>> 4) & 0x0f;
            id = delta != 0 ? id + delta : (int) zigzag(readVarint());
            fields.put(id, type == TRUE || type == FALSE ? Boolean.valueOf(type == TRUE) : value(type));
        }
        depth--;
        return new TStruct(fields);
    }

    private Object value(int type) throws ParquetException {
        return switch (type) {
            case TRUE, FALSE -> readByte() == TRUE;
            case BYTE -> (int) (byte) readByte();
            case I16, I32 -> (int) zigzag(readVarint());
            case I64 -> zigzag(readVarint());
            case DOUBLE -> Double.longBitsToDouble(littleEndianLong());
            case BINARY -> binary();
            case LIST, SET -> list();
            case MAP -> map();
            case STRUCT -> readStruct();
            default -> throw new ParquetException("unknown thrift type " + type + " at byte " + (pos - 1));
        };
    }

    private List<Object> list() throws ParquetException {
        int header = readByte();
        int size = (header >>> 4) & 0x0f;
        if (size == 15) {
            size = length();
        }
        int type = header & 0x0f;
        List<Object> out = new ArrayList<>(Math.min(size, end - pos));
        for (int i = 0; i < size; i++) {
            out.add(value(type));
        }
        return out;
    }

    private Map<Object, Object> map() throws ParquetException {
        int size = length();
        Map<Object, Object> out = new LinkedHashMap<>();
        if (size > 0) {
            int types = readByte();
            for (int i = 0; i < size; i++) {
                out.put(value((types >>> 4) & 0x0f), value(types & 0x0f));
            }
        }
        return out;
    }

    private byte[] binary() throws ParquetException {
        int length = length();
        require(length);
        byte[] out = new byte[length];
        System.arraycopy(buf, pos, out, 0, length);
        pos += length;
        return out;
    }

    private int length() throws ParquetException {
        long n = readVarint();
        if (n < 0 || n > end - pos) {
            throw new ParquetException("thrift length " + n + " runs past the end at byte " + pos);
        }
        return (int) n;
    }

    /** Unsigned LEB128, at most ten bytes for 64 bits. */
    long readVarint() throws ParquetException {
        long value = 0;
        for (int shift = 0; shift < 70; shift += 7) {
            int b = readByte();
            value |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new ParquetException("varint longer than ten bytes at byte " + pos);
    }

    static long zigzag(long n) {
        return (n >>> 1) ^ -(n & 1);
    }

    private long littleEndianLong() throws ParquetException {
        require(8);
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (buf[pos + i] & 0xffL);
        }
        pos += 8;
        return v;
    }

    private int readByte() throws ParquetException {
        require(1);
        return buf[pos++] & 0xff;
    }

    private void require(int n) throws ParquetException {
        if (n > end - pos) {
            throw new ParquetException("thrift data ends at byte " + end + ", needed " + n + " more from " + pos);
        }
    }
}
