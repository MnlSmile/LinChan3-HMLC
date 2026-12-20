// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;

/// Prepares and starts a game instance on behalf of the command-line interface.
///
/// Resolving an instance's launch settings, its Java runtime, and its account all live in the
/// launcher module, which HMCLCore cannot depend on. The launcher supplies an implementation when it
/// starts the command line, so launching works without a dependency in the other direction.
///
/// Implementations never download anything. In particular a missing Java runtime is reported rather
/// than fetched, because a command-line caller has no way to answer the prompts the graphical
/// launcher would show.
@NotNullByDefault
public interface CliLaunchService {

    /// Writes the launch script for an instance without starting the game.
    ///
    /// @param request the launch inputs
    /// @param target  the script file to write; its extension selects the script dialect
    /// @return the path that was written
    /// @throws Exception if the instance, its Java runtime, or its account cannot be resolved
    Path writeScript(LaunchRequest request, Path target) throws Exception;

    /// Starts the game and returns without waiting for it to exit.
    ///
    /// The started process is independent of this one and keeps running after the caller exits.
    ///
    /// @param request the launch inputs
    /// @return the operating system process id of the started game
    /// @throws Exception if the instance, its Java runtime, or its account cannot be resolved
    long launch(LaunchRequest request) throws Exception;

    /// Reports the state of every prerequisite without repairing anything.
    ///
    /// @param request the launch inputs
    /// @return what was checked and what is missing
    /// @throws Exception if the instance itself cannot be resolved
    VerificationReport verify(LaunchRequest request) throws Exception;

    /// The inputs shared by every launch operation.
    ///
    /// A launch uses either a stored account or a session supplied by the caller. Supplying a
    /// session lets a caller that issues its own credentials launch without storing anything, which
    /// also means it never contends with a running launcher over the account files.
    ///
    /// @param gameDir     the game directory holding the instance
    /// @param instanceId  the instance directory name under `versions`
    /// @param accountKey  the stored account to launch with, by id, login name, or profile name, or
    ///                     `null` to use the selected account; ignored when `session` is present
    /// @param javaOverride an explicit Java executable, or `null` to resolve from the settings
    /// @param session     a session supplied by the caller, or `null` to use a stored account
    @NotNullByDefault
    record LaunchRequest(
            String gameDir,
            String instanceId,
            @Nullable String accountKey,
            @Nullable Path javaOverride,
            @Nullable ExternalSession session) {
    }

    /// A session the caller obtained elsewhere and supplies for this launch.
    ///
    /// Every field is stated by the caller rather than read out of [accessToken]. A token is an
    /// opaque credential, and treating its contents as authoritative would tie the launcher to one
    /// server's token format and silently mislabel the player when the format changes.
    ///
    /// @param serverBaseUrl the Yggdrasil API root the token belongs to, which the game is told to
    ///                      authenticate against
    /// @param username      the in-game name the session belongs to
    /// @param uuid          the profile UUID the session belongs to, in either dashed or compact form
    /// @param accessToken   the session token
    @NotNullByDefault
    record ExternalSession(
            String serverBaseUrl,
            String username,
            String uuid,
            String accessToken) {
    }

    /// The outcome of a verification pass.
    ///
    /// @param details  one line per checked prerequisite, suitable for display
    /// @param problems the entries in `details` that describe something missing or unusable; empty
    ///                 when the instance is ready to launch
    @NotNullByDefault
    record VerificationReport(List<String> details, List<String> problems) {

        /// Returns whether the instance is ready to launch.
        ///
        /// @return whether no problem was found
        public boolean isReady() {
            return problems.isEmpty();
        }
    }
}
