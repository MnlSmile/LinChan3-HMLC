// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import org.jetbrains.annotations.NotNullByDefault;

/// Standalone entry point for the command-line front end.
///
/// Upstream `org.jackhuang.hmcl.Launcher#main` is a JavaFX `Application` subclass, so running it
/// without a display starts the graphical launcher. This class exists so the CLI can be exercised
/// on its own while the fork's wiring into `Launcher` is still being decided. When the dispatch
/// call is added to `Launcher#main`, this entry point remains useful for tests.
@NotNullByDefault
public final class CliMain {

    private CliMain() {
    }

    /// Runs the CLI and terminates the JVM with its exit code.
    ///
    /// This entry point runs without the launcher module, so the `login`, `script`, and `launch`
    /// commands are unavailable and report that they need the launcher entry point. Use
    /// `org.jackhuang.hmcl.Main` for those.
    ///
    /// @param args the raw process arguments, which must begin with `--cli`
    public static void main(String[] args) {
        int exitCode = HmclCli.run(args, System.out, System.err, null, null);
        if (exitCode == HmclCli.EXIT_NOT_HANDLED) {
            System.err.println("error: not a CLI invocation; expected leading " + "--cli");
            exitCode = HmclCli.EXIT_FAILURE;
        }
        System.exit(exitCode);
    }
}
