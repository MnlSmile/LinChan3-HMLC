// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.glavo.uuid.UUIDs;
import org.jackhuang.hmcl.auth.Account;
import org.jackhuang.hmcl.auth.AuthInfo;
import org.jackhuang.hmcl.auth.CredentialExpiredException;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorArtifactInfo;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorServer;
import org.jackhuang.hmcl.auth.yggdrasil.YggdrasilAccount;
import org.jackhuang.hmcl.cli.CliLaunchService;
import org.jackhuang.hmcl.download.game.GameLibrariesTask;
import org.jackhuang.hmcl.java.JavaManager;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.launch.DefaultLauncher;
import org.jackhuang.hmcl.setting.Accounts;
import org.jackhuang.hmcl.setting.CliLauncherSupport;
import org.jackhuang.hmcl.setting.GameDirectory;
import org.jackhuang.hmcl.setting.GameDirectoryID;
import org.jackhuang.hmcl.setting.GameSettings;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.NativePatcher;
import org.jackhuang.hmcl.util.PortablePath;
import org.jackhuang.hmcl.util.gson.JsonUtils;
import org.jackhuang.hmcl.util.platform.ManagedProcess;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/// Implements the command-line launch commands against the launcher's own instance handling.
///
/// Using the launcher's repository and instance types is what makes per-instance settings apply:
/// memory, JVM options, window size, the run directory, and the rest come from the instance's
/// settings file and its preset chain. A bare HMCLCore repository would silently ignore all of it.
///
/// Nothing here downloads. The graphical launcher offers to fetch a missing Java runtime and to
/// repair missing game files; a command-line caller cannot answer those prompts, so this
/// implementation reports the problem instead and leaves the decision to the caller.
@NotNullByDefault
public final class CliLaunch implements CliLaunchService {

    /// Creates a service that launches instances on behalf of the command line.
    public CliLaunch() {
    }

    /// {@inheritDoc}
    @Override
    public Path writeScript(LaunchRequest request, Path target) throws Exception {
        return CliLauncherSupport.onFxThread(() -> {
            DefaultLauncher launcher = prepare(request, true);
            launcher.makeLaunchScript(target);
            return target;
        });
    }

    /// {@inheritDoc}
    ///
    /// The game is started with inherited standard input and output, so it keeps the console after
    /// this process exits. No monitor threads are started, which is what allows the caller to return
    /// immediately.
    @Override
    public long launch(LaunchRequest request) throws Exception {
        return CliLauncherSupport.onFxThread(() -> {
            DefaultLauncher launcher = prepare(request, false);
            ManagedProcess process = launcher.launch();
            return process.getProcess().pid();
        });
    }

    /// {@inheritDoc}
    @Override
    public VerificationReport verify(LaunchRequest request) throws Exception {
        return CliLauncherSupport.onFxThread(() -> verifyOnFxThread(request));
    }

    /// Resolves everything a launch needs and builds the launcher. Must run on the FX thread.
    ///
    /// @param request          the launch inputs
    /// @param makeLaunchScript whether the launcher will write a script rather than start a process
    /// @return the prepared launcher
    private static DefaultLauncher prepare(LaunchRequest request, boolean makeLaunchScript) throws Exception {
        CliLauncherSupport.loadSettings();
        CliLauncherSupport.loadAccounts();

        HMCLGameRepository repository = openRepository(request.gameDir());
        HMCLGameInstance instance = openInstance(repository, request.instanceId());

        JavaRuntime java = resolveJava(request, instance);
        @Nullable CliLaunchService.ExternalSession session = request.session();
        AuthInfo authInfo = session != null ? resolveSession(session) : resolveAccount(request.accountKey());

        GameSettings.Effective settings = instance.getEffectiveSettings();
        List<String> javaArguments = new ArrayList<>(0);
        GameInstanceManifest manifest = NativePatcher.patchNative(
                instance, instance.getResolvedManifest(), java, settings, javaArguments);

        LaunchOptions options = instance.getLaunchOptions(
                java,
                java.getBinary(),
                repository.getBaseDirectory(),
                new ArrayList<>(0),
                javaArguments,
                makeLaunchScript).create();

        return new DefaultLauncher(instance, manifest, authInfo, options, null, false);
    }

    /// Reports the state of every prerequisite. Must run on the FX thread.
    ///
    /// @param request the launch inputs
    /// @return what was checked and what is missing
    private static VerificationReport verifyOnFxThread(LaunchRequest request) throws Exception {
        CliLauncherSupport.loadSettings();

        HMCLGameRepository repository = openRepository(request.gameDir());
        HMCLGameInstance instance = openInstance(repository, request.instanceId());
        List<String> details = new ArrayList<>(0);
        List<String> problems = new ArrayList<>(0);

        try {
            JavaRuntime java = resolveJava(request, instance);
            details.add("java: " + java.getBinary());
        } catch (Exception e) {
            details.add("java: " + e.getMessage());
            problems.add(details.get(details.size() - 1));
        }

        Path jar = instance.getInstanceJarFile();
        if (Files.isRegularFile(jar)) {
            details.add("client jar: " + jar);
        } else {
            details.add("client jar: missing " + jar);
            problems.add(details.get(details.size() - 1));
        }

        GameInstanceManifest manifest = instance.getResolvedManifest();

        int librariesChecked = 0;
        int librariesMissing = 0;
        for (Library library : manifest.getLibraries()) {
            if (!library.appliesToCurrentEnvironment()) {
                continue;
            }
            librariesChecked++;
            if (GameLibrariesTask.shouldDownloadLibrary(repository, manifest, library, true)) {
                librariesMissing++;
            }
        }
        details.add("libraries: " + (librariesChecked - librariesMissing) + "/" + librariesChecked + " present");
        if (librariesMissing > 0) {
            problems.add("libraries: " + librariesMissing + " missing or failing their checksum");
        }

        if (manifest.getAssetIndex() == null) {
            details.add("assets: no asset index declared");
            problems.add(details.get(details.size() - 1));
        } else {
            String assetId = manifest.getAssetIndex().getId();
            Path indexFile = repository.getLayout().getAssetIndexFile(assetId);
            if (!Files.isRegularFile(indexFile)) {
                details.add("assets: index file missing " + indexFile);
                problems.add(details.get(details.size() - 1));
            } else {
                AssetIndex index = JsonUtils.fromNonNullJson(Files.readString(indexFile), AssetIndex.class);
                int total = index.getObjects().size();
                int missing = 0;
                for (AssetObject object : index.getObjects().values()) {
                    if (!Files.isRegularFile(repository.getLayout().getAssetObject(object))) {
                        missing++;
                    }
                }
                details.add("assets: " + (total - missing) + "/" + total + " objects present");
                if (missing > 0) {
                    problems.add("assets: " + missing + " objects missing");
                }
            }
        }

        return new VerificationReport(details, problems);
    }

    /// Opens a repository for a game directory path.
    ///
    /// The directory is wrapped in a transient [GameDirectory] rather than being registered in the
    /// launcher's directory list, so verifying or launching does not modify the user's configuration.
    ///
    /// @param gameDir the game directory path
    /// @return the opened repository
    private static HMCLGameRepository openRepository(String gameDir) {
        GameDirectory directory = new GameDirectory(
                new GameDirectoryID(UUID.randomUUID()),
                null,
                PortablePath.fromPath(Path.of(gameDir).toAbsolutePath().normalize()));
        HMCLGameRepository repository = new HMCLGameRepository(directory);
        repository.refresh();
        return repository;
    }

    /// Resolves an instance by id.
    ///
    /// @param repository the repository to read from
    /// @param instanceId the instance directory name
    /// @return the resolved instance
    /// @throws IOException if the instance is absent or is not a launcher instance
    private static HMCLGameInstance openInstance(HMCLGameRepository repository, String instanceId) throws IOException {
        DefaultGameInstance instance;
        try {
            instance = repository.getInstance(new GameInstanceID(instanceId));
        } catch (NoSuchGameInstanceException e) {
            throw new IOException("No such instance: " + instanceId, e);
        }
        if (!(instance instanceof HMCLGameInstance hmclInstance)) {
            throw new IOException("Instance is not managed by this launcher: " + instanceId);
        }
        return hmclInstance;
    }

    /// Resolves the Java runtime for an instance.
    ///
    /// Never downloads: [JavaManager#getAllJava()] and the settings lookup only consider runtimes
    /// that are already installed.
    ///
    /// @param request  the launch inputs, which may name an explicit executable
    /// @param instance the instance being launched
    /// @return the resolved runtime
    /// @throws IOException if no usable runtime is available
    private static JavaRuntime resolveJava(LaunchRequest request, HMCLGameInstance instance) throws IOException {
        // Must happen before any JavaManager lookup, which otherwise blocks forever.
        CliLauncherSupport.searchJavaRuntimes();

        if (request.javaOverride() != null) {
            try {
                return JavaManager.getJava(request.javaOverride());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while inspecting " + request.javaOverride(), e);
            }
        }

        JavaRuntime java;
        try {
            java = instance.getEffectiveSettings()
                    .getJava(instance.getVersion(), instance.getResolvedManifest());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while searching for a Java runtime", e);
        }

        if (java == null) {
            throw new IOException("no suitable Java runtime was found; install one, select it in the"
                    + " launcher, or pass --java. This command never downloads Java.");
        }
        return java;
    }

    /// Resolves the account to launch with.
    ///
    /// The account is logged in here, which refreshes its session when the stored token has aged
    /// out. A session that cannot be refreshed without a password is reported rather than handed to
    /// an interactive prompt.
    ///
    /// @param key an account id, login name, or profile name, or `null` for the selected account
    /// @return the authenticated session
    /// @throws IOException if no matching account exists or its session cannot be obtained
    private static AuthInfo resolveAccount(@Nullable String key) throws IOException {
        Account account;
        if (key == null) {
            account = Accounts.getSelectedAccount();
            if (account == null) {
                throw new IOException("no account is selected; pass --account or select one in the launcher");
            }
        } else {
            account = null;
            for (Account candidate : Accounts.getAccounts()) {
                if (matches(candidate, key)) {
                    account = candidate;
                    break;
                }
            }
            if (account == null) {
                throw new IOException("no account matches: " + key);
            }
        }

        try {
            return account.logIn();
        } catch (CredentialExpiredException e) {
            throw new IOException("the session for " + account.getProfileName()
                    + " has expired and cannot be renewed without signing in again", e);
        } catch (Exception e) {
            throw new IOException("could not sign in as " + account.getProfileName() + ": " + e, e);
        }
    }

    /// Builds the session the caller supplied, together with the arguments that point the game at
    /// the server the token belongs to.
    ///
    /// Nothing is authenticated or refreshed here. The caller owns the credential and stated who it
    /// belongs to, so the launcher only has to hand it to the game unchanged.
    ///
    /// @param session the caller-supplied session
    /// @return the session to launch with
    /// @throws IOException if the server metadata, the injector artifact, or the UUID is unusable
    private static AuthInfo resolveSession(CliLaunchService.ExternalSession session) throws IOException {
        UUID uuid;
        try {
            uuid = UUIDs.parse(session.uuid());
        } catch (RuntimeException e) {
            throw new IOException("not a UUID: " + session.uuid(), e);
        }

        AuthlibInjectorServer server = AuthlibInjectorServer.locateServer(session.serverBaseUrl());
        String prefetchedMetadata = server.getMetadataResponse()
                .orElseThrow(() -> new IOException(
                        "the server at " + session.serverBaseUrl() + " returned no metadata"));

        AuthlibInjectorArtifactInfo artifact = CliLauncherSupport.authlibInjectorArtifact().getArtifactInfo();

        return new CliAuthInfo(
                session.username(), uuid, session.accessToken(), prefetchedMetadata, artifact, server);
    }

    /// A caller-supplied session, carrying the arguments that point the game at its server.
    ///
    /// This mirrors the arguments the launcher builds for its own authlib-injector accounts, in
    /// `AuthlibInjectorAccount.AuthlibInjectorAuthInfo`, which is private and so cannot be reused
    /// from here. Those arguments are authlib-injector's interface rather than the launcher's, so
    /// they change only when authlib-injector does.
    ///
    /// No refresh happens: the token is used exactly as given, which is what lets a caller that
    /// issues its own credentials keep track of the token the game is using.
    @NotNullByDefault
    private static final class CliAuthInfo extends AuthInfo {

        /// The server metadata authlib-injector is handed up front, avoiding a lookup at startup.
        private final String prefetchedMetadata;

        /// The authlib-injector jar to inject.
        private final AuthlibInjectorArtifactInfo artifact;

        /// The server the token belongs to.
        private final AuthlibInjectorServer server;

        /// Creates a session.
        ///
        /// @param username           the in-game name the session belongs to
        /// @param uuid               the profile UUID the session belongs to
        /// @param accessToken        the session token
        /// @param prefetchedMetadata the server metadata to hand to authlib-injector
        /// @param artifact           the authlib-injector jar
        /// @param server             the server the token belongs to
        CliAuthInfo(
                String username,
                UUID uuid,
                String accessToken,
                String prefetchedMetadata,
                AuthlibInjectorArtifactInfo artifact,
                AuthlibInjectorServer server) {
            // The user type and properties match what the launcher reports for its own
            // authlib-injector sessions; an external token carries no user properties.
            super(username, uuid, accessToken, USER_TYPE_MSA, "{}");
            this.prefetchedMetadata = prefetchedMetadata;
            this.artifact = artifact;
            this.server = server;
        }

        /// {@inheritDoc}
        @Override
        public Arguments getLaunchArguments(LaunchOptions options) {
            return new Arguments().addJVMArguments(
                    "-javaagent:" + artifact.location() + "=" + server.getUrl(),
                    "-Dauthlibinjector.side=client",
                    "-Dauthlibinjector.yggdrasil.prefetched=" + Base64.getEncoder()
                            .encodeToString(prefetchedMetadata.getBytes(StandardCharsets.UTF_8)));
        }
    }

    /// Returns whether an account is identified by the given key.
    ///
    /// @param account the account to test
    /// @param key     an account id, profile name, or login name
    /// @return whether the key identifies this account
    private static boolean matches(Account account, String key) {
        if (key.equals(account.getAccountID().toString()) || key.equals(account.getProfileName())) {
            return true;
        }
        return account instanceof YggdrasilAccount yggdrasil && key.equals(yggdrasil.getLoginName());
    }
}
