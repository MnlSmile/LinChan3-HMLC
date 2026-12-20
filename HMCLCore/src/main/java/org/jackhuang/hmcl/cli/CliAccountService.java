// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

/// Performs account operations that require launcher-side services.
///
/// HMCLCore can authenticate against a Yggdrasil server, but storing the resulting account is
/// implemented in the launcher module, which HMCLCore cannot depend on. The launcher supplies an
/// implementation when it starts the command-line interface, so account commands stay available
/// without introducing a dependency in the other direction.
///
/// A login is not required to store anything. Callers that only want the session, for example to
/// obtain a token they manage themselves, ask for it without persistence and receive the whole
/// session back.
@NotNullByDefault
public interface CliAccountService {

    /// Logs in with a username and password and reports the session that was obtained.
    ///
    /// @param serverBaseUrl the Yggdrasil API root, such as `https://example.com/yggdrasil/`
    /// @param username      the login name
    /// @param password      the password
    /// @param profileName   the profile to select when the account exposes several, or `null` to
    ///                      accept the profile the server chooses
    /// @param persist       whether to store the account in the launcher's account list; when false
    ///                      nothing is written and the session is returned to the caller only
    /// @return the session that was obtained
    /// @throws Exception if authentication fails, or if a profile was requested that the account
    ///                   does not expose
    LoginResult loginWithPassword(
            String serverBaseUrl,
            String username,
            String password,
            @Nullable String profileName,
            boolean persist) throws Exception;

    /// A game profile exposed by an account.
    ///
    /// @param id   the profile UUID
    /// @param name the in-game name
    @NotNullByDefault
    record Profile(String id, String name) {
    }

    /// The session a login produced.
    ///
    /// @param persisted         whether the account was stored in the launcher
    /// @param accountId         the stored account's identifier, or `null` when nothing was stored
    /// @param accessToken       the session token the game authenticates with
    /// @param clientToken       the client token the session can be refreshed with
    /// @param userProperties    the user properties the server returned, which may be empty
    /// @param selectedProfile   the profile the session is bound to, or `null` when the server
    ///                          exposed profiles but none was selected
    /// @param availableProfiles the profiles the account exposes, which may be empty
    @NotNullByDefault
    record LoginResult(
            boolean persisted,
            @Nullable String accountId,
            String accessToken,
            String clientToken,
            Map<String, String> userProperties,
            @Nullable Profile selectedProfile,
            List<Profile> availableProfiles) {
    }
}
