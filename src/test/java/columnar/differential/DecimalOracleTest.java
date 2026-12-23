package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.QueryResult;
import columnar.catalog.Catalog;
import columnar.sql.Binder;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.storage.InMemoryTable;
import columnar.storage.RowGroupFile;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.storage.parquet.ParquetReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Exact DECIMAL arithmetic on every engine, against DuckDB's. */
class DecimalOracleTest {

    static final Schema M = Schema.of(Field.of("m_id", DataType.INT64), Field.of("m_k", DataType.INT32),
            Field.decimal("m_p", 2), Field.decimal("m_q", 4), Field.decimal("m_r", 0),
            Field.of("m_v", DataType.DOUBLE), Field.of("m_g", DataType.VARCHAR), Field.decimal("m_seq", 2));
    static final Schema N = Schema.of(Field.of("n_id", DataType.INT64), Field.decimal("n_p", 2),
            Field.decimal("n_q", 4));

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    /** Memory, then colfiles with small groups, then DuckDB's Parquet. */
    private static final List<Catalog> catalogs = List.of(new Catalog(), new Catalog(), new Catalog());
    private static final List<RowGroupFile> files = new ArrayList<>();

    @BeforeAll
    static void load() throws IOException {
        Random random = new Random(20261223L);
        oracle = DuckDbOracle.inMemory();
        register("m", SyntheticTables.create(oracle, "m", M, 3_000, random));
        register("n", SyntheticTables.create(oracle, "n", N, 700, random));
    }

    private static void register(String name, InMemoryTable table) throws IOException {
        catalogs.get(0).register(name, table);
        Path colfile = dir.resolve(name + ".cqf");
        ColFileWriter.write(colfile, table.schema(), table.batches(), 300);
        files.add(ColFileReader.open(colfile));
        catalogs.get(1).register(name, files.getLast());
        Path parquet = dir.resolve(name + ".parquet");
        oracle.execute("COPY " + name + " TO '" + DuckDbOracle.quote(parquet) + "' (FORMAT PARQUET, ROW_GROUP_SIZE 300)");
        files.add(ParquetReader.open(parquet));
        catalogs.get(2).register(name, files.getLast());
    }

    @AfterAll
    static void close() throws IOException {
        oracle.close();
        for (RowGroupFile file : files) {
            file.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "SELECT m_id, m_p, m_q, m_r FROM m",
        "SELECT m_id, m_p + m_q, m_p - m_q, m_q - m_r, m_p + m_r FROM m",
        "SELECT m_id, m_p * m_q, m_p * m_r * m_q, m_p * m_p FROM m",
        "SELECT m_id, -m_p, m_p * 2, m_p + 1, 1 - m_q, m_k * m_p, m_k + m_q FROM m",
        "SELECT m_id, m_p * 1.5, m_p + 0.125, 100.00 * m_p, m_k + 0.5, 0.1 + 0.2 FROM m",
        "SELECT m_id, m_p / 4, m_p + m_v, m_q * m_v, m_v - 0.25 FROM m",
        "SELECT m_id FROM m WHERE m_p > 10",
        "SELECT m_id FROM m WHERE m_p >= 1.5 AND m_q < 0.25",
        "SELECT m_id FROM m WHERE m_p BETWEEN -2.25 AND 20",
        "SELECT m_id FROM m WHERE m_p = m_q",
        "SELECT m_id FROM m WHERE m_k < m_p",
        "SELECT m_id FROM m WHERE m_p > m_v",
        "SELECT m_id FROM m WHERE m_v > 1.25",
        "SELECT m_id FROM m WHERE m_k > 2.5",
        "SELECT m_id FROM m WHERE m_p IN (1.50, 2, 10.5, -0.25)",
        "SELECT m_id FROM m WHERE m_p NOT IN (1.5, 2.25) AND m_p < 3",
        "SELECT m_id FROM m WHERE m_r IN (5, 7.0)",
        "SELECT m_id FROM m WHERE m_p * 4 = m_r",
        "SELECT m_id FROM m WHERE m_p + m_q > 0.5 OR m_p IS NULL",
        "SELECT m_id, m_seq FROM m WHERE m_seq < 3.50",
        "SELECT m_id FROM m WHERE m_seq BETWEEN 100 AND 120.07",
        "SELECT m_id FROM m WHERE m_seq = 21.07 OR m_seq >= 209.93",
        "SELECT m_id FROM m WHERE m_seq > 20.995 AND m_seq < 21.5",
        "SELECT m_id FROM m WHERE m_seq < 2 OR m_seq > 1e2 AND m_seq < 101",
        "SELECT m_id, CASE WHEN m_k > 10 THEN m_p ELSE m_q END FROM m",
        "SELECT m_id, CASE WHEN m_k > 10 THEN m_p ELSE 0 END, CASE WHEN m_p > 0 THEN m_v END FROM m",
        "SELECT m_id, CASE WHEN m_k > 25 THEN m_r WHEN m_k > 5 THEN m_p END FROM m",
        "SELECT sum(m_p), sum(m_q), sum(m_r), min(m_p), max(m_q), count(m_p), avg(m_p), avg(m_q) FROM m",
        "SELECT sum(m_p * m_q), sum(m_p + m_k), sum(m_p * 1.5), avg(m_p * m_q) FROM m",
        "SELECT sum(m_p) FROM m WHERE m_k > 1000",
        "SELECT m_g, sum(m_p), min(m_q), max(m_p), avg(m_q), count(*) FROM m GROUP BY m_g",
        "SELECT m_k, sum(m_p * m_q), sum(CASE WHEN m_p > 0 THEN m_p ELSE 0 END) FROM m GROUP BY m_k",
        "SELECT m_p, count(*) FROM m GROUP BY m_p",
        "SELECT m_r, sum(m_p) FROM m WHERE m_p < 5 GROUP BY m_r",
        "SELECT m_id, m_p FROM m ORDER BY m_p DESC, m_id LIMIT 40 -- ordered",
        "SELECT m_id, m_q FROM m ORDER BY m_q, m_id LIMIT 25 -- ordered",
        "SELECT m_id, n_id FROM m JOIN n ON m_p = n_p WHERE m_k < 3",
        "SELECT m_id, n_id, m_q + n_q FROM m JOIN n ON m_id = n_id",
        "SELECT m_id, n_q FROM m LEFT JOIN n ON m_p = n_p AND n_q > 0 WHERE m_k = 7",
        "SELECT n_p, sum(m_q), count(*) FROM m JOIN n ON m_p = n_p GROUP BY n_p",
    })
    void matchesDuckDb(String sql) {
        ResultTable expected = oracle.query(sql);
        boolean ordered = sql.contains("-- ordered");
        for (int source = 0; source < catalogs.size(); source++) {
            for (EngineKind kind : EngineKind.values()) {
                for (ExecConfig config : OptimizerVariants.of(kind)) {
                    var plan = Binder.bind(sql, catalogs.get(source)).plan();
                    QueryResult result = new Engine().execute(plan, config);
                    var diff = new ResultComparator().compare(expected, ResultTable.of(result), ordered);
                    assertTrue(diff.isEmpty(), "source " + source + ", " + config + ": " + diff.orElse(""));
                }
            }
        }
    }
}
