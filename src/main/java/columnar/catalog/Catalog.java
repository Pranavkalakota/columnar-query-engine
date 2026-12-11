package columnar.catalog;

import columnar.storage.InMemoryTable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Named tables; names match case-insensitively. */
public final class Catalog {

    private final Map<String, InMemoryTable> tables = new LinkedHashMap<>();
    private final Map<String, String> names = new LinkedHashMap<>();

    /** Adds or replaces a table. */
    public Catalog register(String name, InMemoryTable table) {
        String key = name.toLowerCase(Locale.ROOT);
        tables.put(key, table);
        names.put(key, name);
        return this;
    }

    /** The table, or null when there is none by that name. */
    public InMemoryTable table(String name) {
        return tables.get(name.toLowerCase(Locale.ROOT));
    }

    public List<String> names() {
        return List.copyOf(names.values());
    }
}
