// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Performs account operations that require launcher-side services.
///
/// HMCLCore can authenticate against a Yggdrasil server, but storing the resulting account is
/// implemented in the launcher module, which HMCLCore cannot depend on. The launcher supplies an
/// implementation when it starts the command-line interface, so account commands stay available
/// without introducing a dependency in the other direction.
@NotNullByDefault
public interface CliAccountService {

    /// Logs in with a username and password and stores the resulting account.
    ///
    /// Implementations are responsible for registering the server and for persisting the account, so
    /// that the account is present the next time the launcher starts.
    ///
    /// @param serverBaseUrl the Yggdrasil API root, such as `https://example.com/yggdrasil/`
    /// @param username      the login name
    /// @param password      the password
    /// @param profileName   the profile to select when the account exposes several, or `null` to use
    ///                      the first available profile
    /// @return a description of the account that was stored
    /// @throws Exception if authentication fails or the account cannot be stored
    CliAccountInfo loginWithPassword(
            String serverBaseUrl,
            String username,
            String password,
            @Nullable String profileName) throws Exception;

    /// Describes an account that was created by [#loginWithPassword].
    ///
    /// @param accountId   the stable account identifier
    /// @param loginName   the login name the account was created with
    /// @param profileName the selected in-game profile name
    @NotNullByDefault
    record CliAccountInfo(String accountId, String loginName, String profileName) {
    }
}
