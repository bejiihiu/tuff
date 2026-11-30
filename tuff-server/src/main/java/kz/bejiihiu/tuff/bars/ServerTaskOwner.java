package kz.bejiihiu.tuff.bars;

import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager;
import java.io.File;
import java.io.InputStream;
import java.util.List;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginLoader;
import org.jspecify.annotations.Nullable;

/**
 * The task owner the Folia schedulers insist on, for a server that is not a plugin.
 *
 * <p>{@code EntityScheduler}, {@code GlobalRegionScheduler} and {@code AsyncScheduler} all take a
 * {@link Plugin}, and the only things they ask of it are whether it is still enabled and where to send a
 * task's stack trace. A server has no plugin instance to offer, and pretending to load one through the
 * plugin manager would register a fake plugin in every {@code /plugins} listing and every reload.
 *
 * <p>So this is the smallest object that answers those questions honestly: always enabled, logged under
 * the Tuff name, described as the server. Everything that only a jar backed plugin can answer throws,
 * because nothing in this subsystem asks it.
 */
public final class ServerTaskOwner implements Plugin {

    private static final String NAME = "Tuff";

    private final PluginDescriptionFile description = new PluginDescriptionFile(
        NAME,
        "server",
        ServerTaskOwner.class.getName()
    );

    private final Logger logger = Logger.getLogger(NAME);

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public Logger getLogger() {
        return this.logger;
    }

    @Override
    public Server getServer() {
        return Bukkit.getServer();
    }

    @Override
    public File getDataFolder() {
        return new File("config");
    }

    @Override
    public PluginDescriptionFile getDescription() {
        return this.description;
    }

    @Override
    public PluginMeta getPluginMeta() {
        return this.description;
    }

    @Override
    public String namespace() {
        return "tuff";
    }

    @Override
    public @Nullable InputStream getResource(final String filename) {
        return null;
    }

    @Override
    public @Nullable ChunkGenerator getDefaultWorldGenerator(final String worldName, final @Nullable String id) {
        return null;
    }

    @Override
    public @Nullable BiomeProvider getDefaultBiomeProvider(final String worldName, final @Nullable String id) {
        return null;
    }

    @Override
    public boolean isNaggable() {
        return false;
    }

    @Override
    public void setNaggable(final boolean canNag) {
        // nothing to nag about: the server is not a plugin
    }

    @Override
    public void onLoad() {
        // the owner is always loaded
    }

    @Override
    public void onEnable() {
        // the owner is always enabled
    }

    @Override
    public void onDisable() {
        // the owner is the server; it does not get disabled
    }

    @Override
    public boolean onCommand(
        final CommandSender sender,
        final Command command,
        final String label,
        final String[] args
    ) {
        return false;
    }

    @Override
    public List<String> onTabComplete(
        final CommandSender sender,
        final Command command,
        final String alias,
        final String[] args
    ) {
        return List.of();
    }

    @Override
    public FileConfiguration getConfig() {
        throw new UnsupportedOperationException("the server task owner has no config.yml");
    }

    @Override
    public void saveConfig() {
        throw new UnsupportedOperationException("the server task owner has no config.yml");
    }

    @Override
    public void saveDefaultConfig() {
        throw new UnsupportedOperationException("the server task owner has no config.yml");
    }

    @Override
    public void saveResource(final String resourcePath, final boolean replace) {
        throw new UnsupportedOperationException("the server task owner has no jar resources");
    }

    @Override
    public void reloadConfig() {
        throw new UnsupportedOperationException("the server task owner has no config.yml");
    }

    @Override
    public PluginLoader getPluginLoader() {
        throw new UnsupportedOperationException("the server task owner was not loaded by a plugin loader");
    }

    @Override
    public LifecycleEventManager<Plugin> getLifecycleManager() {
        throw new UnsupportedOperationException("the server task owner registers no lifecycle handlers");
    }
}
