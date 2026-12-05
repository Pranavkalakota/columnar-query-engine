package columnar.storage.colfile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.types.DataType;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EncodingTest {

    private static final DataType[] TYPES = {DataType.INT32, DataType.DATE, DataType.INT64, DataType.DOUBLE,
        DataType.VARCHAR};
    private static final double[] ODD_DOUBLES = {Double.NaN, -0.0, 0.0, Double.NEGATIVE_INFINITY};

    /** Values 0..distinct-1, sorted or shuffled, with optional NULLs. */
    private static ColumnVector column(DataType type, int rows, int distinct, boolean sorted, boolean nulls,
            Random random) {
        ColumnVector v = switch (type) {
            case INT32 -> IntVector.ints(rows);
            case DATE -> IntVector.dates(rows);
            case INT64 -> new LongVector(rows);
            case DOUBLE -> new DoubleVector(rows);
            default -> new StringVector(rows);
        };
        for (int i = 0; i < rows; i++) {
            int k = sorted ? (int) ((long) i * distinct / rows) : random.nextInt(distinct);
            boolean isNull = nulls && random.nextInt(5) == 0;
            switch (v) {
                case IntVector x -> x.set(i, isNull ? 0 : k - distinct / 2);
                case LongVector x -> x.set(i, isNull ? 0 : k * 1_000_000_007L);
                case DoubleVector x -> x.set(i, isNull ? 0 : k < ODD_DOUBLES.length ? ODD_DOUBLES[k] : k / 4.0);
                case StringVector x -> x.append(isNull ? "" : "k" + k);
                default -> throw new IllegalStateException();
            }
            if (isNull) {
                v.setNull(i);
            }
        }
        return v;
    }

    private static List<Object> values(ColumnVector v, int rows) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            out.add(v.valueAt(i));
        }
        return out;
    }

    private static ColumnVector decode(Encoding encoding, byte[] bytes, DataType type, int rows, int nulls)
            throws CorruptFileException {
        return Chunks.decode(encoding, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), type, rows, nulls);
    }

    @Test
    @DisplayName("every applicable encoding decodes back exactly, for 2,000 random chunks")
    void everyCandidateRoundTrips() throws CorruptFileException {
        Random random = new Random(20261205L);
        for (int trial = 0; trial < 2_000; trial++) {
            DataType type = TYPES[trial % TYPES.length];
            int rows = 1 + random.nextInt(random.nextBoolean() ? 20 : 3_000);
            int distinct = 1 + random.nextInt(random.nextBoolean() ? 8 : rows);
            ColumnVector v = column(type, rows, distinct, random.nextBoolean(), random.nextBoolean(), random);
            int nulls = ChunkStats.of(v, rows).nullCount();
            for (Map.Entry<Encoding, byte[]> entry : Chunks.candidates(v, rows, nulls).entrySet()) {
                ColumnVector back = decode(entry.getKey(), entry.getValue(), type, rows, nulls);
                assertEquals(values(v, rows), values(back, rows), "trial " + trial + " " + type + " " + entry.getKey());
            }
        }
    }

    @Test
    @DisplayName("unique values get no dictionary, so the chunk stays PLAIN")
    void highCardinalityFallsBackToPlain() {
        Random random = new Random(1);
        for (DataType type : TYPES) {
            ColumnVector v = column(type, 10_000, 10_000, true, false, random);
            assertEquals(10_000, values(v, 10_000).stream().distinct().count(), type.name());
            assertFalse(Chunks.candidates(v, 10_000, 0).containsKey(Encoding.DICTIONARY), type.name());
            assertEquals(Encoding.PLAIN, Chunks.smallest(v, 10_000, 0).getKey(), type.name());
        }
    }

    @Test
    @DisplayName("sorted data picks RLE, far smaller than PLAIN; shuffled picks DICTIONARY")
    void rleWinsOnSortedData() {
        Random random = new Random(2);
        for (DataType type : TYPES) {
            ColumnVector sorted = column(type, 10_000, 100, true, false, random);
            Map<Encoding, byte[]> options = Chunks.candidates(sorted, 10_000, 0);
            assertTrue(options.get(Encoding.RLE).length * 10 < options.get(Encoding.PLAIN).length, type.name());
            assertEquals(Encoding.RLE, Chunks.smallest(sorted, 10_000, 0).getKey(), type.name());
            ColumnVector shuffled = column(type, 10_000, 100, false, false, random);
            assertEquals(Encoding.DICTIONARY, Chunks.smallest(shuffled, 10_000, 0).getKey(), type.name());
        }
    }
}
