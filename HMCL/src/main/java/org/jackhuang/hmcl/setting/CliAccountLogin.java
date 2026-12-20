// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.setting;

import javafx.collections.ObservableList;
import org.glavo.uuid.UUIDs;
import org.jackhuang.hmcl.auth.AccountID;
import org.jackhuang.hmcl.auth.AuthenticationException;
import org.jackhuang.hmcl.auth.NoSelectedCharacterException;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorAccount;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorServer;
import org.jackhuang.hmcl.auth.yggdrasil.GameProfile;
import org.jackhuang.hmcl.auth.yggdrasil.YggdrasilService;
import org.jackhuang.hmcl.auth.yggdrasil.YggdrasilSession;
import org.jackhuang.hmcl.cli.CliAccountService;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/// Implements the command-line `login` command.
///
/// A login is a session exchange, not necessarily a stored account. The command authenticates
/// directly through the Yggdrasil service so that it holds the whole session — the access token, the
/// client token, the user properties, and every profile the account exposes — and can report it. It
/// only wraps that session into a stored account when the caller asks for persistence.
///
/// Persisting adds the account to the launcher's account list, which writes it: [Accounts] installs
/// a listener in [Accounts#init()] that rewrites the account metadata and private data files whenever
/// that list changes. The authlib-injector server is registered first in that case, because
/// [Accounts] drops accounts whose server is missing from the server list when it loads them.
///
/// Nothing is written when persistence is off, including the server list, so a caller that only
/// wants a session leaves no trace.
@NotNullByDefault
public final class CliAccountLogin implements CliAccountService {

    /// Creates a service that authenticates and optionally stores accounts.
    public CliAccountLogin() {
    }

    /// {@inheritDoc}
    ///
    /// @throws IllegalStateException if the launcher has already loaded its accounts, which means a
    ///                               graphical session owns the account list
    @Override
    public LoginResult loginWithPassword(
            String serverBaseUrl,
            String username,
            String password,
            @Nullable String profileName,
            boolean persist) throws Exception {
        return CliLauncherSupport.onFxThread(
                () -> loginOnFxThread(serverBaseUrl, username, password, profileName, persist));
    }

    /// Performs the login and stores the account when asked to. Must run on the FX thread.
    ///
    /// @param serverBaseUrl the Yggdrasil API root
    /// @param username      the login name
    /// @param password      the password
    /// @param profileName   the profile to select, or `null` to accept the server's choice
    /// @param persist       whether to store the account
    /// @return the session that was obtained
    private static LoginResult loginOnFxThread(
            String serverBaseUrl,
            String username,
            String password,
            @Nullable String profileName,
            boolean persist) throws Exception {
        CliLauncherSupport.loadSettings();

        // Registering the server writes to the launcher's configuration, so it only happens when the
        // account is going to be stored and therefore needs its server to survive a reload.
        AuthlibInjectorServer server = persist
                ? findOrRegisterServer(serverBaseUrl)
                : AuthlibInjectorServer.locateServer(serverBaseUrl);

        YggdrasilService service = server.getYggdrasilService();
        YggdrasilSession session = selectProfile(
                service,
                service.authenticate(username, password, UUIDs.toCompactString(UUID.randomUUID())),
                profileName);

        @Nullable String accountId = null;
        if (persist) {
            CliLauncherSupport.loadAccounts();
            AuthlibInjectorAccount account = new AuthlibInjectorAccount(
                    AccountID.generate(), server, CliLauncherSupport.authlibInjectorArtifact(),
                    username, session);
            Accounts.getAccounts().add(account);
            accountId = account.getAccountID().toString();
        }

        return new LoginResult(
                persist,
                accountId,
                session.getAccessToken(),
                session.getClientToken(),
                session.getUserProperties() == null
                        ? Collections.emptyMap() : session.getUserProperties(),
                toProfile(session.getSelectedProfile()),
                toProfiles(session.getAvailableProfiles()));
    }

    /// Binds the session to the requested profile, refreshing it when a choice has to be made.
    ///
    /// The server may return a session with no profile selected when the account exposes several.
    /// Selecting one requires a refresh, which is what the graphical launcher does too.
    ///
    /// @param service     the service backing the session
    /// @param session     the session the login produced
    /// @param profileName the requested profile, or `null` to take whatever the server chose
    /// @return the session bound to a profile
    /// @throws AuthenticationException if no profile can be selected
    private static YggdrasilSession selectProfile(
            YggdrasilService service,
            YggdrasilSession session,
            @Nullable String profileName) throws AuthenticationException {
        @Nullable GameProfile selected = session.getSelectedProfile();
        if (profileName == null) {
            if (selected != null) {
                return session;
            }

            List<GameProfile> available = orEmpty(session.getAvailableProfiles());
            if (available.isEmpty()) {
                throw new NoSelectedCharacterException();
            }
            return service.refresh(session.getAccessToken(), session.getClientToken(), available.get(0));
        }

        if (selected != null && profileName.equals(selected.getName())) {
            return session;
        }

        for (GameProfile candidate : orEmpty(session.getAvailableProfiles())) {
            if (profileName.equals(candidate.getName())) {
                return service.refresh(session.getAccessToken(), session.getClientToken(), candidate);
            }
        }

        throw new AuthenticationException(
                "the account does not expose a profile named " + profileName);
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

    /// Converts a game profile, or reports that none is selected.
    ///
    /// @param profile the profile, or `null`
    /// @return the converted profile, or `null`
    private static @Nullable Profile toProfile(@Nullable GameProfile profile) {
        return profile == null ? null : new Profile(profile.getId().toString(), profile.getName());
    }

    /// Converts a list of game profiles.
    ///
    /// @param profiles the profiles, or `null`
    /// @return the converted profiles, never `null`
    private static List<Profile> toProfiles(@Nullable List<GameProfile> profiles) {
        List<Profile> result = new ArrayList<>(0);
        for (GameProfile profile : orEmpty(profiles)) {
            result.add(new Profile(profile.getId().toString(), profile.getName()));
        }
        return result;
    }

    /// Returns a list, substituting an empty one for `null`.
    ///
    /// The Yggdrasil session reports absent collections as `null`.
    ///
    /// @param list the list, possibly `null`
    /// @param <T>  the element type
    /// @return the list, or an empty list
    private static <T> List<T> orEmpty(@Nullable List<T> list) {
        return list == null ? Collections.emptyList() : list;
    }
}
