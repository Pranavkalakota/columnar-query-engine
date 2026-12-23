package columnar.differential;

import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.StringJoiner;

/** Random tables with NULLs everywhere, built for both engines. */
final class SyntheticTables {

    /** A batch size no config uses, so every run recuts. */
    static final int LOAD_BATCH = 997;
    private static final String[] STRINGS = {"", "a", "ab", "Z", "\u00e9", "\uD83D\uDE00", "BUILDING", "x y"};

    private SyntheticTables() {
    }

    /** The same random rows, in memory and in DuckDB. */
    static InMemoryTable create(DuckDbOracle oracle, String name, Schema schema, int rows, Random random) {
        List<VectorBatch> batches = new ArrayList<>();
        List<String> tuples = new ArrayList<>(rows);
        for (int start = 0; start < rows; start += LOAD_BATCH) {
            int size = Math.min(LOAD_BATCH, rows - start);
            VectorBatch batch = VectorBatch.allocate(schema, LOAD_BATCH);
            for (int r = 0; r < size; r++) {
                StringJoiner tuple = new StringJoiner(", ", "(", ")");
                for (int c = 0; c < schema.size(); c++) {
                    tuple.add(fill(batch, c, r, start + r, schema.field(c), random));
                }
                tuples.add(tuple.toString());
            }
            batch.setRowCount(size);
            batches.add(batch);
        }
        StringJoiner columns = new StringJoiner(", ");
        for (Field field : schema.fields()) {
            columns.add(field.name() + " " + (field.type() == DataType.DECIMAL ? field.typeName()
                    : SQL_TYPES.get(field.type())));
        }
        oracle.execute("CREATE TABLE " + name + " (" + columns + ")");
        for (int from = 0; from < tuples.size(); from += 5000) {
            oracle.execute("INSERT INTO " + name + " VALUES "
                    + String.join(",\n", tuples.subList(from, Math.min(from + 5000, tuples.size()))));
        }
        return InMemoryTable.of(schema, batches);
    }

    private static final Map<DataType, String> SQL_TYPES = Map.of(
            DataType.INT32, "INTEGER", DataType.INT64, "BIGINT", DataType.DOUBLE, "DOUBLE",
            DataType.DATE, "DATE", DataType.VARCHAR, "VARCHAR");

    /** Coarse at scale 2, so equality and IN find matches. */
    private static long decimal(Field field, long id, Random random) {
        return switch (field.scale()) {
            case 0 -> random.nextInt(2001) - 1000 + id;
            case 2 -> (random.nextInt(4001) - 2000) * 25L;
            default -> random.nextInt(2_000_001) - 1_000_000;
        };
    }

    private static String fill(VectorBatch batch, int column, int r, long id, Field field, Random random) {
        boolean key = field.name().endsWith("_id");
        boolean isNull = !key && random.nextInt(10) == 0;
        switch (field.type()) {
            case INT64 -> {
                long value = key ? id : random.nextInt(5000);
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((LongVector) batch.column(column)).set(r, value);
                return Long.toString(value);
            }
            case INT32 -> {
                int value = key ? (int) id : random.nextInt(50);
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((IntVector) batch.column(column)).set(r, value);
                return Integer.toString(value);
            }
            case DATE -> {
                int day = 9000 + random.nextInt(500);
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((IntVector) batch.column(column)).set(r, day);
                return "DATE '" + LocalDate.ofEpochDay(day) + "'";
            }
            case DOUBLE -> {
                double value = random.nextInt(10_000) / 100.0;
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((DoubleVector) batch.column(column)).set(r, value);
                return Double.toString(value);
            }
            case VARCHAR -> {
                StringVector strings = (StringVector) batch.column(column);
                if (isNull) {
                    strings.appendNull();
                    return "NULL";
                }
                String value = STRINGS[random.nextInt(STRINGS.length)];
                strings.append(value);
                return "'" + value + "'";
            }
            case DECIMAL -> {
                long value = decimal(field, key ? id : 0, random);
                isNull &= !field.name().endsWith("_seq");
                value = isNull || !field.name().endsWith("_seq") ? value : id * 7;
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((LongVector) batch.column(column)).set(r, value);
                return java.math.BigDecimal.valueOf(value, field.scale()).toPlainString();
            }
            default -> throw new IllegalArgumentException("no generator for " + field.type());
        }
    }
}
