package columnar.storage.colfile;

/** How a chunk's values are laid out. */
public enum Encoding {
    PLAIN,
    DICTIONARY,
    RLE
}
