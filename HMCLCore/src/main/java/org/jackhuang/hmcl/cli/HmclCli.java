// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.task.TaskListener;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.PrintStream;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/// Minimal command-line front end for HMCLCore, intended for headless automation.
///
/// This class is not part of upstream HMCL. It lives in its own package so that the only edit to
/// upstream sources is a single dispatch call in `org.jackhuang.hmcl.Launcher#main`, which keeps
/// the fork cheap to rebase.
///
/// The dispatcher never touches JavaFX. Every command it recognises is handled on the calling
/// thread and returns an exit code, so `Launcher#main` can simply return when this class reports
/// that it handled the invocation.
@NotNullByDefault
public final class HmclCli {

    /// Exit code returned when the invocation completed successfully.
    public static final int EXIT_OK = 0;

    /// Exit code returned when the invocation was rejected or failed.
    public static final int EXIT_FAILURE = 1;

    /// Exit code returned when the arguments do not name a command this class handles.
    ///
    /// `Launcher#main` uses this value to decide that it must fall through to the JavaFX path.
    public static final int EXIT_NOT_HANDLED = 2;

    /// Command name that lists every instance known to a repository.
    private static final String CMD_LIST = "list";

    /// Command name that installs a new instance.
    private static final String CMD_INSTALL = "install";

    /// Command name that prints the assembled launch command without starting the game.
    private static final String CMD_COMMAND = "command";

    /// Command name that logs in an account and stores it for the launcher.
    private static final String CMD_LOGIN = "login";

    /// Command name that writes the launch script for an instance without starting it.
    private static final String CMD_SCRIPT = "script";

    /// Command name that starts an instance and returns without waiting for it to exit.
    private static final String CMD_LAUNCH = "launch";

    /// The first argument that selects CLI mode instead of the graphical launcher.
    private static final String MODE_FLAG = "--cli";

    /// Option that asks a launch command to report prerequisites before it acts.
    private static final String OPTION_VERIFY = "verify";

    /// Option that asks a login not to store the account it authenticates.
    private static final String OPTION_NO_PERSIST = "no-persist";

    /// Option that asks a command to report its result as JSON.
    private static final String OPTION_JSON = "json";

    /// Option names that take no value.
    private static final Set<String> VALUE_LESS_OPTIONS =
            Set.of(OPTION_VERIFY, OPTION_NO_PERSIST, OPTION_JSON);

    /// JavaFX classes that HMCLCore requires at runtime, one per JavaFX module.
    ///
    /// `javafx-controls` is deliberately absent: nothing on the command-line path uses controls, and
    /// requiring it would pull in a much larger dependency for no benefit.
    private static final List<String> REQUIRED_JAVAFX_CLASSES = List.of(
            "javafx.beans.property.ObjectProperty", // javafx-base
            "javafx.application.Platform"           // javafx-graphics
    );

    private HmclCli() {
    }

    /// Attempts to handle an invocation as a CLI command.
    ///
    /// The caller is expected to be `org.jackhuang.hmcl.Launcher#main`, which should return
    /// immediately when this method does not report [#EXIT_NOT_HANDLED].
    ///
    /// @param args     the raw process arguments
    /// @param stdout   stream receiving normal output
    /// @param stderr   stream receiving diagnostics
    /// @param accounts service backing the `login` command, or `null` when the caller cannot supply
    ///                 one; the command then reports that it is unavailable
    /// @param launches service backing the `script` and `launch` commands, or `null` when the caller
    ///                 cannot supply one; those commands then report that they are unavailable
    /// @return [#EXIT_OK] or [#EXIT_FAILURE] when the invocation was handled, otherwise
    ///         [#EXIT_NOT_HANDLED] to request the graphical path
    public static int run(
            String[] args,
            PrintStream stdout,
            PrintStream stderr,
            @Nullable CliAccountService accounts,
            @Nullable CliLaunchService launches) {
        if (args.length == 0 || !MODE_FLAG.equals(args[0])) {
            return EXIT_NOT_HANDLED;
        }

        if (args.length == 1) {
            printUsage(stderr);
            return EXIT_FAILURE;
        }

        // HMCLCore's repository publishes snapshots through the JavaFX thread, so the JavaFX runtime
        // must be present even though nothing is displayed. This is checked here rather than left to
        // fail on first use, because the resulting NoClassDefFoundError does not explain the fix.
        @Nullable String missingJavaFx = findMissingJavaFxClass();
        if (missingJavaFx != null) {
            stderr.println("error: JavaFX is not available (" + missingJavaFx + " not found).");
            stderr.println();
            stderr.println("The command-line interface needs the JavaFX runtime on its classpath because");
            stderr.println("HMCLCore publishes repository snapshots on the JavaFX application thread. No");
            stderr.println("display is required, but javafx-base and javafx-graphics must be present.");
            stderr.println();
            stderr.println("Run HMCL once without arguments so it downloads and patches JavaFX, or add those");
            stderr.println("two modules to the classpath explicitly.");
            return EXIT_FAILURE;
        }

        String command = args[1];
        List<String> rest = new ArrayList<>(args.length - 2);
        for (int i = 2; i < args.length; i++) {
            rest.add(args[i]);
        }

        try {
            return switch (command) {
                case CMD_LIST -> list(rest, stdout, stderr);
                case CMD_INSTALL -> install(rest, stdout, stderr);
                case CMD_COMMAND -> command(rest, stdout, stderr);
                case CMD_LOGIN -> login(rest, stdout, stderr, accounts);
                case CMD_SCRIPT -> script(rest, stdout, stderr, launches);
                case CMD_LAUNCH -> launch(rest, stdout, stderr, launches);
                default -> {
                    stderr.println("Unknown command: " + command);
                    printUsage(stderr);
                    yield EXIT_FAILURE;
                }
            };
        } catch (CliUsageException e) {
            stderr.println("error: " + e.getMessage());
            return EXIT_FAILURE;
        } catch (Throwable e) {
            stderr.println("error: " + e);
            e.printStackTrace(stderr);
            return EXIT_FAILURE;
        }
    }

    /// Lists the instances present in a repository.
    ///
    /// @param args   the arguments following the command name
    /// @param stdout stream receiving the listing
    /// @param stderr stream receiving diagnostics
    /// @return the process exit code
    private static int list(List<String> args, PrintStream stdout, PrintStream stderr) throws Exception {
        Options options = Options.parse(args);
        Path gameDir = options.requirePath("game-dir");
        String minecraftVersion = options.optional("mc-version");
        String loader = options.optional("loader");

        CliContext context = CliContext.open(gameDir);
        stdout.println("repository: " + context.getRepository().getBaseDirectory());

        if (minecraftVersion != null) {
            stdout.println("requested minecraft: " + minecraftVersion);
        }
        if (loader != null) {
            stdout.println("requested loader: " + loader);
        }

        GameInstanceID[] ids = context.listInstanceIds();
        if (ids.length == 0) {
            stdout.println("(no instances)");
            return EXIT_OK;
        }

        for (GameInstanceID id : ids) {
            @Nullable GameInstanceManifest manifest = context.findManifest(id);
            stdout.println(manifest == null
                    ? id + "\t<unreadable>"
                    : id + "\t" + manifest.mainClass());
        }
        return EXIT_OK;
    }

    /// Installs a vanilla game and an optional NeoForge loader into a new instance.
    ///
    /// @param args   the arguments following the command name
    /// @param stdout stream receiving progress output
    /// @param stderr stream receiving diagnostics
    /// @return the process exit code
    private static int install(List<String> args, PrintStream stdout, PrintStream stderr) throws Exception {
        Options options = Options.parse(args);
        Path gameDir = options.requirePath("game-dir");
        String instanceId = options.require("instance");
        String minecraftVersion = options.require("mc-version");

        CliContext context = CliContext.open(gameDir);
        stdout.println("repository: " + context.getRepository().getBaseDirectory());
        stdout.println("installing minecraft " + minecraftVersion + " as " + instanceId);

        Task<?> task = context.installInstance(instanceId, minecraftVersion, options.optional("neoforge"));
        awaitTask(task);
        stdout.println("installed: " + instanceId);
        return EXIT_OK;
    }

    /// Prints the assembled launch command line for an installed instance.
    ///
    /// @param args   the arguments following the command name
    /// @param stdout stream receiving the command
    /// @param stderr stream receiving diagnostics
    /// @return the process exit code
    private static int command(List<String> args, PrintStream stdout, PrintStream stderr) throws Exception {
        Options options = Options.parse(args);
        Path gameDir = options.requirePath("game-dir");
        String instanceId = options.require("instance");

        CliContext context = CliContext.open(gameDir);
        List<String> commandLine = context.buildLaunchCommandLine(instanceId, "Player");

        stdout.println("# assembled launch script for " + instanceId);
        for (String item : commandLine) {
            stdout.println(item);
        }
        return EXIT_OK;
    }

    /// Logs in an account against a Yggdrasil server and stores it for the launcher.
    ///
    /// The password is read from `--password` when present, otherwise from the first line of standard
    /// input. Passing it on the command line exposes it to other processes on the same machine, so
    /// standard input is the better choice for automated callers.
    ///
    /// @param args     the arguments following the command name
    /// @param stdout   stream receiving the stored account description
    /// @param stderr   stream receiving diagnostics
    /// @param accounts the service that performs the login, or `null` when unavailable
    /// @return the process exit code
    private static int login(
            List<String> args,
            PrintStream stdout,
            PrintStream stderr,
            @Nullable CliAccountService accounts) throws Exception {
        Options options = Options.parse(args);

        if (accounts == null) {
            stderr.println("error: the login command is not available in this build.");
            stderr.println("It requires launcher-side account storage, which is only present when the");
            stderr.println("command line is started through the launcher entry point.");
            return EXIT_FAILURE;
        }

        String serverBaseUrl = options.require("server");
        String username = options.require("username");
        @Nullable String profileName = options.optional("profile");
        boolean persist = !options.has(OPTION_NO_PERSIST);
        String password = options.optional("password");
        if (password == null) {
            password = readSecretFromStdin("password", "password", stderr);
        }

        CliAccountService.LoginResult result =
                accounts.loginWithPassword(serverBaseUrl, username, password, profileName, persist);

        if (options.has(OPTION_JSON)) {
            stdout.println(toJson(result));
        } else {
            printLoginResult(result, stdout);
        }
        return EXIT_OK;
    }

    /// Renders a login result as one JSON object on a single line.
    ///
    /// Nulls are written explicitly so that every key is always present, which lets a caller read
    /// the output without checking whether a key exists.
    ///
    /// @param result the login result
    /// @return the JSON text
    private static String toJson(CliAccountService.LoginResult result) {
        JsonObject root = new JsonObject();
        root.addProperty("persisted", result.persisted());
        root.addProperty("accountId", result.accountId());
        root.addProperty("accessToken", result.accessToken());
        root.addProperty("clientToken", result.clientToken());

        JsonObject user = new JsonObject();
        for (Map.Entry<String, String> entry : result.userProperties().entrySet()) {
            user.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("user", user);
        root.add("profile", profileToJson(result.selectedProfile()));

        JsonArray profiles = new JsonArray();
        for (CliAccountService.Profile profile : result.availableProfiles()) {
            profiles.add(profileToJson(profile));
        }
        root.add("profiles", profiles);

        return new GsonBuilder().serializeNulls().create().toJson(root);
    }

    /// Renders a profile as a JSON object.
    ///
    /// @param profile the profile, or `null` when none is selected
    /// @return the JSON object, or JSON null
    private static JsonElement profileToJson(@Nullable CliAccountService.Profile profile) {
        if (profile == null) {
            return JsonNull.INSTANCE;
        }

        JsonObject object = new JsonObject();
        object.addProperty("id", profile.id());
        object.addProperty("name", profile.name());
        return object;
    }

    /// Prints a login result as `key: value` lines.
    ///
    /// @param result the login result
    /// @param stdout the stream to write to
    private static void printLoginResult(CliAccountService.LoginResult result, PrintStream stdout) {
        @Nullable CliAccountService.Profile profile = result.selectedProfile();

        stdout.println("persisted: " + result.persisted());
        if (result.accountId() != null) {
            stdout.println("account-id: " + result.accountId());
        }
        stdout.println("profile-name: " + (profile == null ? "(none)" : profile.name()));
        stdout.println("profile-id: " + (profile == null ? "(none)" : profile.id()));
        stdout.println("profiles: " + result.availableProfiles().size());
        stdout.println("access-token: " + result.accessToken());
        stdout.println("client-token: " + result.clientToken());
    }

    /// Reads a secret from the first line of standard input.
    ///
    /// Secrets are read this way rather than taken from the command line so that they do not appear
    /// in the process list, where any user on the machine can read them.
    ///
    /// @param what   the value being read, used in diagnostics
    /// @param option the option that could have supplied it instead
    /// @param stderr stream receiving diagnostics
    /// @return the value without its line terminator
    /// @throws CliUsageException if standard input is empty
    private static String readSecretFromStdin(
            String what,
            String option,
            PrintStream stderr) throws CliUsageException {
        stderr.println("Reading " + what + " from standard input...");
        @Nullable String line = new Scanner(System.in).nextLine();
        if (line == null || line.isEmpty()) {
            throw new CliUsageException(
                    "no " + what + " supplied; pass --" + option + " or write one to standard input");
        }
        return line;
    }

    /// Writes the launch script for an instance without starting the game.
    ///
    /// @param args     the arguments following the command name
    /// @param stdout   stream receiving the written path
    /// @param stderr   stream receiving diagnostics
    /// @param launches the service that builds the script, or `null` when unavailable
    /// @return the process exit code
    private static int script(
            List<String> args,
            PrintStream stdout,
            PrintStream stderr,
            @Nullable CliLaunchService launches) throws Exception {
        Options options = Options.parse(args);
        CliLaunchService service = requireLaunches(launches, CMD_SCRIPT);
        CliLaunchService.LaunchRequest request = readLaunchRequest(options, stderr);
        Path target = options.requirePath("out");

        if (options.has(OPTION_VERIFY) && !reportVerification(service, request, stdout, stderr)) {
            return EXIT_FAILURE;
        }

        stdout.println("script: " + service.writeScript(request, target));
        return EXIT_OK;
    }

    /// Starts an instance and returns without waiting for the game to exit.
    ///
    /// @param args     the arguments following the command name
    /// @param stdout   stream receiving the started process id
    /// @param stderr   stream receiving diagnostics
    /// @param launches the service that starts the game, or `null` when unavailable
    /// @return the process exit code
    private static int launch(
            List<String> args,
            PrintStream stdout,
            PrintStream stderr,
            @Nullable CliLaunchService launches) throws Exception {
        Options options = Options.parse(args);
        CliLaunchService service = requireLaunches(launches, CMD_LAUNCH);
        CliLaunchService.LaunchRequest request = readLaunchRequest(options, stderr);

        if (options.has(OPTION_VERIFY) && !reportVerification(service, request, stdout, stderr)) {
            return EXIT_FAILURE;
        }

        stdout.println("pid: " + service.launch(request));
        return EXIT_OK;
    }

    /// Returns the launch service, or fails when the caller could not supply one.
    ///
    /// @param launches the service, possibly `null`
    /// @param command  the command name, used in the message
    /// @return the service
    /// @throws CliUsageException if the service is absent
    private static CliLaunchService requireLaunches(
            @Nullable CliLaunchService launches,
            String command) throws CliUsageException {
        if (launches == null) {
            throw new CliUsageException("the " + command + " command is not available in this build."
                    + " It requires launcher-side instance handling, which is only present when the"
                    + " command line is started through the launcher entry point.");
        }
        return launches;
    }

    /// Reads the options shared by the `script` and `launch` commands.
    ///
    /// A launch uses a stored account unless the caller names a server, in which case it uses the
    /// session the caller supplies instead and stores nothing.
    ///
    /// @param options the parsed options
    /// @param stderr  stream receiving diagnostics
    /// @return the launch inputs
    /// @throws CliUsageException if a required option is absent or the Java path is not a path
    private static CliLaunchService.LaunchRequest readLaunchRequest(
            Options options,
            PrintStream stderr) throws CliUsageException {
        @Nullable String javaPath = options.optional("java");
        @Nullable String server = options.optional("server");

        @Nullable CliLaunchService.ExternalSession session = null;
        if (server != null || options.optional("access-token") != null) {
            session = readExternalSession(options, server, stderr);
        }

        try {
            return new CliLaunchService.LaunchRequest(
                    options.require("game-dir"),
                    options.require("instance"),
                    options.optional("account"),
                    javaPath == null ? null : Path.of(javaPath),
                    session);
        } catch (InvalidPathException e) {
            throw new CliUsageException("invalid path: " + e.getInput());
        }
    }

    /// Reads the options that describe a session supplied by the caller.
    ///
    /// The name and UUID are required rather than read out of the token: a token is an opaque
    /// credential, and taking identity from its contents would tie the launcher to one server's
    /// token format.
    ///
    /// @param options the parsed options
    /// @param server  the server option, already known to be present
    /// @param stderr  stream receiving diagnostics
    /// @return the session
    /// @throws CliUsageException if a required option is absent
    private static CliLaunchService.ExternalSession readExternalSession(
            Options options,
            @Nullable String server,
            PrintStream stderr) throws CliUsageException {
        if (server == null) {
            throw new CliUsageException("--access-token also needs --server, so the game knows which"
                    + " server the token belongs to");
        }

        String accessToken = options.optional("access-token");
        if (accessToken == null) {
            accessToken = readSecretFromStdin("access token", "access-token", stderr);
        }

        return new CliLaunchService.ExternalSession(
                server,
                options.require("username"),
                options.require("uuid"),
                accessToken);
    }

    /// Prints a verification report.
    ///
    /// @param service the launch service
    /// @param request the launch inputs
    /// @param stdout  stream receiving the report
    /// @param stderr  stream receiving diagnostics
    /// @return whether the instance is ready to launch
    private static boolean reportVerification(
            CliLaunchService service,
            CliLaunchService.LaunchRequest request,
            PrintStream stdout,
            PrintStream stderr) throws Exception {
        CliLaunchService.VerificationReport report = service.verify(request);
        for (String line : report.details()) {
            stdout.println(line);
        }

        if (!report.isReady()) {
            stderr.println();
            stderr.println("error: the instance is not ready to launch:");
            for (String problem : report.problems()) {
                stderr.println("  " + problem);
            }
            stderr.println();
            stderr.println("This command never downloads or repairs anything. Fix the above in the");
            stderr.println("launcher, or install the missing files yourself.");
        }
        return report.isReady();
    }
    /// Runs a task to completion on the scheduler and reports any failure.
    ///
    /// `Task#run()` must not be used here. It walks the task graph synchronously, and several HMCL
    /// tasks only populate their dependency collections inside `execute()` — `NeoForgeInstallTask`
    /// is one — so the synchronous walk sees a null entry and throws a null-pointer exception.
    /// The graphical launcher always drives tasks through an executor, which is what this mirrors.
    ///
    /// @param task the task to run
    /// @throws Exception the failure reported by the executor, if any
    private static void awaitTask(Task<?> task) throws Exception {
        TaskExecutor executor = task.executor();
        CountDownLatch finished = new CountDownLatch(1);
        executor.addTaskListener(new TaskListener() {
            /// {@inheritDoc}
            @Override
            public void onStop(boolean success, TaskExecutor executor) {
                finished.countDown();
            }
        });
        executor.start();
        finished.await();

        @Nullable Exception failure = executor.getException();
        if (failure != null) {
            throw failure;
        }
    }

    /// Finds the first JavaFX class required by HMCLCore that is missing from the classpath.
    ///
    /// Class initialization is suppressed, so a present but uninitializable JavaFX is not reported
    /// here; that case surfaces later with its own error.
    ///
    /// @return the missing class name, or `null` when every required class is loadable
    private static @Nullable String findMissingJavaFxClass() {
        ClassLoader loader = HmclCli.class.getClassLoader();
        for (String name : REQUIRED_JAVAFX_CLASSES) {
            try {
                Class.forName(name, false, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                return name;
            }
        }
        return null;
    }

    /// Prints the accepted syntax to a stream.
    ///
    /// @param out the stream to write to
    private static void printUsage(PrintStream out) {
        out.println("usage: hmcl --cli <command> [options]");
        out.println();
        out.println("commands:");
        out.println("  list    --game-dir <path>");
        out.println("  install --game-dir <path> --instance <id> --mc-version <ver> [--neoforge <ver>]");
        out.println("  command --game-dir <path> --instance <id>");
        out.println("  login   --server <url> --username <name> [--password <pw>] [--profile <name>] [--no-persist] [--json]");
        out.println("  script  --game-dir <path> --instance <id> --out <file> <account> [--java <path>] [--verify]");
        out.println("  launch  --game-dir <path> --instance <id> <account> [--java <path>] [--verify]");
        out.println();
        out.println("<account> is one of:");
        out.println("  --account <key>     launch with a stored account, by id, login name, or profile name");
        out.println("  --server <url> --username <name> --uuid <uuid> [--access-token <token>]");
        out.println("                      launch with a session supplied here; nothing is stored");
        out.println();
        out.println("A password omitted from login is read from the first line of standard input.");
        out.println("An access token omitted from a supplied session is read the same way.");
        out.println("login stores the account unless --no-persist is given, in which case it only reports");
        out.println("the session it obtained.");
        out.println("--json writes the result as one JSON object, including the session tokens.");
        out.println("--account accepts an account id, a login name, or a profile name.");
        out.println("--verify reports every prerequisite first and stops if any is missing.");
        out.println("launch returns once the game has started; it does not wait for it to exit.");
        out.println("Neither command downloads or repairs anything.");
    }

    /// Raised when an invocation is syntactically invalid.
    @NotNullByDefault
    private static final class CliUsageException extends Exception {

        /// Creates an exception carrying a user-facing message.
        ///
        /// @param message the message to display
        CliUsageException(String message) {
            super(message);
        }
    }

    /// Parsed `--name value` options for a single command.
    ///
    /// Only the deliberately small `--name value` form is supported; there is no short-option or
    /// `--name=value` handling. Options listed in [#VALUE_LESS_OPTIONS] are flags and take no value.
    /// Unknown options are retained so that callers can report them.
    @NotNullByDefault
    private static final class Options {

        /// Values keyed by option name without the leading dashes.
        private final Map<String, String> values;

        private Options(Map<String, String> values) {
            this.values = values;
        }

        /// Parses a token list into options.
        ///
        /// @param args the tokens following a command name
        /// @return the parsed options
        /// @throws CliUsageException if a token is not an option, or an option has no value
        static Options parse(List<String> args) throws CliUsageException {
            Map<String, String> values = new LinkedHashMap<>();
            for (int i = 0; i < args.size(); i++) {
                String token = args.get(i);
                if (!token.startsWith("--")) {
                    throw new CliUsageException("unexpected argument: " + token);
                }

                String name = token.substring(2);
                if (VALUE_LESS_OPTIONS.contains(name)) {
                    values.put(name, "true");
                    continue;
                }

                if (i + 1 >= args.size()) {
                    throw new CliUsageException("option " + token + " requires a value");
                }
                values.put(name, args.get(++i));
            }
            return new Options(values);
        }

        /// Returns whether a flag was given.
        ///
        /// @param name the option name without leading dashes
        /// @return whether the flag is present
        boolean has(String name) {
            return values.containsKey(name);
        }

        /// Returns a required option value.
        ///
        /// @param name the option name without leading dashes
        /// @return the value
        /// @throws CliUsageException if the option is absent
        String require(String name) throws CliUsageException {
            @Nullable String value = values.get(name);
            if (value == null) {
                throw new CliUsageException("missing required option --" + name);
            }
            return value;
        }

        /// Returns a required option value as a path.
        ///
        /// @param name the option name without leading dashes
        /// @return the value converted to a path
        /// @throws CliUsageException if the option is absent
        Path requirePath(String name) throws CliUsageException {
            return Path.of(require(name));
        }

        /// Returns an optional option value.
        ///
        /// @param name the option name without leading dashes
        /// @return the value, or `null` when the option is absent
        @Nullable String optional(String name) {
            return values.get(name);
        }
    }
}
