package columnar.tpch;

import columnar.catalog.Catalog;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.types.Schema;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Loads whichever TPC-H .tbl files a directory holds. */
public final class TpchLoader {

    private static final Map<String, Schema> TABLES = new LinkedHashMap<>();

    static {
        TABLES.put("customer", TpchSchemas.CUSTOMER);
        TABLES.put("orders", TpchSchemas.ORDERS);
        TABLES.put("lineitem", TpchSchemas.LINEITEM);
        TABLES.put("part", TpchSchemas.PART);
    }

    private TpchLoader() {
    }

    /** Registers each table found; returns their names. */
    public static List<String> load(Path dir, Catalog catalog, int batchSize) throws IOException {
        List<String> loaded = new ArrayList<>();
        for (Map.Entry<String, Schema> entry : TABLES.entrySet()) {
            Path file = dir.resolve(entry.getKey() + ".tbl");
            if (Files.isRegularFile(file)) {
                catalog.register(entry.getKey(), InMemoryTable.load(file, entry.getValue(), DelimitedOptions.tbl(),
                        batchSize));
                loaded.add(entry.getKey());
            }
        }
        return loaded;
    }
}
