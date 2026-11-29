/**
 * bStats reporting for Tuff.
 *
 * <p>Reporting is a network consent, not a feature switch: {@code bstats.plugin-id} in
 * {@code config/tuff.yml} names the bStats service this build reports to, and {@code 0} means the
 * server never creates a thread, never opens a connection and never reads anything from bStats.
 * When an id is set, one anonymous submission goes out every thirty minutes, on a daemon thread,
 * with bounded timeouts, and every failure is swallowed after one log line.
 */
package kz.bejiihiu.tuff.bstats;
