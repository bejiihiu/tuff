import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runtime smoke for the built paperclip jar.
 *
 * <p>Starts one real server in a throwaway directory, waits for {@code Done (}, sends the console
 * commands from {@code tools/smoke/commands.txt} with a marker after each of them, and then asserts
 * what the log says: every command answered, the engine and the thread layer announced themselves,
 * no tuff exception or error line, the Flight Recorder wrote its file, and the shutdown was clean.
 * A command that does not answer fails with the tail of the log, never with a bare timeout.
 *
 * <p>The vanilla server jar paperclip would download (~62 MB) is reused through a cache directory that
 * outlives the throwaway server dir ({@code --cache-dir}, default {@code tuff-server/build/smoke-cache}).
 * Paperclip hashes what it finds there against the jar's own lists, so a stale file is fetched again
 * instead of trusted.
 *
 * <p>Run through Gradle ({@code ./gradlew smokePaperclip}) or directly:
 * {@code java tools/smoke/TuffSmoke.java --jar <paperclip.jar>}. Needs a JDK 25 and nothing else.
 */
public final class TuffSmoke {

    /** Prefix of the console marker sent after every command. */
    private static final String MARKER = "TUFF-SMOKE-MARK-";

    /** Lines of the server log printed when something fails. */
    private static final int TAIL_LINES = 100;

    /** How often the log file is looked at while waiting. */
    private static final long POLL_MILLIS = 200L;

    private final Options options;

    private final List<String> transcript = new ArrayList<>();

    private Path artifactsDir;

    private Path logFile;

    private Path serverDir;

    private VanillaJar vanilla;

    /** Size and mtime of a cache hit, so the run can prove it was not fetched again. */
    private String cacheStamp;

    private TuffSmoke(final Options options) {
        this.options = options;
    }

    /**
     * Entry point.
     *
     * @param args see {@link Options#USAGE}
     */
    public static void main(final String[] args) {
        final Options parsed;
        try {
            parsed = Options.parse(args);
        } catch (final IllegalArgumentException problem) {
            System.err.println("tuff smoke: " + problem.getMessage());
            System.err.println(Options.USAGE);
            System.exit(2);
            return;
        }
        System.exit(new TuffSmoke(parsed).run());
    }

    private int run() {
        try {
            return this.execute();
        } catch (final Failure problem) {
            this.say("");
            this.say("FAILED: " + problem.getMessage());
            if (this.logFile != null && Files.isRegularFile(this.logFile)) {
                this.say("");
                this.say("last " + TAIL_LINES + " lines of the server log:");
                try {
                    for (final String line : tail(this.readLog(), TAIL_LINES)) {
                        this.say("  | " + line);
                    }
                } catch (final IOException unreadable) {
                    this.say("  (could not read it: " + unreadable + ")");
                }
                this.say("");
                this.say("full server log: " + this.logFile);
            }
            this.flush();
            return 1;
        } catch (final IOException problem) {
            this.say("");
            this.say("FAILED: i/o problem: " + problem);
            this.flush();
            return 2;
        }
    }

    private int execute() throws IOException {
        final Path jar = this.options.jar.toAbsolutePath().normalize();
        if (!Files.isRegularFile(jar)) {
            throw new Failure("no jar at " + jar
                + "; build one with ./gradlew :tuff-server:createPaperclipJar");
        }
        final Script script = Script.read(this.options.commands);
        this.prepareArtifacts();

        this.say("jar:        " + jar);
        this.say("commands:   " + this.options.commands.toAbsolutePath().normalize());
        this.say("artifacts:  " + this.artifactsDir);

        this.serverDir = Files.createTempDirectory(this.options.workRoot, "tuff-smoke-");
        this.say("server dir: " + this.serverDir + (this.options.keep ? " (kept)" : " (removed at the end)"));

        final int port = freePort();
        this.say("port:       " + port);
        this.writeServerFiles(port);
        this.vanilla = this.prepareVanillaCache(jar);

        final List<String> command = List.of(
            this.options.java,
            "-Xms512M",
            "-Xmx2G",
            // paperclip resolves cache/, libraries/ and versions/ under this directory and validates
            // every file in it by sha256, so a reused jar is either right or replaced
            "-DbundlerRepoDir=" + this.options.cacheDir.toAbsolutePath().normalize(),
            "-jar", jar.toString(),
            "--nogui"
        );
        this.say("launch:     " + String.join(" ", command));
        final long launchAt = System.nanoTime();
        final ProcessBuilder builder = new ProcessBuilder(command)
            .directory(this.serverDir.toFile())
            .redirectErrorStream(true)
            .redirectOutput(this.logFile.toFile());
        final Process process = builder.start();
        this.say("pid:        " + process.pid());
        final PrintWriter console = new PrintWriter(
            new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8), false);
        try {            this.awaitStart(process);
            this.say("world up in " + (System.nanoTime() - launchAt) / 1_000_000L + " ms");
            this.settle();

            final long started = System.nanoTime();
            int seq = 0;
            for (final Command cmd : script.commands()) {
                if (cmd.terminal()) {
                    continue;
                }
                ++seq;
                final String marker = MARKER + String.format(Locale.ROOT, "%02d", seq);
                final int from = this.readLog().length();
                final long sent = System.nanoTime();
                this.say(">>> " + cmd.line());
                console.print(cmd.line() + "\n");
                console.print("say " + marker + "\n");
                console.flush();
                this.awaitMarker(marker, cmd, from);
                if (cmd.expected() != null) {
                    this.awaitPattern(cmd.expected(), from, cmd);
                }
                final long millis = (System.nanoTime() - sent) / 1_000_000L;
                this.say("    answered in " + millis + " ms");
            }

            this.dumpThreads(process);

            final Command stop = script.terminal();
            this.say(">>> " + stop.line() + "   (waiting for the exit)");
            console.print(stop.line() + "\n");
            console.flush();

            final long stopping = System.nanoTime();
            if (!awaitExit(process)) {
                kill(process);
                throw new Failure("the server did not exit within " + this.options.exitTimeoutSeconds
                    + " s after '" + stop.line() + "'");
            }
            final int exitCode = process.exitValue();
            this.say("    exited with " + exitCode + " in "
                + (System.nanoTime() - stopping) / 1_000_000L + " ms");
            this.say("");

            this.verify(script, exitCode);
            this.say("");
            this.say("PASSED: commands " + (System.nanoTime() - started) / 1_000_000L + " ms, whole run "
                + (System.nanoTime() - launchAt) / 1_000_000L + " ms");
            return 0;
        } finally {
            // a failed assertion leaves the server running otherwise: never leave a stray jvm behind
            if (process.isAlive()) {
                this.say("killing the server that was still running");
                kill(process);
            }
            console.close();
            if (this.options.keep) {
                this.say("server dir kept at " + this.serverDir);
            } else {
                deleteTree(this.serverDir);
            }
            this.flush();
        }
    }

    // ---------------------------------------------------------------- start-up

    private void awaitStart(final Process process) throws IOException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(this.options.timeoutSeconds);
        while (System.nanoTime() < deadline) {
            final String log = this.readLog();
            if (log.contains("Done (")) {
                return;
            }
            if (!process.isAlive()) {
                throw new Failure("the server exited with " + process.exitValue()
                    + " before it printed 'Done ('");
            }
            sleep(POLL_MILLIS);
        }
        throw new Failure("the server did not print 'Done (' within " + this.options.timeoutSeconds
            + " s (a cold world may need more: raise --timeout-seconds, the log below says where it stopped)");
    }

    private void awaitMarker(final String marker, final Command cmd, final int from) throws IOException {
        final Pattern pattern = Pattern.compile(Pattern.quote(marker));
        this.awaitInLog(pattern, from, this.options.commandTimeoutSeconds,
            "the command '" + cmd.line() + "' did not answer within "
                + this.options.commandTimeoutSeconds + " s");
    }

    private void awaitPattern(final String expected, final int from, final Command cmd) throws IOException {
        this.awaitInLog(Pattern.compile(expected), from, this.options.commandTimeoutSeconds,
            "the answer to '" + cmd.line() + "' never matched /" + expected + "/ within "
                + this.options.commandTimeoutSeconds + " s");
    }

    private void awaitInLog(
        final Pattern pattern,
        final int from,
        final int seconds,
        final String problem
    ) throws IOException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            final String log = this.readLog();
            if (log.length() > from && pattern.matcher(log.substring(from)).find()) {
                return;
            }
            sleep(POLL_MILLIS);
        }
        throw new Failure(problem);
    }

    private boolean awaitExit(final Process process) {
        try {
            return process.waitFor(this.options.exitTimeoutSeconds, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void settle() {
        if (this.options.settleSeconds <= 0) {
            return;
        }
        sleep(TimeUnit.SECONDS.toMillis(this.options.settleSeconds));
    }

    // ---------------------------------------------------------------- assertions

    private void verify(final Script script, final int exitCode) throws IOException {
        this.say("assertions:");
        if (exitCode != 0) {
            throw new Failure("the server exited with " + exitCode + ", expected 0");
        }
        this.say("  ok  exit code 0");

        if (this.vanilla != null && this.vanilla.cached()) {
            final String stamp = stamp(this.vanilla.file());
            if (!stamp.equals(this.cacheStamp)) {
                throw new Failure("the cache was a hit, but " + this.vanilla.name() + " changed during the run ("
                    + this.cacheStamp + " -> " + stamp + "): it was downloaded again");
            }
            this.say("  ok  the cached " + this.vanilla.name() + " was reused, not fetched again");
        }

        final String log = this.readLog();
        for (final String pattern : script.expectStart()) {
            require(log, pattern, "start-up line /" + pattern + "/ is missing");
        }
        this.say("  ok  start-up lines: " + String.join(", ", script.expectStart()));

        for (final String pattern : script.expectStop()) {
            require(log, pattern, "shutdown line /" + pattern + "/ is missing");
        }
        this.say("  ok  shutdown lines: " + String.join(", ", script.expectStop()));

        final List<String> forbidden = new ArrayList<>();
        for (final String pattern : script.forbid()) {
            final Pattern compiled = Pattern.compile(pattern);
            for (final String line : log.lines().toList()) {
                if (compiled.matcher(line).find()) {
                    forbidden.add("/" + pattern + "/ matched: " + line.strip());
                }
            }
        }
        if (!forbidden.isEmpty()) {
            throw new Failure("the log contains lines the script forbids:\n  "
                + String.join("\n  ", forbidden));
        }
        this.say("  ok  no forbidden line (" + script.forbid().size() + " patterns)");

        for (final String pattern : script.expectFiles()) {
            final PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
            final List<Path> found = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(this.serverDir, 2)) {
                for (final Path path : walk.toList()) {
                    if (!Files.isRegularFile(path)) {
                        continue;
                    }
                    final String relative = this.serverDir.relativize(path).toString().replace('\\', '/');
                    if (matcher.matches(Path.of(relative)) && Files.size(path) > 0L) {
                        found.add(path);
                    }
                }
            }
            if (found.isEmpty()) {
                throw new Failure("no non-empty file matches '" + pattern + "' under " + this.serverDir);
            }
            this.say("  ok  wrote " + this.serverDir.relativize(found.get(0)) + " ("
                + Files.size(found.get(0)) + " B)");
        }
    }

    private static void require(final String log, final String pattern, final String problem) {
        if (!Pattern.compile(pattern).matcher(log).find()) {
            throw new Failure(problem);
        }
    }

    private void dumpThreads(final Process process) throws IOException {
        final Path jcmd = Path.of(this.options.java)
            .resolveSibling(isWindows() ? "jcmd.exe" : "jcmd");
        if (!Files.isExecutable(jcmd)) {
            this.say("thread dump: skipped, no jcmd next to " + this.options.java);
            return;
        }
        final Path out = this.artifactsDir.resolve("threads.txt");
        final Process dump = new ProcessBuilder(
            jcmd.toString(), Long.toString(process.pid()), "Thread.print")
            .redirectErrorStream(true)
            .redirectOutput(out.toFile())
            .start();
        try {
            if (!dump.waitFor(30, TimeUnit.SECONDS)) {
                kill(dump);
                this.say("thread dump: jcmd did not finish in 30 s, skipped");
                return;
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        }
        long tuffThreads = 0L;
        for (final String line : Files.readAllLines(out, StandardCharsets.UTF_8)) {
            if (line.startsWith("\"Tuff ")) {
                ++tuffThreads;
            }
        }
        this.say("thread dump: " + tuffThreads + " live tuff thread(s), see " + out);
        if (tuffThreads < 1L) {
            throw new Failure("no live tuff thread in the dump at " + out
                + "; the engine or the thread layer is not running");
        }
    }

    // ---------------------------------------------------------------- files

    private void prepareArtifacts() throws IOException {
        this.artifactsDir = this.options.artifactsDir.toAbsolutePath().normalize();
        deleteTree(this.artifactsDir);
        Files.createDirectories(this.artifactsDir);
        this.logFile = this.artifactsDir.resolve("server.log");
        Files.createFile(this.logFile);
    }

    private void writeServerFiles(final int port) throws IOException {
        Files.createDirectories(this.serverDir.resolve("config"));
        Files.writeString(this.serverDir.resolve("eula.txt"), "eula=true\n", StandardCharsets.UTF_8);
        write(this.serverDir.resolve("server.properties"), SERVER_PROPERTIES.replace("{port}", Integer.toString(port)));
        write(this.serverDir.resolve("config").resolve("tuff.yml"), TUFF_YML);
        write(this.serverDir.resolve("config").resolve("paper-global.yml"), PAPER_GLOBAL_YML);
        // the generated inputs travel with the log: a red run has to be explainable without the
        // throwaway directory
        final Path generated = this.artifactsDir.resolve("generated");
        Files.createDirectories(generated.resolve("config"));
        Files.copy(this.serverDir.resolve("server.properties"), generated.resolve("server.properties"),
            StandardCopyOption.REPLACE_EXISTING);
        Files.copy(this.serverDir.resolve("config").resolve("tuff.yml"), generated.resolve("config/tuff.yml"),
            StandardCopyOption.REPLACE_EXISTING);
        Files.copy(this.serverDir.resolve("config").resolve("paper-global.yml"),
            generated.resolve("config/paper-global.yml"), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void write(final Path file, final String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    /**
     * Resolves the paperclip cache, reuses the vanilla jar in it and seeds it when a seed is given.
     *
     * <p>Paperclip takes its base directory from the {@code bundlerRepoDir} system property and keeps
     * what it fetches under {@code <base>/cache} (the vanilla server jar named by
     * {@code META-INF/download-context}) and {@code <base>/libraries} plus {@code <base>/versions}
     * (the unpacked and patched server). A directory that outlives the throwaway server dir is what
     * makes the second run warm; every file it finds there is hashed against the jar's own lists
     * first, so a stale or wrong file is thrown away and fetched again instead of used.
     *
     * @param jar the paperclip jar, source of the download context
     * @return what the run will ask paperclip for
     * @throws IOException when the context or the cache is not readable
     */
    private VanillaJar prepareVanillaCache(final Path jar) throws IOException {
        final DownloadContext context = downloadContext(jar);
        final Path root = this.options.cacheDir.toAbsolutePath().normalize();
        final Path target = root.resolve("cache").resolve(context.name());
        Files.createDirectories(root);
        final boolean cached = Files.isRegularFile(target) && sha256(target).equalsIgnoreCase(context.sha256());
        this.say("cache:      " + root + (cached ? " (hit)" : " (miss)"));
        if (cached) {
            this.cacheStamp = stamp(target);
            this.say("            " + context.name() + " is already in the cache, nothing to download");
            if (this.options.seedCache != null) {
                this.say("            --seed-cache not needed, the cached jar passed the sha256 check");
            }
        } else {
            this.seedVanillaJar(context, target);
        }
        return new VanillaJar(context.name(), target, cached);
    }

    /**
     * Copies a local vanilla server jar into the cache so the run needs no network.
     *
     * <p>The copy is only accepted when its sha256 is the one named in the jar's download context,
     * so a wrong or stale jar cannot be slipped in.
     *
     * @param context what the jar asks for
     * @param target  where paperclip looks for it
     * @throws IOException when the seed cannot be read or copied
     */
    private void seedVanillaJar(final DownloadContext context, final Path target) throws IOException {
        if (this.options.seedCache == null) {
            this.say("            paperclip will download it on the first start (or pass --seed-cache)");
            return;
        }
        final Path seed = this.options.seedCache.toAbsolutePath().normalize();
        final Path source = Files.isDirectory(seed) ? seed.resolve(context.name()) : seed;
        if (!Files.isRegularFile(source)) {
            throw new Failure("no vanilla jar to seed at " + source);
        }
        final String actual = sha256(source);
        if (!actual.equalsIgnoreCase(context.sha256())) {
            throw new Failure("the seed jar " + source + " has sha256 " + actual
                + ", the jar wants " + context.sha256());
        }
        Files.createDirectories(target.getParent());
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        this.say("seeded:     " + context.name() + " from " + source);
    }

    /**
     * Reads {@code META-INF/download-context}: the sha256, the url and the file name of the vanilla
     * server jar this paperclip build wants.
     *
     * @param jar the paperclip jar
     * @return the parsed context
     * @throws IOException when the jar cannot be opened
     */
    private static DownloadContext downloadContext(final Path jar) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            final ZipEntry entry = zip.getEntry("META-INF/download-context");
            if (entry == null) {
                throw new Failure("the jar has no META-INF/download-context, so there is no vanilla jar to cache");
            }
            final String context = new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
            for (final String line : context.lines().toList()) {
                final String[] fields = line.strip().split("\\t");
                if (fields.length >= 3) {
                    return new DownloadContext(fields[0], fields[2]);
                }
            }
        }
        throw new Failure("cannot read the download context of " + jar);
    }

    private String readLog() throws IOException {
        return new String(Files.readAllBytes(this.logFile), StandardCharsets.UTF_8);
    }

    private void say(final String line) {
        System.out.println("[smoke] " + line);
        this.transcript.add("[smoke] " + line);
    }

    private void flush() {
        try {
            Files.write(this.artifactsDir.resolve("run.txt"), this.transcript, StandardCharsets.UTF_8);
        } catch (final IOException problem) {
            System.err.println("[smoke] could not write run.txt: " + problem);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static void sleep(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static int freePort() {
        for (int attempt = 0; attempt < 20; ++attempt) {
            final int candidate = 20_000 + ThreadLocalRandom.current().nextInt(30_000);
            try (ServerSocket socket = new ServerSocket()) {
                socket.bind(new InetSocketAddress("127.0.0.1", candidate));
                return candidate;
            } catch (final IOException taken) {
                // somebody already listens there, pick another one
            }
        }
        throw new IllegalStateException("no free port in 20000-50000");
    }

    private static String sha256(final Path file) throws IOException {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file)));
        } catch (final java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Size and mtime of a file: a cache hit keeps both, a re-download rewrites them. */
    private static String stamp(final Path file) throws IOException {
        return Files.getLastModifiedTime(file).toMillis() + ":" + Files.size(file);
    }

    private static List<String> tail(final String log, final int lines) {
        final List<String> all = log.lines().toList();
        return all.subList(Math.max(0, all.size() - lines), all.size());
    }

    private static void kill(final Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private static void deleteTree(final Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (final Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(path);
                } catch (final IOException ignored) {
                    // a windows file lock (the jar still mapped) is not worth failing the run for
                }
            }
        }
    }

    // ---------------------------------------------------------------- inputs

    /** Minimal server.properties: flat world, no players, no network consent, no spawn protection. */
    private static final String SERVER_PROPERTIES = """
        #Minecraft server properties
        accepts-transfers=false
        allow-flight=false
        difficulty=peaceful
        enable-code-of-conduct=false
        enable-jmx-monitoring=false
        enable-query=false
        enable-rcon=false
        enable-status=false
        enforce-secure-profile=false
        enforce-whitelist=false
        entity-broadcast-range-percentage=100
        force-gamemode=false
        function-permission-level=2
        gamemode=survival
        generate-structures=false
        generator-settings={}
        hardcore=false
        hide-online-players=true
        initial-enabled-packs=vanilla
        level-name=world
        level-seed=smoke
        level-type=flat
        log-ips=false
        max-players=2
        max-tick-time=60000
        motd=tuff-smoke
        network-compression-threshold=256
        online-mode=false
        op-permission-level=4
        pause-when-empty-seconds=-1
        player-idle-timeout=0
        prevent-proxy-connections=false
        query.port=25565
        rate-limit=0
        rcon.password=
        rcon.port=25575
        require-resource-pack=false
        server-ip=127.0.0.1
        server-port={port}
        simulation-distance=4
        spawn-protection=0
        sync-chunk-writes=false
        use-native-transport=true
        view-distance=4
        white-list=false
        """;

    /**
     * The tuff limits this run uses. No feature switches exist any more, so this file only sizes the
     * pools: a small worker pool keeps the run cheap and the Flight Recorder is on because the script
     * asks for a dump.
     */
    private static final String TUFF_YML = """
        # Written by tools/smoke for one run. Limits only: the file carries no feature switches.
        thread-management:
          resources:
            reserve-cores: 1

        async-compute:
          workers:
            # a fixed small pool: the run has to be cheap and behave the same on a 2 core runner
            threads: 2
            min-threads: 2
          metrics:
            # the command script asks for a jfr dump, an empty recording would prove nothing
            jfr: true

        bstats:
          # nothing leaves the machine: no id, no request, no thread
          plugin-id: 0
        """;

    /**
     * Minimal global config: everything the smoke does not name keeps its default.
     *
     * <p>{@code _version} is the schema version of the paper build this file belongs to
     * ({@code GlobalConfiguration.CURRENT_VERSION}). It has to be bumped together with an upstream
     * schema bump, otherwise paper runs its migrations over a file that does not have the keys they
     * expect.
     */
    private static final String PAPER_GLOBAL_YML = """
        # Minimal global configuration for the runtime smoke. Everything not named here keeps its
        # default; the file exists so the run does not depend on the scheduler auto-tuning itself.
        _version: 31
        threaded-regions:
          # one tick thread: the smoke proves the wiring, not the throughput
          threads: 1
          scheduler: EDF
        """;

    /**
     * What the paperclip jar asks for in {@code META-INF/download-context}.
     *
     * @param sha256   hash the file has to have
     * @param name     file name paperclip resolves under {@code <base>/cache}
     */
    private record DownloadContext(String sha256, String name) {
    }

    /**
     * The vanilla server jar of this run, as found in or copied into the cache.
     *
     * @param name   file name paperclip looks for
     * @param file   the cached file
     * @param cached whether it was already there and passed the sha256 check
     */
    private record VanillaJar(String name, Path file, boolean cached) {
    }

    /** One console command from the script, with the marker protocol already resolved. */
    private record Command(String line, String expected, boolean terminal) {
    }

    /** Everything {@code commands.txt} says. */
    private record Script(
        List<String> expectStart,
        List<String> expectStop,
        List<String> forbid,
        List<String> expectFiles,
        List<Command> commands
    ) {

        static Script read(final Path file) throws IOException {
            if (!Files.isRegularFile(file)) {
                throw new Failure("no command script at " + file);
            }
            final List<String> expectStart = new ArrayList<>();
            final List<String> expectStop = new ArrayList<>();
            final List<String> forbid = new ArrayList<>();
            final List<String> expectFiles = new ArrayList<>();
            final List<Command> commands = new ArrayList<>();
            for (final String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                final String line = raw.strip();
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith("#")) {
                    final String directive = line.substring(1).strip();
                    final int colon = directive.indexOf(':');
                    if (colon < 0) {
                        continue;
                    }
                    final String key = directive.substring(0, colon).strip().toLowerCase(Locale.ROOT);
                    final String value = directive.substring(colon + 1).strip();
                    switch (key) {
                        case "expect-start" -> expectStart.add(value);
                        case "expect-stop" -> expectStop.add(value);
                        case "forbid" -> forbid.add(value);
                        case "expect-file" -> expectFiles.add(value);
                        default -> {
                            // plain prose comment
                        }
                    }
                    continue;
                }
                final int arrow = line.indexOf("=>");
                if (arrow < 0) {
                    commands.add(new Command(stripSlash(line), null, false));
                    continue;
                }
                final String command = stripSlash(line.substring(0, arrow).strip());
                final String expectation = line.substring(arrow + 2).strip();
                final boolean terminal = expectation.equalsIgnoreCase("exit");
                commands.add(new Command(command, terminal ? null : expectation, terminal));
            }
            final List<Command> terminal = commands.stream().filter(Command::terminal).toList();
            if (terminal.size() != 1) {
                throw new Failure(file + " needs exactly one command marked '=> exit', found "
                    + terminal.size());
            }
            if (!commands.get(commands.size() - 1).terminal()) {
                throw new Failure("in " + file + " the '=> exit' command has to be the last line");
            }
            if (expectStart.isEmpty()) {
                throw new Failure(file + " needs at least one '# expect-start: <regex>' line");
            }
            return new Script(
                List.copyOf(expectStart),
                List.copyOf(expectStop),
                List.copyOf(forbid),
                List.copyOf(expectFiles),
                List.copyOf(commands)
            );
        }

        Command terminal() {
            return this.commands.get(this.commands.size() - 1);
        }

        /** Console input takes the bare command, the leading slash is typed only by players. */
        private static String stripSlash(final String command) {
            return command.startsWith("/") ? command.substring(1) : command;
        }
    }

    /** Parsed command line of the harness itself. */
    private record Options(
        Path jar,
        Path commands,
        Path artifactsDir,
        Path workRoot,
        Path cacheDir,
        Path seedCache,
        String java,
        int timeoutSeconds,
        int commandTimeoutSeconds,
        int exitTimeoutSeconds,
        int settleSeconds,
        boolean keep
    ) {

        static final String USAGE = """
            usage: java tools/smoke/TuffSmoke.java --jar <paperclip.jar> [options]

              --jar <file>                the paperclip jar to start (required)
              --commands <file>           command script, default tools/smoke/commands.txt
              --artifacts <dir>           where server.log/threads.txt/run.txt go,
                                          default tuff-server/build/smoke
              --work <dir>                parent of the throwaway server dir, default the system temp
              --cache-dir <dir>           persistent paperclip cache: the vanilla server jar, the
                                          unpacked libraries and the patched server live here and are
                                          reused by the next run (each file is sha256-checked against
                                          the jar, a wrong one is fetched again). default
                                          tuff-server/build/smoke-cache; point it at a temp dir for a
                                          cold run
              --seed-cache <dir|file>     local vanilla server jar (or a directory holding it) copied
                                          into the cache when it is empty; its sha256 must match the
                                          jar's download context. without it an empty cache downloads
                                          the vanilla server jar on the first start
              --java <file>               java executable, default the one running this script
              --timeout-seconds <n>       start-up budget, default 300
              --command-timeout-seconds <n>  answer budget of one command, default 60
              --exit-timeout-seconds <n>  shutdown budget, default 120
              --settle-seconds <n>        pause between 'Done (' and the first command, default 3
              --keep                      keep the throwaway server dir
            """;

        static Options parse(final String[] args) {
            Path jar = null;
            Path commands = Path.of("tools", "smoke", "commands.txt");
            Path artifacts = Path.of("tuff-server", "build", "smoke");
            Path work = Path.of(System.getProperty("java.io.tmpdir"));
            Path cache = Path.of("tuff-server", "build", "smoke-cache");
            Path seed = null;
            String java = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();
            int timeout = 300;
            int commandTimeout = 60;
            int exitTimeout = 120;
            int settle = 3;
            boolean keep = false;
            for (int index = 0; index < args.length; ++index) {
                final String arg = args[index];
                switch (arg) {
                    case "--jar" -> jar = Path.of(value(args, ++index, arg));
                    case "--commands" -> commands = Path.of(value(args, ++index, arg));
                    case "--artifacts" -> artifacts = Path.of(value(args, ++index, arg));
                    case "--work" -> work = Path.of(value(args, ++index, arg));
                    case "--cache-dir" -> cache = Path.of(value(args, ++index, arg));
                    case "--seed-cache" -> seed = Path.of(value(args, ++index, arg));
                    case "--java" -> java = value(args, ++index, arg);
                    case "--timeout-seconds" -> timeout = number(value(args, ++index, arg), arg);
                    case "--command-timeout-seconds" -> commandTimeout = number(value(args, ++index, arg), arg);
                    case "--exit-timeout-seconds" -> exitTimeout = number(value(args, ++index, arg), arg);
                    case "--settle-seconds" -> settle = number(value(args, ++index, arg), arg);
                    case "--keep" -> keep = true;
                    default -> throw new IllegalArgumentException("unknown option " + arg);
                }
            }
            if (jar == null) {
                throw new IllegalArgumentException("--jar is required");
            }
            return new Options(jar, commands, artifacts, work, cache, seed, java,
                timeout, commandTimeout, exitTimeout, settle, keep);
        }

        private static String value(final String[] args, final int index, final String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException(option + " needs a value");
            }
            return args[index];
        }

        private static int number(final String value, final String option) {
            try {
                return Integer.parseInt(value);
            } catch (final NumberFormatException problem) {
                throw new IllegalArgumentException(option + " needs a whole number, got '" + value + "'");
            }
        }
    }

    /** The run failed an assertion; the message is what the operator reads. */
    private static final class Failure extends RuntimeException {

        private static final long serialVersionUID = 1L;

        Failure(final String message) {
            super(message);
        }
    }
}
