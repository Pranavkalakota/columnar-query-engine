package columnar.bench;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.tpch.TpchLoader;
import java.io.IOException;
import java.nio.file.Path;
import java.text.ParseException;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;

/** E9: records one query with JFR, after loading and warmup. */
public final class ProfileTarget {

    private ProfileTarget() {
    }

    /** Arguments: directory, engine, query, seconds, output file. */
    public static void main(String[] args) throws IOException, ParseException {
        Path data = Path.of(args[0]);
        ExecConfig config = ExecConfig.of(EngineKind.valueOf(args[1]));
        String query = args[2];
        long seconds = Long.parseLong(args[3]);
        Catalog catalog = new Catalog();
        TpchLoader.load(data, catalog, 1024);
        Plan plan = Binder.bind(EngineBenchmark.queries().get(query), catalog).plan();
        Engine engine = new Engine();
        for (int i = 0; i < 5; i++) {
            engine.execute(plan, config);
        }
        System.gc();
        int runs = 0;
        try (Recording recording = new Recording(Configuration.getConfiguration("profile"))) {
            recording.start();
            long end = System.nanoTime() + seconds * 1_000_000_000L;
            while (System.nanoTime() < end) {
                engine.execute(plan, config);
                runs++;
            }
            recording.stop();
            recording.dump(Path.of(args[4]));
        }
        System.out.printf("%s on %s: %d runs recorded in %d s%n", query, config.engine(), runs, seconds);
    }
}
