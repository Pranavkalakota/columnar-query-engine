package columnar.storage.parquet;

import columnar.types.DataType;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Decodes one column chunk's pages into a vector. */
final class ColumnChunkDecoder {

    private static final int PLAIN = 0;
    private static final int PLAIN_DICTIONARY = 2;
    private static final int RLE = 3;
    private static final int RLE_DICTIONARY = 8;
    private static final String[] ENCODINGS = {"PLAIN", "GROUP_VAR_INT", "PLAIN_DICTIONARY", "RLE", "BIT_PACKED",
        "DELTA_BINARY_PACKED", "DELTA_LENGTH_BYTE_ARRAY", "DELTA_BYTE_ARRAY", "RLE_DICTIONARY", "BYTE_STREAM_SPLIT"};

    private final ParquetSchema.Leaf leaf;
    private final int codec;
    private final ColumnVector out;
    private ColumnVector dictionary;
    private int row;

    private ColumnChunkDecoder(ParquetSchema.Leaf leaf, int codec, int rows) {
        this.leaf = leaf;
        this.codec = codec;
        this.out = vector(leaf.type(), rows);
    }

    /** The chunk's bytes, start to end, as rows values. */
    static ColumnVector decode(ParquetSchema.Leaf leaf, int codec, byte[] chunk, int rows) throws ParquetException {
        ColumnChunkDecoder d = new ColumnChunkDecoder(leaf, codec, rows);
        try {
            int pos = 0;
            while (d.row < rows) {
                ThriftCompactReader thrift = new ThriftCompactReader(chunk, pos, chunk.length - pos);
                ParquetMetadata.PageHeader header = ParquetMetadata.PageHeader.of(thrift.readStruct());
                pos = thrift.position();
                if (header.compressedSize() < 0 || header.compressedSize() > chunk.length - pos) {
                    throw new ParquetException("a page of " + header.compressedSize() + " bytes overruns its chunk");
                }
                d.page(header, chunk, pos);
                pos += header.compressedSize();
            }
        } catch (BufferUnderflowException | IndexOutOfBoundsException e) {
            throw new ParquetException("column " + leaf.name() + " has a short page");
        }
        if (d.out instanceof StringVector s && s.rowCount() != rows) {
            throw new ParquetException("column " + leaf.name() + " decoded the wrong number of rows");
        }
        return d.out;
    }

    private void page(ParquetMetadata.PageHeader h, byte[] chunk, int pos) throws ParquetException {
        switch (h.type()) {
            case ParquetMetadata.PageHeader.DICTIONARY -> {
                ByteBuffer in = Codecs.decompress(codec, chunk, pos, h.compressedSize(), h.uncompressedSize());
                int n = h.dictionary().i32(1);
                requireEncoding(h.dictionary().i32(2), PLAIN, PLAIN_DICTIONARY);
                dictionary = vector(leaf.type(), n);
                int[] rows = new int[n];
                for (int i = 0; i < n; i++) {
                    rows[i] = i;
                }
                Plain.read(in, leaf.physical(), dictionary, rows, n);
            }
            case ParquetMetadata.PageHeader.DATA -> {
                ByteBuffer in = Codecs.decompress(codec, chunk, pos, h.compressedSize(), h.uncompressedSize());
                TStruct d = h.data();
                int values = d.i32(1);
                int[] defs = null;
                if (leaf.optional()) {
                    requireEncoding(d.i32(3), RLE);
                    int length = in.getInt();
                    defs = levels(in.array(), in.arrayOffset() + in.position(), length, values);
                    in.position(in.position() + length);
                }
                values(d.i32(2), in, defs, values);
            }
            case ParquetMetadata.PageHeader.DATA_V2 -> {
                TStruct d = h.dataV2();
                int values = d.i32(1);
                int defLength = d.i32(5);
                int levels = defLength + d.i32(6);
                int[] defs = leaf.optional() ? levels(chunk, pos + d.i32(6), defLength, values) : null;
                ByteBuffer in = d.bool(7, true)
                        ? Codecs.decompress(codec, chunk, pos + levels, h.compressedSize() - levels,
                                h.uncompressedSize() - levels)
                        : ByteBuffer.wrap(chunk, pos + levels, h.compressedSize() - levels).slice()
                                .order(ByteOrder.LITTLE_ENDIAN);
                values(d.i32(4), in, defs, values);
            }
            default -> { }
        }
    }

    /** Flat columns have one definition level: 1 is a value, 0 is NULL. */
    private static int[] levels(byte[] buf, int offset, int length, int values) throws ParquetException {
        int[] defs = new int[values];
        new RleBitPackedDecoder(buf, offset, length, 1).read(defs, 0, values);
        return defs;
    }

    /** Places the page's values at the rows its levels mark present. */
    private void values(int encoding, ByteBuffer in, int[] defs, int values) throws ParquetException {
        if (row + values > out.capacity()) {
            throw new ParquetException("column " + leaf.name() + " has more values than its row group has rows");
        }
        int[] rows = new int[values];
        int present = 0;
        for (int i = 0; i < values; i++) {
            if (defs == null || defs[i] == 1) {
                rows[present++] = row + i;
            } else if (!(out instanceof StringVector)) {
                out.setNull(row + i);
            }
        }
        if (encoding == PLAIN) {
            Plain.read(in, leaf.physical(), out, rows, present);
        } else if (encoding == RLE && out instanceof BooleanVector v) {
            int length = in.getInt();
            int[] bits = new int[present];
            new RleBitPackedDecoder(in.array(), in.arrayOffset() + in.position(), length, 1).read(bits, 0, present);
            for (int i = 0; i < present; i++) {
                v.set(rows[i], bits[i] == 1);
            }
        } else {
            requireEncoding(encoding, PLAIN_DICTIONARY, RLE_DICTIONARY);
            if (dictionary == null) {
                throw new ParquetException("column " + leaf.name() + " has dictionary indexes but no dictionary");
            }
            int[] ids = new int[present];
            new RleBitPackedDecoder(in.array(), in.arrayOffset() + in.position() + 1, in.remaining() - 1,
                    in.get(in.position())).read(ids, 0, present);
            Plain.lookup(dictionary, ids, out, rows, present);
        }
        row += values;
        if (out instanceof StringVector s) {
            Plain.padNulls(s, row);
        }
    }

    private void requireEncoding(int encoding, int... allowed) throws ParquetException {
        for (int a : allowed) {
            if (encoding == a) {
                return;
            }
        }
        String name = encoding >= 0 && encoding < ENCODINGS.length ? ENCODINGS[encoding] : "#" + encoding;
        throw ParquetException.unsupported("encoding " + name + " in column " + leaf.name());
    }

    private static ColumnVector vector(DataType type, int rows) {
        return switch (type) {
            case INT32 -> IntVector.ints(rows);
            case DATE -> IntVector.dates(rows);
            case INT64 -> new LongVector(rows);
            case DOUBLE -> new DoubleVector(rows);
            case BOOLEAN -> new BooleanVector(rows);
            case VARCHAR -> new StringVector(rows);
        };
    }
}
