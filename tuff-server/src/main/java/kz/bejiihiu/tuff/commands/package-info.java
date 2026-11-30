/**
 * The shared palette and layout of every {@code /tuff} surface.
 *
 * <p>{@link kz.bejiihiu.tuff.commands.TuffStyle} is the only place colours live: the blue family and
 * the measurement gradient are copied from Folia's {@code /tps}, and the ok, warn and bad colours are
 * the ones Paper's {@code /tps} uses. Reports stay plain text; the command paints them at one boundary,
 * so the console and the smoke log keep reading exactly the same words.
 */
@NullMarked
package kz.bejiihiu.tuff.commands;

import org.jspecify.annotations.NullMarked;
