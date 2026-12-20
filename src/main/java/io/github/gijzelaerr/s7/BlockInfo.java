package io.github.gijzelaerr.s7;

import java.util.Arrays;

/**
 * A block's metadata ({@code TS7BlockInfo}).
 *
 * @param codeDate the raw six-byte code date (milliseconds and days since 1984)
 * @param intfDate the raw six-byte interface date
 * @param author the eight author bytes
 * @param family the eight family bytes
 * @param header the eight name bytes
 * @param subBlkType the sub block type (byte 11 of the block-info reply; 0 where it is unknown)
 */
public record BlockInfo(int blkType, int blkNumber, int blkLang, int blkFlags, int mc7Size, int loadSize, int localData,
        int sbbLength, int checksum, int version, byte[] codeDate, byte[] intfDate, byte[] author, byte[] family,
        byte[] header, int subBlkType) {

    public BlockInfo {
        codeDate = codeDate.clone();
        intfDate = intfDate.clone();
        author = author.clone();
        family = family.clone();
        header = header.clone();
    }

    @Override
    public byte[] codeDate() {
        return codeDate.clone();
    }

    @Override
    public byte[] intfDate() {
        return intfDate.clone();
    }

    @Override
    public byte[] author() {
        return author.clone();
    }

    @Override
    public byte[] family() {
        return family.clone();
    }

    @Override
    public byte[] header() {
        return header.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof BlockInfo o && blkType == o.blkType && blkNumber == o.blkNumber && blkLang == o.blkLang
                && blkFlags == o.blkFlags && mc7Size == o.mc7Size && loadSize == o.loadSize && localData == o.localData
                && sbbLength == o.sbbLength && checksum == o.checksum && version == o.version
                && Arrays.equals(codeDate, o.codeDate) && Arrays.equals(intfDate, o.intfDate)
                && Arrays.equals(author, o.author) && Arrays.equals(family, o.family) && Arrays.equals(header, o.header) && subBlkType == o.subBlkType;
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(new int[] {blkType, blkNumber, blkLang, blkFlags, mc7Size, loadSize, localData, sbbLength,
            checksum, version, Arrays.hashCode(codeDate), Arrays.hashCode(intfDate), Arrays.hashCode(author),
            Arrays.hashCode(family), Arrays.hashCode(header), subBlkType});
    }

    @Override
    public String toString() {
        return "BlockInfo[type=" + blkType + ", number=" + blkNumber + ", lang=" + blkLang + ", flags=" + blkFlags
                + ", mc7Size=" + mc7Size + ", loadSize=" + loadSize + ", localData=" + localData + ", sbbLength="
                + sbbLength + ", checksum=" + checksum + ", version=" + version + ", codeDate=" + Hex.encode(codeDate)
                + ", intfDate=" + Hex.encode(intfDate) + ", author=" + Hex.latin1(author) + ", family="
                + Hex.latin1(family) + ", header=" + Hex.latin1(header) + ", subBlkType=" + subBlkType + "]";
    }
}
