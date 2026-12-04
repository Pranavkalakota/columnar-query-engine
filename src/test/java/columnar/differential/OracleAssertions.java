package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.QueryResult;

/** One assertion for comparing an engine result to the oracle. */
public final class OracleAssertions {

    private OracleAssertions() {
    }

    public static void assertMatches(ResultTable expected, QueryResult actual, boolean ordered, String where) {
        var diff = new ResultComparator().compare(expected, ResultTable.of(actual), ordered);
        assertTrue(diff.isEmpty(), where + ": " + diff.orElse(""));
    }
}
