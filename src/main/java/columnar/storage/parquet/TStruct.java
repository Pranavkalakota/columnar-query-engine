package columnar.storage.parquet;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** A decoded Thrift struct: field id to value. */
public record TStruct(Map<Integer, Object> fields) {

    public boolean has(int id) {
        return fields.containsKey(id);
    }

    public int i32(int id) throws ParquetException {
        return ((Number) required(id)).intValue();
    }

    public long i64(int id) throws ParquetException {
        return ((Number) required(id)).longValue();
    }

    public byte[] bytes(int id) {
        return (byte[]) fields.get(id);
    }

    public String string(int id) {
        byte[] b = bytes(id);
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    public boolean bool(int id, boolean otherwise) {
        Object v = fields.get(id);
        return v == null ? otherwise : (Boolean) v;
    }

    public TStruct struct(int id) {
        return (TStruct) fields.get(id);
    }

    @SuppressWarnings("unchecked")
    public <T> List<T> list(int id) {
        Object v = fields.get(id);
        return v == null ? List.of() : (List<T>) v;
    }

    private Object required(int id) throws ParquetException {
        Object v = fields.get(id);
        if (v == null) {
            throw new ParquetException("required thrift field " + id + " is missing");
        }
        return v;
    }
}
