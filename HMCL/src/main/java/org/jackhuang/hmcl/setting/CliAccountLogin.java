// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.setting;

import javafx.application.Platform;
import javafx.collections.ObservableList;
import org.jackhuang.hmcl.auth.CharacterSelector;
import org.jackhuang.hmcl.auth.NoSelectedCharacterException;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorAccount;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorServer;
import org.jackhuang.hmcl.auth.yggdrasil.GameProfile;
import org.jackhuang.hmcl.auth.yggdrasil.YggdrasilService;
import org.jackhuang.hmcl.cli.CliAccountService;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/// Implements the command-line `login` command against the launcher's account storage.
///
/// The account is persisted by adding it to the launcher's account list: [Accounts] installs a
/// listener in [Accounts#init()] that rewrites the account metadata and private data files whenever
/// that list changes, so no separate save step is needed.
///
/// The authlib-injector server is registered before the account is created. This matters because
/// [Accounts] drops accounts whose server is missing from the server list when it loads them, so an
/// account stored without its server would disappear on the next start.
@NotNullByDefault
public final class CliAccountLogin implements CliAccountService {

    /// Creates a service that logs accounts into the launcher's account storage.
    public CliAccountLogin() {
    }

    /// {@inheritDoc}
    ///
    /// The work runs on the JavaFX application thread. The launcher's settings and account code
    /// assumes that thread, and loading it touches `org.jackhuang.hmcl.ui.FXUtils`, whose static
    /// initializer calls `Platform.getPreferences()` and fails on any other thread. The toolkit is
    /// started first; no window is created, so no display is required.
    ///
    /// @throws IllegalStateException if the launcher has already loaded its accounts, which means a
    ///                               graphical session owns the account list
    @Override
    public CliAccountInfo loginWithPassword(
            String serverBaseUrl,
            String username,
            String password,
            @Nullable String profileName) throws Exception {
        startJavaFxToolkit();
        return callOnFxThread(() -> loginOnFxThread(serverBaseUrl, username, password, profileName));
    }

    /// Performs the login and stores the account. Must run on the JavaFX application thread.
    ///
    /// @param serverBaseUrl the Yggdrasil API root
    /// @param username      the login name
    /// @param password      the password
    /// @param profileName   the profile to select, or `null` for the first available profile
    /// @return a description of the stored account
    private static CliAccountInfo loginOnFxThread(
            String serverBaseUrl,
            String username,
            String password,
            @Nullable String profileName) throws Exception {
        SettingsManager.init();
        Accounts.init();

        AuthlibInjectorServer server = findOrRegisterServer(serverBaseUrl);
        AuthlibInjectorAccount account = Accounts.FACTORY_AUTHLIB_INJECTOR.create(
                new NamedCharacterSelector(profileName),
                username,
                password,
                null,
                server);

        Accounts.getAccounts().add(account);

        return new CliAccountInfo(
                account.getAccountID().toString(),
                account.getLoginName(),
                account.getProfileName());
    }

    /// Starts the JavaFX toolkit when it is not running yet.
    ///
    /// The toolkit must be running before any launcher settings or account code is touched, because
    /// that code builds JavaFX observable collections and dispatches through `Platform.runLater`,
    /// both of which fail without it.
    private static void startJavaFxToolkit() {
        try {
            Platform.startup(() -> {
            });
        } catch (IllegalStateException ignored) {
            // The toolkit is already running, which is the state this method exists to reach.
        }
    }

    /// Runs an action on the JavaFX application thread and waits for its result.
    ///
    /// @param action the action to run
    /// @param <T>    the result type
    /// @return the action's result
    /// @throws Exception the failure the action reported
    private static <T> T callOnFxThread(Callable<T> action) throws Exception {
        if (Platform.isFxApplicationThread()) {
            return action.call();
        }

        CompletableFuture<T> result = new CompletableFuture<>();
        Platform.runLater(() -> {
            try {
                result.complete(action.call());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });

        try {
            return result.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        }
    }

    /// Finds the registered server for a URL, registering it when it is not present yet.
    ///
    /// @param serverBaseUrl the Yggdrasil API root
    /// @return the registered server
    private static AuthlibInjectorServer findOrRegisterServer(String serverBaseUrl) {
        ObservableList<AuthlibInjectorServer> servers = SettingsManager.getAuthlibInjectorServers();
        for (AuthlibInjectorServer server : servers) {
            if (serverBaseUrl.equals(server.getUrl())) {
                return server;
            }
        }

        AuthlibInjectorServer created = new AuthlibInjectorServer(serverBaseUrl);
        servers.add(created);
        return created;
    }

    /// Chooses a profile without prompting, for use outside a graphical session.
    @NotNullByDefault
    private static final class NamedCharacterSelector implements CharacterSelector {

        /// The requested profile name, or `null` to take the first available profile.
        private final @Nullable String requestedName;

        /// Creates a selector.
        ///
        /// @param requestedName the requested profile name, or `null` for the first profile
        NamedCharacterSelector(@Nullable String requestedName) {
            this.requestedName = requestedName;
        }

        /// {@inheritDoc}
        ///
        /// @throws NoSelectedCharacterException if the requested profile is absent, or if the account
        ///                                      exposes no profile at all
        @Override
        public GameProfile select(YggdrasilService service, List<GameProfile> profiles)
                throws NoSelectedCharacterException {
            if (requestedName != null) {
                for (GameProfile profile : profiles) {
                    if (requestedName.equals(profile.getName())) {
                        return profile;
                    }
                }
                throw new NoSelectedCharacterException();
            }

            if (profiles.isEmpty()) {
                throw new NoSelectedCharacterException();
            }
            return profiles.get(0);
        }
    }
}
