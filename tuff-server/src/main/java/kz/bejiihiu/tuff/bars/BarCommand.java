package kz.bejiihiu.tuff.bars;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.PluginManager;
import org.jspecify.annotations.Nullable;

/**
 * {@code /tuff bar <bar> [player]} and the five Purpur compatible aliases.
 *
 * <p>The aliases are not a convenience layer: {@code /rambar} is what the players coming from a Purpur
 * server already type, and a server that only answers the long form gets support questions instead of
 * users. Both forms end in this class, so the permission decision exists once.
 *
 * <p>A bar is a display preference, so the permission to toggle your own defaults to everyone. Looking at
 * somebody else's screen is a different thing and keeps the operator default.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class BarCommand {

    /**
     * Permission to toggle a bar for yourself.
     */
    public static final String PERMISSION = "tuff.command.bar";

    /**
     * Permission to toggle a bar for another player.
     */
    public static final String OTHERS_PERMISSION = "tuff.command.bar.others";

    private static final String USAGE = "Usage: /tuff bar <ram|tps|mspt|players|world> [player]";

    private BarCommand() {
    }

    /**
     * Resolves the bar an alias names.
     *
     * @param label the label the sender typed
     * @return the bar, or {@code null} when the label is not one of the aliases
     */
    public static @Nullable BarId aliasBar(final String label) {
        final String lower = label.toLowerCase(Locale.ROOT);
        for (final BarId bar : BarId.values()) {
            if (bar.commandName().equals(lower)) {
                return bar;
            }
        }
        return null;
    }

    /**
     * Tells whether a sender may reach the bar forms at all.
     *
     * @param sender the sender to ask about
     * @return {@code true} with either permission
     */
    public static boolean mayUse(final CommandSender sender) {
        return sender.hasPermission(PERMISSION) || sender.hasPermission(OTHERS_PERMISSION);
    }

    /**
     * Runs one toggle.
     *
     * @param sender the sender of the command
     * @param alias  the bar an alias fixed, or {@code null} for the {@code bar <bar>} form
     * @param args   the arguments after the verb or after the alias
     * @return {@code true} always, like every Bukkit command
     */
    public static boolean run(final CommandSender sender, final @Nullable BarId alias, final String[] args) {
        final @Nullable BarId bar;
        final String[] rest;
        if (alias != null) {
            bar = alias;
            rest = args;
        } else {
            if (args.length == 0) {
                sender.sendMessage(usage());
                return true;
            }
            bar = BarId.byKey(args[0]);
            if (bar == null) {
                sender.sendMessage(Component.text("Unknown bar '" + args[0] + "'. ", BarStyle.MUTED).append(usage()));
                return true;
            }
            rest = Arrays.copyOfRange(args, 1, args.length);
        }
        if (rest.length > 1) {
            sender.sendMessage(usage());
            return true;
        }
        final @Nullable BarService service = BarsBootstrap.service();
        if (service == null) {
            sender.sendMessage(Component.text(
                "The Tuff bar service is not running; the console explains why.", BarStyle.DANGER));
            return true;
        }
        return rest.length == 0 ? runSelf(sender, bar, service) : runOther(sender, bar, rest[0], service);
    }

    /**
     * Completes the arguments of a bar command.
     *
     * @param sender the sender asking for completions
     * @param alias  the bar an alias fixed, or {@code null} for the {@code bar <bar>} form
     * @param args   the arguments typed so far, including the empty last one
     * @return the completions this sender may run
     */
    public static List<String> complete(final CommandSender sender, final @Nullable BarId alias, final String[] args) {
        final String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        final int position = args.length;
        final int namesAt = alias == null ? 2 : 1;
        if (alias == null && position == 1) {
            if (!mayUse(sender)) {
                return List.of();
            }
            final List<String> bars = new ArrayList<>(BarId.values().length);
            for (final BarId bar : BarId.values()) {
                if (bar.key().startsWith(prefix)) {
                    bars.add(bar.key());
                }
            }
            return List.copyOf(bars);
        }
        if (position == namesAt) {
            return names(sender, prefix);
        }
        return List.of();
    }

    /**
     * Registers the two permissions if the server does not know them yet.
     *
     * @param permissions the plugin manager that owns permissions
     */
    public static void registerPermissions(final PluginManager permissions) {
        if (permissions.getPermission(PERMISSION) == null) {
            permissions.addPermission(new Permission(
                PERMISSION,
                "Allows toggling your own Tuff info bar.",
                PermissionDefault.TRUE
            ));
        }
        if (permissions.getPermission(OTHERS_PERMISSION) == null) {
            permissions.addPermission(new Permission(
                OTHERS_PERMISSION,
                "Allows toggling a Tuff info bar for another player.",
                PermissionDefault.OP
            ));
        }
    }

    private static boolean runSelf(
        final CommandSender sender,
        final BarId bar,
        final BarService service
    ) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text(
                "The console has no screen to put a bar on; name a player instead.", BarStyle.MUTED));
            return true;
        }
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage(Component.text("You do not have permission to toggle your own bar ("
                + PERMISSION + ").", BarStyle.DANGER));
            return true;
        }
        final boolean enabled = service.toggle(player, bar);
        sender.sendMessage(feedback(bar, enabled, null));
        return true;
    }

    private static boolean runOther(
        final CommandSender sender,
        final BarId bar,
        final String name,
        final BarService service
    ) {
        if (!sender.hasPermission(OTHERS_PERMISSION)) {
            sender.sendMessage(Component.text("You do not have permission to toggle a bar for another player ("
                + OTHERS_PERMISSION + ").", BarStyle.DANGER));
            return true;
        }
        final @Nullable Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            sender.sendMessage(Component.text("No player named '" + name + "' is online.", BarStyle.DANGER));
            return true;
        }
        final boolean enabled = service.toggle(target, bar);
        sender.sendMessage(feedback(bar, enabled, target.getName()));
        return true;
    }

    private static Component feedback(final BarId bar, final boolean enabled, final @Nullable String target) {
        final Component state = enabled
            ? Component.text(" on", BarStyle.OK)
            : Component.text(" off", BarStyle.DANGER);
        final Component where = target == null
            ? Component.empty()
            : Component.text(" for " + target, BarStyle.MUTED);
        return Component.text(BarStyle.MARK + " ", BarStyle.BRAND)
            .append(Component.text(bar.label() + " bar", BarStyle.BRAND))
            .append(state)
            .append(where)
            .append(Component.text(".", BarStyle.MUTED));
    }

    private static List<String> names(final CommandSender sender, final String prefix) {
        if (!sender.hasPermission(OTHERS_PERMISSION)) {
            return List.of();
        }
        final List<String> names = new ArrayList<>();
        for (final Player online : Bukkit.getOnlinePlayers()) {
            final String name = online.getName();
            if (name.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                names.add(name);
            }
        }
        return List.copyOf(names);
    }

    private static Component usage() {
        return Component.text(USAGE, BarStyle.MUTED);
    }
}
