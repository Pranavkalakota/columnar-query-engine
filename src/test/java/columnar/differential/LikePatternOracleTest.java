package columnar.differential;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.expr.LikePattern;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.StringJoiner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** LIKE matching pinned to DuckDB, on Strings and bytes. */
class LikePatternOracleTest {

    private static final String[] PIECES = {"a", "b", "é", "😀", "%", "_", "\\", "\n"};

    private static String piece(Random random, int max) {
        StringBuilder out = new StringBuilder();
        for (int n = random.nextInt(max + 1); n > 0; n--) {
            out.append(PIECES[random.nextInt(PIECES.length)]);
        }
        return out.toString();
    }

    /** A pattern built from the text, so it often matches. */
    private static String derived(String text, Random random) {
        StringBuilder out = new StringBuilder();
        text.codePoints().forEach(cp -> {
            int roll = random.nextInt(5);
            out.append(roll == 0 ? "_" : roll == 1 ? "%" : Character.toString(cp));
        });
        return random.nextBoolean() ? out.append('%').toString() : out.toString();
    }

    @Test
    @DisplayName("5,000 random LIKEs agree with DuckDB on Strings and bytes")
    void likeMatchesDuckDb() {
        Random random = new Random(11L);
        List<String[]> pairs = new ArrayList<>();
        StringJoiner rows = new StringJoiner(", ");
        List<List<Object>> expected;
        for (int i = 0; i < 5_000; i++) {
            String text = piece(random, 6).replace("%", "").replace("_", "");
            String[] pair = {text, random.nextInt(3) == 0 ? derived(text, random) : piece(random, 5)};
            pairs.add(pair);
            rows.add("(" + i + ", '" + pair[0].replace("'", "''") + "', '" + pair[1].replace("'", "''") + "')");
        }
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            oracle.execute("CREATE TABLE likes AS SELECT * FROM (VALUES " + rows + ") v(i, s, p)");
            expected = oracle.query("SELECT i, s LIKE p FROM likes ORDER BY i").rows();
        }
        int matches = 0;
        for (int i = 0; i < pairs.size(); i++) {
            String s = pairs.get(i)[0];
            LikePattern pattern = new LikePattern(pairs.get(i)[1]);
            boolean want = (Boolean) expected.get(i).get(1);
            byte[] bytes = s.getBytes(UTF_8);
            assertEquals(want, pattern.matches(s), "'" + s + "' LIKE '" + pairs.get(i)[1] + "'");
            assertEquals(want, pattern.matches(bytes, 0, bytes.length), "bytes of '" + s + "'");
            matches += want ? 1 : 0;
        }
        assertTrue(matches > 1_000 && matches < 4_000, matches + " matches; the test should see both");
    }
}
