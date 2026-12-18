package columnar.catalog;

import columnar.storage.InMemoryTable;
import columnar.storage.RowGroupFile;
import columnar.types.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Named tables, in memory or file-backed; names match case-insensitively. */
public final class Catalog {

    private final Map<String, Object> tables = new LinkedHashMap<>();
    private final Map<String, String> names = new LinkedHashMap<>();

    /** Adds or replaces a table. */
    public Catalog register(String name, InMemoryTable table) {
        return put(name, table);
    }

    /** Adds a file-backed table; the catalog closes it when replaced. */
    public Catalog register(String name, RowGroupFile file) {
        return put(name, file);
    }

    private Catalog put(String name, Object table) {
        String key = name.toLowerCase(Locale.ROOT);
        if (tables.put(key, table) instanceof RowGroupFile old && old != table) {
            try {
                old.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        names.put(key, name);
        return this;
    }

    /** The in-memory table, or null when there is none by that name. */
    public InMemoryTable table(String name) {
        return tables.get(name.toLowerCase(Locale.ROOT)) instanceof InMemoryTable t ? t : null;
    }

    /** The file-backed table, or null when there is none by that name. */
    public RowGroupFile file(String name) {
        return tables.get(name.toLowerCase(Locale.ROOT)) instanceof RowGroupFile f ? f : null;
    }

    /** Either kind's schema, or null. */
    public Schema schema(String name) {
        Object t = tables.get(name.toLowerCase(Locale.ROOT));
        return t instanceof InMemoryTable m ? m.schema() : t instanceof RowGroupFile f ? f.schema() : null;
    }

    /** Either kind's row count; -1 when there is no such table. */
    public long rowCount(String name) {
        Object t = tables.get(name.toLowerCase(Locale.ROOT));
        if (t instanceof RowGroupFile f) {
            long rows = 0;
            for (int g = 0; g < f.rowGroupCount(); g++) {
                rows += f.rowCount(g);
            }
            return rows;
        }
        return t instanceof InMemoryTable m ? m.rowCount() : -1;
    }

    /** The name a table or file was registered under, or null. */
    public String nameOf(Object table) {
        for (Map.Entry<String, Object> e : tables.entrySet()) {
            if (e.getValue() == table) {
                return names.get(e.getKey());
            }
        }
        return null;
    }

    public List<String> names() {
        return List.copyOf(names.values());
    }
}
