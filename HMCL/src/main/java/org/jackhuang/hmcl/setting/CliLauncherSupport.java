// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.setting;

import javafx.application.Platform;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorArtifactProvider;
import org.jackhuang.hmcl.auth.authlibinjector.AuthlibInjectorExtractor;
import org.jackhuang.hmcl.auth.authlibinjector.SimpleAuthlibInjectorArtifactProvider;
import org.jackhuang.hmcl.java.JavaManager;
import org.jackhuang.hmcl.util.io.JarUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/// Brings the launcher's runtime up to the state its command-line commands need.
///
/// The graphical launcher performs this work during its own startup, which a command-line
/// invocation never reaches. Three steps are required, and each one fails in a way that does not
/// explain itself if skipped:
///
/// - The JavaFX toolkit must be running before any launcher state is touched, because that state
///   uses observable collections and dispatches through `Platform.runLater`.
/// - [SettingsManager] must load before [Accounts], because the account stores live in the former
///   and the latter reads them while initializing.
/// - The work must run on the JavaFX application thread, because loading the account code pulls in
///   `org.jackhuang.hmcl.ui.FXUtils`, whose static initializer calls `Platform.getPreferences()`.
///
/// No window is created, so no display is required.
@NotNullByDefault
public final class CliLauncherSupport {

    /// Whether this class has already loaded the launcher settings.
    ///
    /// Tracked here because [SettingsManager#init()] is not idempotent and exposes no way to ask
    /// whether it has run. Only read and written on the JavaFX application thread.
    private static boolean settingsLoaded;

    /// Whether this class has already loaded the launcher accounts.
    ///
    /// [Accounts#init()] throws when called twice and exposes no way to ask whether it has run.
    /// Only read and written on the JavaFX application thread.
    private static boolean accountsLoaded;

    /// System property naming an authlib-injector jar to use instead of the bundled one.
    ///
    /// Mirrors the property [Accounts] reads, so that an override applies to both.
    private static final String AUTHLIB_INJECTOR_LOCATION_PROPERTY = "hmcl.authlibinjector.location";

    /// Jar manifest attribute carrying the bundled authlib-injector version.
    ///
    /// Mirrors the attribute [Accounts] reads, so that both resolve the same artifact.
    private static final String AUTHLIB_INJECTOR_VERSION_ATTRIBUTE = "hmcl.authlib-injector.version";

    /// Prevents instantiation.
    private CliLauncherSupport() {
    }

    /// Starts the JavaFX toolkit when it is not running yet.
    public static void startJavaFxToolkit() {
        try {
            Platform.startup(() -> {
            });
        } catch (IllegalStateException ignored) {
            // The toolkit is already running, which is the state this method exists to reach.
        }
    }

    /// Loads the launcher settings when they are not loaded yet.
    ///
    /// Safe to call repeatedly: a command that verifies before it acts loads the settings once and
    /// then performs its own work, and [SettingsManager#init()] rejects a second call.
    ///
    /// Must run on the JavaFX application thread.
    ///
    /// @throws IOException           if the settings cannot be read
    /// @throws IllegalStateException if something other than this class already loaded the settings
    public static void loadSettings() throws IOException {
        if (settingsLoaded) {
            return;
        }
        SettingsManager.init();
        settingsLoaded = true;
    }

    /// Loads the launcher accounts when they are not loaded yet.
    ///
    /// Safe to call repeatedly, for the same reason as [#loadSettings()]. Loading the accounts
    /// requires the settings to be loaded first.
    ///
    /// Must run on the JavaFX application thread.
    ///
    /// @throws IllegalStateException if something other than this class already loaded the accounts
    public static void loadAccounts() {
        if (accountsLoaded) {
            return;
        }
        Accounts.init();
        accountsLoaded = true;
    }

    /// Populates the list of installed Java runtimes when it is still empty.
    ///
    /// The launcher fills this list from a background thread during its own startup
    /// (`Controllers.initialize`). Nothing does that for a command-line invocation, and every lookup
    /// in [JavaManager] blocks on a latch that only that startup releases, so without this call any
    /// attempt to resolve a Java runtime waits forever rather than reporting that none was found.
    ///
    /// The search reads the filesystem and writes a cache file under the user home. It never
    /// downloads anything.
    ///
    /// Must run on the JavaFX application thread, because the search finishes by publishing its
    /// result to a JavaFX property.
    public static void searchJavaRuntimes() {
        if (!JavaManager.isInitialized()) {
            JavaManager.initialize();
        }
    }

    /// Locates the authlib-injector artifact the launcher injects into a launched game.
    ///
    /// Mirrors the resolution [Accounts] performs, reading the same property and manifest attribute
    /// so that an override applies to both. The extractor unpacks the copy bundled inside the
    /// launcher jar; it never downloads anything.
    ///
    /// @return the artifact provider
    /// @throws IllegalStateException if the launcher carries no authlib-injector version
    public static AuthlibInjectorArtifactProvider authlibInjectorArtifact() {
        @Nullable String location = System.getProperty(AUTHLIB_INJECTOR_LOCATION_PROPERTY);
        if (location != null) {
            return new SimpleAuthlibInjectorArtifactProvider(Path.of(location));
        }

        @Nullable String version = JarUtils.getAttribute(AUTHLIB_INJECTOR_VERSION_ATTRIBUTE, null);
        if (version == null) {
            throw new IllegalStateException("Missing " + AUTHLIB_INJECTOR_VERSION_ATTRIBUTE);
        }

        String fileName = "authlib-injector-" + version + ".jar";
        return new AuthlibInjectorExtractor(
                CliLauncherSupport.class.getResource("/assets/" + fileName),
                Metadata.DEPENDENCIES_DIRECTORY.resolve("universal").resolve(fileName));
    }

    /// Starts the toolkit, then runs an action on the JavaFX application thread and waits for it.
    ///
    /// @param action the action to run
    /// @param <T>    the result type
    /// @return the action's result
    /// @throws Exception the failure the action reported
    public static <T> T onFxThread(Callable<T> action) throws Exception {
        startJavaFxToolkit();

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
}
