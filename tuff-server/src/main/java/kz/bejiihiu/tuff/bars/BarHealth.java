package kz.bejiihiu.tuff.bars;

/**
 * How healthy a sampled value is. The style maps it to colours, nothing else reads it.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public enum BarHealth {

    /** Comfortably inside the good band. */
    GOOD,

    /** Past the good band, still inside the middle one. */
    MEDIUM,

    /** Past the middle band. */
    LOW,

    /** No usable reading: either nothing sampled yet or the metric has no answer here. */
    UNKNOWN
}
