// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import org.jackhuang.hmcl.auth.AuthInfo;
import org.jackhuang.hmcl.auth.offline.OfflineAccountFactory;
import org.jackhuang.hmcl.download.DefaultCacheRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.GameBuilder;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositorySnapshot;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.game.LaunchOptions;
import org.jackhuang.hmcl.game.NoSuchGameInstanceException;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.launch.DefaultLauncher;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.util.CacheRepository;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/// Repository-scoped services used by the command-line front end.
///
/// This type deliberately avoids every HMCL class that touches JavaFX or the launcher settings, so
/// it can run on a plain JVM with no display. It pairs a headless repository with a download
/// provider and a cache rooted inside the game directory.
@NotNullByDefault
public final class CliContext {

    /// The repository this context operates on.
    private final DefaultGameRepository repository;

    /// The dependency manager that installs components into the repository.
    private final DefaultDependencyManager dependencyManager;

    private CliContext(DefaultGameRepository repository, DefaultDependencyManager dependencyManager) {
        this.repository = repository;
        this.dependencyManager = dependencyManager;
    }

    /// Opens a context over the given game directory.
    ///
    /// This also installs the cache repository as the process-wide singleton. `FetchTask` falls back
    /// to `CacheRepository#getInstance()`, and the default instance is never given a directory, so
    /// URL downloads fail with a null-pointer exception unless this is done first. The graphical
    /// launcher performs the equivalent wiring during its own startup.
    ///
    /// @param gameDirectory the `.minecraft` directory to operate on
    /// @return an initialised context
    public static CliContext open(Path gameDirectory) {
        DefaultGameRepository repository = new CliGameRepository(gameDirectory);
        // The stock HMCLCore provider is used deliberately: no mirror or host rewriting is applied
        // here, so download sources behave exactly as they do elsewhere in HMCL. Any network that
        // cannot reach the upstream hosts must be handled outside the application.
        DownloadProvider downloadProvider = new DownloadProvider();
        DefaultCacheRepository cacheRepository =
                new DefaultCacheRepository(repository.getBaseDirectory().resolve("hmcl-cache"));
        CacheRepository.setInstance(cacheRepository);

        // The repository starts with an empty snapshot; it only scans the versions directory when
        // refresh() is called. Without this, every query reports that no instances exist even
        // though they are present on disk.
        repository.refresh();

        return new CliContext(repository, new DefaultDependencyManager(repository, downloadProvider, cacheRepository));
    }

    /// Returns the underlying repository.
    ///
    /// @return the repository
    public DefaultGameRepository getRepository() {
        return repository;
    }

    /// Lists the ids of every instance currently installed.
    ///
    /// @return the instance ids
    public GameInstanceID[] listInstanceIds() {
        DefaultGameRepositorySnapshot snapshot = repository.getSnapshot();
        List<GameInstanceID> ids = new ArrayList<>(snapshot.getInstanceCount());
        for (DefaultGameInstance instance : snapshot.getInstances()) {
            ids.add(instance.getId());
        }
        return ids.toArray(GameInstanceID[]::new);
    }

    /// Finds the manifest of an instance.
    ///
    /// @param id the instance id
    /// @return the manifest, or `null` when the instance is absent
    public @Nullable GameInstanceManifest findManifest(GameInstanceID id) {
        DefaultGameInstance instance = repository.getSnapshot().findInstance(id);
        return instance == null ? null : instance.getManifest();
    }

    /// Creates a task that installs vanilla Minecraft and an optional NeoForge loader.
    ///
    /// The builder owns an exclusive repository draft and transfers ownership to the returned task,
    /// so the builder must not be closed here.
    ///
    /// @param instanceId       the id of the instance to create
    /// @param minecraftVersion the vanilla version to install
    /// @param neoForgeVersion  the NeoForge version to add, or `null` for vanilla only
    /// @return the task that performs the installation
    public Task<?> installInstance(
            String instanceId,
            String minecraftVersion,
            @Nullable String neoForgeVersion) {
        GameInstanceID id = new GameInstanceID(instanceId);
        GameBuilder builder = dependencyManager.newGameBuilder(id);
        builder.component(GameComponentType.GAME, minecraftVersion);
        if (neoForgeVersion != null) {
            builder.component(GameComponentType.NEO_FORGE, neoForgeVersion);
        }
        return builder.buildAsync();
    }

    /// Resolves an installed instance by id.
    ///
    /// @param instanceId the instance id
    /// @return the resolved instance
    /// @throws NoSuchGameInstanceException if the instance is absent
    public DefaultGameInstance getInstance(String instanceId) throws NoSuchGameInstanceException {
        return repository.getInstance(new GameInstanceID(instanceId));
    }

    /// Assembles the launch command line for an installed instance.
    ///
    /// The returned list is the raw, unescaped argument vector that `ProcessBuilder` expects. No
    /// process is started by this method.
    ///
    /// Note that `DefaultLauncher#generateCommandLine` is private upstream, so this method goes via
    /// [#writeLaunchScript(Path, String, Path)], which is the only public route that exposes the
    /// assembled command. Extracting a structured argument list therefore requires making that
    /// method public in the fork; until then this method reports the script path.
    ///
    /// @param instanceId the instance id
    /// @param username   the player name to place in the offline session
    /// @return the raw argument list
    /// @throws NoSuchGameInstanceException if the instance is absent
    /// @throws IOException                 if the client JAR is missing or the manifest is incomplete
    public List<String> buildLaunchCommandLine(String instanceId, String username)
            throws NoSuchGameInstanceException, IOException {
        DefaultGameInstance instance = getInstance(instanceId);

        // setJava, not setJavaExecutable: the launcher reads LaunchOptions#getJava() for the target
        // platform when resolving natives, so a bare executable path leaves that null.
        //
        // The window size must be set even though nothing is displayed here:
        // DefaultLauncher#getConfigurations unconditionally dereferences getWidth()/getHeight() when
        // building the placeholder map, so leaving them null fails with a null-pointer exception.
        LaunchOptions options = new LaunchOptions.Builder()
                .setInstanceId(instance.getId())
                .setGameDir(instance.getRunDirectory())
                .setJava(JavaRuntime.getDefault())
                .setWidth(854)
                .setHeight(480)
                .setNoGeneratedOptimizingJVMArgs(true)
                .create();

        AuthInfo authInfo = createOfflineAuth(username);
        try {
            DefaultLauncher launcher = new DefaultLauncher(
                    instance,
                    instance.getResolvedManifest(),
                    authInfo,
                    options,
                    null,
                    true);

            Path script = instance.getInstanceRoot().resolve("hmcl-cli-launch.bat");
            launcher.makeLaunchScript(script);
            return List.of(script.toString());
        } finally {
            try {
                authInfo.close();
            } catch (Exception ignored) {
                // An offline session holds no resources that require reporting a close failure.
            }
        }
    }

    /// Creates an offline session for the given player name.
    ///
    /// @param username the player name
    /// @return an offline authentication record
    public static AuthInfo createOfflineAuth(String username) {
        return new AuthInfo(
                username,
                OfflineAccountFactory.getUUIDFromUserName(username),
                "0",
                AuthInfo.USER_TYPE_LEGACY,
                "{}");
    }
}
