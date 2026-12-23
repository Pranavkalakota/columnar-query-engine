package columnar.storage.parquet;

import java.util.ArrayList;
import java.util.List;

/** The footer fields this reader uses, by thrift field id. */
public final class ParquetMetadata {

    private ParquetMetadata() {
    }

    public record File(List<SchemaElement> schema, long numRows, List<RowGroup> rowGroups, String createdBy) {
    }

    /** Type, repetition and converted type are -1 when absent. */
    public record SchemaElement(String name, int type, int repetition, int numChildren, int convertedType,
            TStruct logicalType, int scale) {
    }

    public record RowGroup(long numRows, List<Column> columns) {
    }

    /** One column chunk; the dictionary offset is -1 when absent. */
    public record Column(int type, List<String> path, int codec, long numValues, long compressedSize,
            long dataPageOffset, long dictionaryPageOffset, TStruct statistics) {

        /** Where the chunk's first page starts. */
        public long start() {
            return dictionaryPageOffset >= 0 && dictionaryPageOffset < dataPageOffset
                    ? dictionaryPageOffset : dataPageOffset;
        }
    }

    public static File file(TStruct s) throws ParquetException {
        List<SchemaElement> schema = new ArrayList<>();
        for (TStruct e : s.<TStruct>list(2)) {
            schema.add(new SchemaElement(e.string(4), optional(e, 1), optional(e, 3), optional(e, 5) < 0 ? 0
                    : optional(e, 5), optional(e, 6), e.struct(10), optional(e, 7)));
        }
        List<RowGroup> groups = new ArrayList<>();
        for (TStruct g : s.<TStruct>list(4)) {
            List<Column> columns = new ArrayList<>();
            for (TStruct chunk : g.<TStruct>list(1)) {
                if (chunk.has(1)) {
                    throw ParquetException.unsupported("column data in another file, " + chunk.string(1));
                }
                TStruct m = chunk.struct(3);
                if (m == null) {
                    throw new ParquetException("a column chunk has no metadata");
                }
                List<String> path = new ArrayList<>();
                for (Object part : m.<Object>list(3)) {
                    path.add(new String((byte[]) part, java.nio.charset.StandardCharsets.UTF_8));
                }
                columns.add(new Column(m.i32(1), path, m.i32(4), m.i64(5), m.i64(7), m.i64(9),
                        m.has(11) ? m.i64(11) : -1, m.struct(12)));
            }
            groups.add(new RowGroup(g.i64(3), columns));
        }
        return new File(schema, s.i64(3), groups, s.string(6));
    }

    private static int optional(TStruct s, int id) throws ParquetException {
        return s.has(id) ? s.i32(id) : -1;
    }

    /** Header fields: 5 data v1, 7 dictionary, 8 data v2. */
    public record PageHeader(int type, int uncompressedSize, int compressedSize, TStruct data,
            TStruct dictionary, TStruct dataV2) {

        static final int DATA = 0;
        static final int DICTIONARY = 2;
        static final int DATA_V2 = 3;

        static PageHeader of(TStruct s) throws ParquetException {
            return new PageHeader(s.i32(1), s.i32(2), s.i32(3), s.struct(5), s.struct(7), s.struct(8));
        }
    }
}
