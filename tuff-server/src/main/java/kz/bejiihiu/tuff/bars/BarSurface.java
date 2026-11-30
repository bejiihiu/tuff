package kz.bejiihiu.tuff.bars;

/**
 * Where a bar is drawn.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public enum BarSurface {

    /** A per player Adventure bossbar: a title, a fill and a colour. */
    BOSSBAR("bossbar"),

    /** A single actionbar line, retransmitted every interval. */
    ACTIONBAR("actionbar");

    private final String key;

    BarSurface(final String key) {
        this.key = key;
    }

    /**
     * Returns the name used in the store and in reports.
     *
     * @return the lower case name of this surface
     */
    public String key() {
        return this.key;
    }
}
