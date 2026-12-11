package columnar.expr;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.Arrays;

/** A compiled LIKE pattern, matched on Strings or UTF-8 bytes. */
public final class LikePattern {

    private static final int ANY_RUN = -1;
    private static final int ANY_ONE = -2;

    private final int[] codePoints;
    private final int[] bytes;
    /** Set when the pattern is a literal then only %. */
    private final String prefix;
    private final byte[] prefixBytes;

    public LikePattern(String pattern) {
        this.codePoints = pattern.codePoints().map(LikePattern::token).toArray();
        int[] out = new int[pattern.getBytes(UTF_8).length];
        int n = 0;
        for (int cp : codePoints) {
            if (cp < 0) {
                out[n++] = cp;
            } else {
                for (byte b : new String(Character.toChars(cp)).getBytes(UTF_8)) {
                    out[n++] = b & 0xFF;
                }
            }
        }
        this.bytes = Arrays.copyOf(out, n);
        int end = pattern.length();
        while (end > 0 && pattern.charAt(end - 1) == '%') {
            end--;
        }
        String literal = pattern.substring(0, end);
        boolean simple = literal.length() < pattern.length() && literal.indexOf('%') < 0 && literal.indexOf('_') < 0;
        this.prefix = simple ? literal : null;
        this.prefixBytes = simple ? literal.getBytes(UTF_8) : null;
    }

    private static int token(int cp) {
        return cp == '%' ? ANY_RUN : cp == '_' ? ANY_ONE : cp;
    }

    /** Greedy, backtracking only to the last %. */
    public boolean matches(String s) {
        if (prefix != null) {
            return s.startsWith(prefix);
        }
        int[] p = codePoints;
        int ti = 0;
        int pi = 0;
        int star = -1;
        int resume = 0;
        while (ti < s.length()) {
            int cp = s.codePointAt(ti);
            if (pi < p.length && (p[pi] == ANY_ONE || p[pi] == cp)) {
                ti += Character.charCount(cp);
                pi++;
            } else if (pi < p.length && p[pi] == ANY_RUN) {
                star = pi++;
                resume = ti;
            } else if (star >= 0) {
                pi = star + 1;
                resume += Character.charCount(s.codePointAt(resume));
                ti = resume;
            } else {
                return false;
            }
        }
        return restIsRuns(p, pi);
    }

    /** The same walk over bytes; _ takes a whole character. */
    public boolean matches(byte[] data, int from, int to) {
        if (prefixBytes != null) {
            return to - from >= prefixBytes.length
                    && Arrays.equals(data, from, from + prefixBytes.length, prefixBytes, 0, prefixBytes.length);
        }
        int[] p = bytes;
        int ti = from;
        int pi = 0;
        int star = -1;
        int resume = 0;
        while (ti < to) {
            if (pi < p.length && p[pi] == ANY_ONE) {
                ti += utf8Length(data[ti]);
                pi++;
            } else if (pi < p.length && p[pi] == (data[ti] & 0xFF)) {
                ti++;
                pi++;
            } else if (pi < p.length && p[pi] == ANY_RUN) {
                star = pi++;
                resume = ti;
            } else if (star >= 0) {
                pi = star + 1;
                resume += utf8Length(data[resume]);
                ti = resume;
            } else {
                return false;
            }
        }
        return restIsRuns(p, pi);
    }

    private static boolean restIsRuns(int[] p, int pi) {
        while (pi < p.length && p[pi] == ANY_RUN) {
            pi++;
        }
        return pi == p.length;
    }

    private static int utf8Length(byte lead) {
        int b = lead & 0xFF;
        return b >= 0xF0 ? 4 : b >= 0xE0 ? 3 : b >= 0xC0 ? 2 : 1;
    }
}
