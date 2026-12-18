package columnar.storage.parquet;

import java.util.Arrays;

/** Parquet's hybrid of RLE runs and bit-packed groups of eight. */
public final class RleBitPackedDecoder {

    private final byte[] buf;
    private final int end;
    private final int bitWidth;
    private final int byteWidth;
    private int pos;
    private int rleLeft;
    private int rleValue;
    private int packedLeft;
    private final int[] group = new int[8];
    private int groupPos = 8;

    public RleBitPackedDecoder(byte[] buf, int offset, int length, int bitWidth) throws ParquetException {
        if (bitWidth < 0 || bitWidth > 32) {
            throw new ParquetException("bit width " + bitWidth + " is outside 0 to 32");
        }
        this.buf = buf;
        this.pos = offset;
        this.end = offset + length;
        this.bitWidth = bitWidth;
        this.byteWidth = (bitWidth + 7) / 8;
    }

    public int next() throws ParquetException {
        while (rleLeft == 0 && packedLeft == 0) {
            readHeader();
        }
        if (rleLeft > 0) {
            rleLeft--;
            return rleValue;
        }
        if (groupPos == 8) {
            unpack();
        }
        packedLeft--;
        return group[groupPos++];
    }

    /** Fills out[from..from+n), copying whole runs where it can. */
    public void read(int[] out, int from, int n) throws ParquetException {
        int i = from;
        int stop = from + n;
        while (i < stop) {
            if (rleLeft > 0) {
                int k = Math.min(rleLeft, stop - i);
                Arrays.fill(out, i, i + k, rleValue);
                rleLeft -= k;
                i += k;
            } else {
                out[i++] = next();
            }
        }
    }

    private void readHeader() throws ParquetException {
        long header = 0;
        for (int shift = 0; ; shift += 7) {
            if (shift > 28) {
                throw new ParquetException("run header varint is too long at byte " + pos);
            }
            int b = readByte();
            header |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
        }
        long count = header >>> 1;
        if ((header & 1) == 0) {
            rleLeft = (int) count;
            int v = 0;
            for (int i = 0; i < byteWidth; i++) {
                v |= readByte() << (8 * i);
            }
            rleValue = v;
        } else {
            if (count * bitWidth > end - pos) {
                throw new ParquetException(count + " bit-packed groups run past the page at byte " + pos);
            }
            packedLeft = (int) count * 8;
            groupPos = 8;
        }
    }

    /** Eight values, least significant bit first. */
    private void unpack() {
        long acc = 0;
        int bits = 0;
        long mask = bitWidth == 32 ? 0xffffffffL : (1L << bitWidth) - 1;
        for (int i = 0; i < 8; i++) {
            while (bits < bitWidth) {
                acc |= (buf[pos++] & 0xffL) << bits;
                bits += 8;
            }
            group[i] = (int) (acc & mask);
            acc >>>= bitWidth;
            bits -= bitWidth;
        }
        groupPos = 0;
    }

    private int readByte() throws ParquetException {
        if (pos >= end) {
            throw new ParquetException("RLE/bit-packed data ends early at byte " + pos);
        }
        return buf[pos++] & 0xff;
    }
}
