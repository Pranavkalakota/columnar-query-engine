package columnar.storage.parquet;

import columnar.types.DataType;
import columnar.types.Decimals;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.List;

/** Maps flat Parquet schemas to engine types, or refuses them. */
public final class ParquetSchema {

    static final int BOOLEAN = 0;
    static final int INT32 = 1;
    static final int INT64 = 2;
    static final int FLOAT = 4;
    static final int DOUBLE = 5;
    static final int BYTE_ARRAY = 6;
    private static final String[] PHYSICAL = {"BOOLEAN", "INT32", "INT64", "INT96", "FLOAT", "DOUBLE",
        "BYTE_ARRAY", "FIXED_LEN_BYTE_ARRAY"};

    /** One column: engine type, stored type, and whether NULLs allowed. */
    public record Leaf(String name, DataType type, int physical, boolean optional, int scale) {
    }

    private ParquetSchema() {
    }

    public static List<Leaf> leaves(List<ParquetMetadata.SchemaElement> elements) throws ParquetException {
        if (elements.isEmpty() || elements.get(0).numChildren() != elements.size() - 1) {
            throw ParquetException.unsupported("nested type: the schema is not one flat list of columns");
        }
        List<Leaf> out = new ArrayList<>();
        for (ParquetMetadata.SchemaElement e : elements.subList(1, elements.size())) {
            if (e.numChildren() > 0 || e.type() < 0) {
                throw ParquetException.unsupported("nested type in column " + e.name());
            }
            if (e.repetition() == 2) {
                throw ParquetException.unsupported("repeated column " + e.name());
            }
            DataType type = type(e);
            out.add(new Leaf(e.name(), type, e.type(), e.repetition() != 0, type == DataType.DECIMAL ? scale(e) : 0));
        }
        return out;
    }

    public static Schema schema(List<Leaf> leaves) {
        List<Field> fields = new ArrayList<>();
        leaves.forEach(l -> fields.add(new Field(l.name(), l.type(), true, l.scale())));
        return Schema.of(fields);
    }

    /** Logical types win over the older converted types. */
    private static DataType type(ParquetMetadata.SchemaElement e) throws ParquetException {
        TStruct logical = e.logicalType();
        int converted = e.convertedType();
        String annotation = logical != null ? "logical type " + logical.fields().keySet()
                : converted >= 0 ? "converted type " + converted : null;
        boolean string = logical != null ? logical.has(1) || logical.has(4) || logical.has(12)
                : converted == 0 || converted == 4 || converted == 19;
        boolean date = logical != null ? logical.has(6) : converted == 6;
        boolean decimal = logical != null ? logical.has(5) : converted == 5;
        TStruct integer = logical == null ? null : logical.struct(10);
        boolean plainInt = logical == null ? converted < 0 || converted >= 15 && converted <= 18
                : integer != null && integer.bool(2, true);
        boolean unsigned = logical == null ? converted >= 11 && converted <= 14
                : integer != null && !integer.bool(2, true);
        DataType type = switch (e.type()) {
            case BOOLEAN -> annotation == null ? DataType.BOOLEAN : null;
            case INT32 -> date ? DataType.DATE : plainInt || unsigned && bits(integer, converted) < 32
                    ? DataType.INT32 : null;
            case INT64 -> plainInt ? DataType.INT64 : decimal && scale(e) <= Decimals.MAX_SCALE ? DataType.DECIMAL
                    : null;
            case FLOAT, DOUBLE -> annotation == null ? DataType.DOUBLE : null;
            case BYTE_ARRAY -> string ? DataType.VARCHAR : null;
            default -> null;
        };
        if (type == null) {
            String physical = e.type() < PHYSICAL.length ? PHYSICAL[e.type()] : "type " + e.type();
            throw ParquetException.unsupported(physical + (annotation == null ? "" : " with " + annotation)
                    + " in column " + e.name());
        }
        return type;
    }

    /** The logical type's scale, else the element's own. */
    private static int scale(ParquetMetadata.SchemaElement e) throws ParquetException {
        TStruct logical = e.logicalType() == null ? null : e.logicalType().struct(5);
        return logical != null ? logical.i32(1) : Math.max(e.scale(), 0);
    }

    private static int bits(TStruct integer, int converted) throws ParquetException {
        return integer != null ? integer.i32(1) : converted == 11 ? 8 : converted == 12 ? 16 : 32;
    }
}
