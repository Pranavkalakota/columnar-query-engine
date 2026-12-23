package columnar.types;

/** One column's name, type, NULL-ability and DECIMAL scale. */
public record Field(String name, DataType type, boolean nullable, int scale) {

    public Field(String name, DataType type, boolean nullable) {
        this(name, type, nullable, 0);
    }

    public Field {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("a field needs a name");
        }
        if (type == null) {
            throw new IllegalArgumentException("field " + name + " needs a type");
        }
        if (scale != 0 && type != DataType.DECIMAL || scale < 0 || scale > Decimals.MAX_SCALE) {
            throw new IllegalArgumentException("field " + name + " cannot have scale " + scale);
        }
    }

    /** A nullable DECIMAL with this many digits after the point. */
    public static Field decimal(String name, int scale) {
        return new Field(name, DataType.DECIMAL, true, scale);
    }

    /** The same field, admitting NULL. */
    public Field asNullable() {
        return new Field(name, type, true, scale);
    }

    /** The same field under another name. */
    public Field renamed(String newName) {
        return new Field(newName, type, nullable, scale);
    }

    /** A nullable field, the usual default. */
    public static Field of(String name, DataType type) {
        return new Field(name, type, true);
    }

    /** A field known to hold no NULLs. */
    public static Field required(String name, DataType type) {
        return new Field(name, type, false);
    }

    @Override
    public String toString() {
        return name + " " + typeName() + (nullable ? "" : " NOT NULL");
    }

    /** The type as SQL writes it. */
    public String typeName() {
        return type == DataType.DECIMAL ? "DECIMAL(18," + scale + ")" : type.toString();
    }
}
