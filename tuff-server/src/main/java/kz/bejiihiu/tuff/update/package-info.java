/**
 * Tuff's own update check: asks GitHub for the newest release of {@code bejiihiu/tuff} and compares it
 * with the running build.
 *
 * <p>{@link kz.bejiihiu.tuff.update.TuffUpdateCheck} is the entry point for the startup line and the
 * {@code /version} command. The network call is opt-out with {@code -Dtuff.disableVersionCheck=true};
 * a build without a build number is never ordered against a release, and a missing, forbidden or
 * broken answer means "no update information", never "you are behind".
 */
package kz.bejiihiu.tuff.update;
