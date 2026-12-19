package columnar.cli;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.QueryResult;
import columnar.catalog.Catalog;
import columnar.plan.optimizer.Optimizer;
import columnar.sql.Binder;
import columnar.sql.SqlException;
import columnar.storage.parquet.ParquetReader;
import columnar.tpch.TpchLoader;
import columnar.types.Field;
import columnar.types.Schema;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/** A SQL prompt; statements end with a semicolon. */
public final class Repl {

    private final Catalog catalog;
    private final BufferedReader in;
    private final PrintStream out;
    private final boolean interactive;
    private final Engine engine = new Engine();
    private final ResultPrinter printer = new ResultPrinter(40);
    private EngineKind kind = EngineKind.VECTOR;
    private int batchSize = ExecConfig.DEFAULT_BATCH_SIZE;
    private int threads = 1;
    private boolean timer = true;
    private final Set<String> rulesOff = new TreeSet<>();

    public Repl(Catalog catalog, BufferedReader in, PrintStream out, boolean interactive) {
        this.catalog = catalog;
        this.in = in;
        this.out = out;
        this.interactive = interactive;
    }

    public static void main(String[] args) throws IOException {
        Repl repl = new Repl(new Catalog(), new BufferedReader(new InputStreamReader(System.in,
                StandardCharsets.UTF_8)), System.out, System.console() != null);
        if (args.length > 0) {
            repl.command(".load tpch " + args[0]);
        }
        repl.run();
    }

    public void run() throws IOException {
        if (interactive) {
            out.println("columnar SQL. End statements with ';'. Type .help for commands.");
        }
        StringBuilder statement = new StringBuilder();
        while (true) {
            if (interactive) {
                out.print(statement.isEmpty() ? "columnar> " : "     ...> ");
                out.flush();
            }
            String line = in.readLine();
            if (line == null) {
                if (!statement.toString().isBlank()) {
                    execute(statement.toString());
                }
                return;
            }
            if (statement.isEmpty() && line.strip().startsWith(".")) {
                if (!command(line.strip())) {
                    return;
                }
                continue;
            }
            statement.append(line).append('\n');
            if (line.strip().endsWith(";")) {
                execute(statement.toString());
                statement.setLength(0);
            }
        }
    }

    void execute(String sql) {
        try {
            Binder.Bound bound = Binder.bind(sql, catalog);
            if (bound.explain()) {
                out.print(PlanPrinter.print(Optimizer.optimize(bound.plan(), rulesOff), catalog));
                return;
            }
            EngineKind ran = kind;
            long start = System.nanoTime();
            QueryResult result;
            try {
                result = engine.execute(bound.plan(), config(kind));
            } catch (UnsupportedOperationException refused) {
                ran = EngineKind.ROW_TUNED;
                start = System.nanoTime();
                result = engine.execute(bound.plan(), config(ran));
                out.println("(the vector engine has no kernel for this query: " + refused.getMessage() + ")");
            }
            double millis = (System.nanoTime() - start) / 1e6;
            printer.print(result, out);
            if (timer) {
                String workers = threads > 1 && ran == EngineKind.VECTOR ? ", " + threads + " threads" : "";
                out.printf("Run time: %.1f ms on %s%s%n", millis, name(ran), workers);
            }
        } catch (SqlException e) {
            out.println("Error: " + e.getMessage());
        } catch (RuntimeException e) {
            out.println("Error: " + e);
        }
    }

    /** Runs a dot-command; false means quit. */
    boolean command(String line) {
        String[] words = line.split("\\s+");
        switch (words[0].toLowerCase(Locale.ROOT)) {
            case ".quit", ".exit" -> {
                return false;
            }
            case ".help" -> out.println("""
                    .load tpch <dir>   load the TPC-H .tbl files in a directory
                    .load parquet <file> <name>  scan a Parquet file as a table
                    .tables            list tables
                    .schema <table>    show a table's columns
                    .engine <kind>     row, rowtuned or vector
                    .batch <n>         rows per batch
                    .threads <n>       worker threads, vector engine only
                    .timer on|off      print each query's run time
                    .rule <name> on|off switch an optimizer rule; .rule lists them
                    .quit              leave""");
            case ".tables" -> catalog.names().forEach(n -> out.printf("%-10s %,d rows%s%n", n,
                    catalog.rowCount(n), catalog.file(n) == null ? "" : ", file-backed"));
            case ".schema" -> schema(words);
            case ".engine" -> engine(words);
            case ".batch" -> batch(words);
            case ".threads" -> threads(words);
            case ".timer" -> {
                if (words.length == 2 && (words[1].equals("on") || words[1].equals("off"))) {
                    timer = words[1].equals("on");
                } else {
                    out.println("Error: usage: .timer on|off");
                }
            }
            case ".load" -> load(words);
            case ".rule" -> rule(words);
            default -> out.println("Error: unknown command " + words[0] + "; try .help");
        }
        return true;
    }

    private ExecConfig config(EngineKind engine) {
        ExecConfig config = ExecConfig.of(engine).batchSize(batchSize).withRulesOff(rulesOff);
        return engine == EngineKind.VECTOR ? config.threads(threads) : config;
    }

    private void rule(String[] words) {
        if (words.length == 3 && Optimizer.names().contains(words[1]) && words[2].matches("on|off")) {
            if (words[2].equals("on")) {
                rulesOff.remove(words[1]);
            } else {
                rulesOff.add(words[1]);
            }
        } else if (words.length != 1) {
            out.println("Error: usage: .rule <name> on|off, a name from " + Optimizer.names());
            return;
        }
        Optimizer.names().forEach(n -> out.println(n + (rulesOff.contains(n) ? " off" : " on")));
    }

    private void schema(String[] words) {
        Schema schema = words.length == 2 ? catalog.schema(words[1]) : null;
        if (schema == null) {
            out.println("Error: usage: .schema <table>, one of " + catalog.names());
            return;
        }
        for (Field field : schema.fields()) {
            out.printf("  %-18s %s%n", field.name(), field.type());
        }
    }

    private void engine(String[] words) {
        String choice = words.length == 2 ? words[1].toLowerCase(Locale.ROOT) : "";
        switch (choice) {
            case "row", "rowboxed" -> kind = EngineKind.ROW_BOXED;
            case "rowtuned" -> kind = EngineKind.ROW_TUNED;
            case "vector" -> kind = EngineKind.VECTOR;
            default -> {
                out.println("Error: usage: .engine row|rowtuned|vector (now " + name(kind) + ")");
                return;
            }
        }
        out.println("engine: " + name(kind));
    }

    private void batch(String[] words) {
        try {
            int size = Integer.parseInt(words[1]);
            ExecConfig.of(kind).batchSize(size);
            batchSize = size;
        } catch (RuntimeException e) {
            out.println("Error: usage: .batch <rows>, a positive number");
        }
    }

    private void threads(String[] words) {
        try {
            int count = Integer.parseInt(words[1]);
            ExecConfig.vector().threads(count);
            threads = count;
        } catch (RuntimeException e) {
            out.println("Error: usage: .threads <n>, a positive number");
        }
    }

    private void load(String[] words) {
        if (words.length == 4 && words[1].equalsIgnoreCase("parquet")) {
            try {
                catalog.register(words[3], ParquetReader.open(Path.of(words[2])));
                out.printf("loaded %s: %,d rows from %s%n", words[3], catalog.rowCount(words[3]), words[2]);
            } catch (NoSuchFileException e) {
                out.println("Error: could not load " + words[2] + ": no such file");
            } catch (IOException | RuntimeException e) {
                out.println("Error: could not load " + words[2] + ": " + e.getMessage());
            }
            return;
        }
        if (words.length != 3 || !words[1].equalsIgnoreCase("tpch")) {
            out.println("Error: usage: .load tpch <dir> or .load parquet <file> <name>");
            return;
        }
        try {
            List<String> loaded = TpchLoader.load(Path.of(words[2]), catalog, batchSize);
            if (loaded.isEmpty()) {
                out.println("Error: no TPC-H .tbl files in " + words[2]);
            }
            loaded.forEach(n -> out.printf("loaded %s: %,d rows%n", n, catalog.rowCount(n)));
        } catch (IOException | RuntimeException e) {
            out.println("Error: could not load " + words[2] + ": " + e.getMessage());
        }
    }

    private static String name(EngineKind kind) {
        return switch (kind) {
            case ROW_BOXED -> "row";
            case ROW_TUNED -> "rowtuned";
            case VECTOR -> "vector";
        };
    }
}
