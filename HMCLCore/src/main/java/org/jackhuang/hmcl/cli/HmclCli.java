// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskExecutor;
import org.jackhuang.hmcl.task.TaskListener;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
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

    /// The first argument that selects CLI mode instead of the graphical launcher.
    private static final String MODE_FLAG = "--cli";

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
    /// @return [#EXIT_OK] or [#EXIT_FAILURE] when the invocation was handled, otherwise
    ///         [#EXIT_NOT_HANDLED] to request the graphical path
    public static int run(
            String[] args,
            PrintStream stdout,
            PrintStream stderr,
            @Nullable CliAccountService accounts) {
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
        String password = options.optional("password");
        if (password == null) {
            password = readPasswordFromStdin(stderr);
        }

        CliAccountService.CliAccountInfo info =
                accounts.loginWithPassword(serverBaseUrl, username, password, profileName);

        stdout.println("account-id: " + info.accountId());
        stdout.println("login-name: " + info.loginName());
        stdout.println("profile-name: " + info.profileName());
        return EXIT_OK;
    }

    /// Reads a password from the first line of standard input.
    ///
    /// @param stderr stream receiving diagnostics
    /// @return the password without its line terminator
    /// @throws CliUsageException if standard input is empty
    private static String readPasswordFromStdin(PrintStream stderr) throws CliUsageException {
        stderr.println("Reading password from standard input...");
        @Nullable String line = new Scanner(System.in).nextLine();
        if (line == null || line.isEmpty()) {
            throw new CliUsageException("no password supplied; pass --password or write one to standard input");
        }
        return line;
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
        out.println("  login   --server <url> --username <name> [--password <pw>] [--profile <name>]");
        out.println();
        out.println("A password omitted from login is read from the first line of standard input.");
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
    /// `--name=value` handling. Unknown options are retained so that callers can report them.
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
                if (i + 1 >= args.size()) {
                    throw new CliUsageException("option " + token + " requires a value");
                }
                values.put(token.substring(2), args.get(++i));
            }
            return new Options(values);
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
