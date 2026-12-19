// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryLayout;
import org.jackhuang.hmcl.game.DefaultGameRepositorySnapshot;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/// Headless repository implementation used by the command-line front end.
///
/// This mirrors the minimal repository used by HMCLCore's own tests. It supplies the conventional
/// directory layout and a plain instance wrapper, avoiding the launcher-settings-backed
/// implementation in the `HMCL` module, which requires JavaFX and a settings store.
@NotNullByDefault
public final class CliGameRepository extends DefaultGameRepository {

    /// Creates a repository rooted at the given directory.
    ///
    /// @param baseDirectory the `.minecraft` directory represented by this repository
    public CliGameRepository(Path baseDirectory) {
        super(baseDirectory);
    }

    /// {@inheritDoc}
    @Override
    protected DefaultGameRepositoryLayout createLayout(Path baseDirectory) {
        return new DefaultGameRepositoryLayout(baseDirectory);
    }

    /// {@inheritDoc}
    @Override
    protected DefaultGameInstance createInstance(
            DefaultGameRepositorySnapshot snapshot,
            GameInstanceID id,
            GameInstanceManifest manifest,
            @Nullable Path manifestFile) {
        return new CliGameInstance(snapshot, id, manifest, manifestFile);
    }
}
