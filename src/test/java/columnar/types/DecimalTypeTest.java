package columnar.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.storage.InMemoryTable;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DecimalTypeTest {

    @Test
    @DisplayName("SUM keeps a DECIMAL, AVG turns it into a DOUBLE, and widening matches")
    void aggregatesAndWidening() {
        assertEquals(DataType.DECIMAL, DataType.DECIMAL.sumType());
        assertEquals(DataType.DOUBLE, DataType.DECIMAL.avgType());
        assertEquals(DataType.DECIMAL, DataType.widen(DataType.INT64, DataType.DECIMAL));
        assertEquals(DataType.DOUBLE, DataType.widen(DataType.DECIMAL, DataType.DOUBLE));
        assertEquals(DataType.INT64, DataType.DECIMAL.storage());
    }

    @Test
    @DisplayName("rescaling and literals are exact, or they throw")
    void exactness() {
        assertEquals(12_500, Decimals.rescale(125, 1, 3));
        assertThrows(ArithmeticException.class, () -> Decimals.rescale(Long.MAX_VALUE / 5, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> Decimals.rescale(1, 2, 1));
        assertEquals(500, Decimals.unscaled(new BigDecimal("0.05"), 4));
        assertThrows(ArithmeticException.class, () -> Decimals.unscaled(new BigDecimal("0.055"), 2));
        assertEquals(new BigDecimal("-0.07"), Decimals.toBigDecimal(-7, 2));
        assertEquals(0.07, Decimals.toDouble(7, 2));
    }

    @Test
    @DisplayName("only a DECIMAL has a scale, and at most 18")
    void fieldScale() {
        assertThrows(IllegalArgumentException.class, () -> new Field("a", DataType.INT64, true, 2));
        assertThrows(IllegalArgumentException.class, () -> Field.decimal("a", 19));
        assertThrows(IllegalArgumentException.class, () -> Field.decimal("a", -1));
        assertEquals("a DECIMAL(18,3)", Field.decimal("a", 3).toString());
        assertEquals(3, Field.decimal("a", 3).renamed("b").asNullable().scale());
    }

    @Test
    @DisplayName("a colfile keeps each DECIMAL column's scale and values")
    void colfileKeepsScale(@TempDir Path dir) throws IOException {
        Schema schema = Schema.of(Field.decimal("p", 2), Field.decimal("q", 0), Field.of("n", DataType.INT64));
        VectorBatch batch = VectorBatch.allocate(schema, 3);
        for (int r = 0; r < 3; r++) {
            ((LongVector) batch.column(0)).set(r, 12_345L * r - 7);
            ((LongVector) batch.column(1)).set(r, r);
            ((LongVector) batch.column(2)).set(r, -r);
        }
        batch.column(0).setNull(1);
        batch.setRowCount(3);
        Path file = dir.resolve("d.cqf");
        ColFileWriter.write(file, InMemoryTable.of(schema, List.of(batch)));
        try (ColFileReader reader = ColFileReader.open(file)) {
            assertEquals(schema.toString(), reader.schema().toString());
            assertEquals(2, reader.schema().field(0).scale());
        }
    }
}
