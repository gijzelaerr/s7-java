package io.github.gijzelaerr.s7;

/** Block counts by type, as {@code list_blocks} returns them. */
public record BlocksList(int obCount, int fbCount, int fcCount, int sfbCount, int sfcCount, int dbCount, int sdbCount) {
    @Override
    public String toString() {
        return String.format("<block list count OB: %d FB: %d FC: %d SFB: %d SFC: 0x%x DB: %d SDB: %d>",
                obCount, fbCount, fcCount, sfbCount, sfcCount, dbCount, sdbCount);
    }
}
