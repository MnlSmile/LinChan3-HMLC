// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.cli;

import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepositorySnapshot;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/// Plain instance wrapper for [#CliGameRepository].
///
/// The only behaviour it adds beyond the base class is returning a copy bound to a replacement
/// snapshot or manifest, which the repository requires when publishing new snapshots.
@NotNullByDefault
public final class CliGameInstance extends DefaultGameInstance {

    /// Creates an instance bound to a snapshot.
    ///
    /// @param snapshot     the owning snapshot
    /// @param id           the instance id
    /// @param manifest     the stored manifest
    /// @param manifestFile the non-conventional manifest path, or `null` for the layout default
    CliGameInstance(
            DefaultGameRepositorySnapshot snapshot,
            GameInstanceID id,
            GameInstanceManifest manifest,
            @Nullable Path manifestFile) {
        super(snapshot, id, manifest, manifestFile);
    }

    /// Creates an instance that may reuse stable path and version state from a prior member.
    ///
    /// @param snapshot     the owning snapshot
    /// @param id           the instance id
    /// @param manifest     the stored manifest
    /// @param shareSession the prior snapshot member whose cached state may be reused
    private CliGameInstance(
            DefaultGameRepositorySnapshot snapshot,
            GameInstanceID id,
            GameInstanceManifest manifest,
            CliGameInstance shareSession) {
        super(snapshot, id, manifest, shareSession);
    }

    /// {@inheritDoc}
    @Override
    protected CliGameInstance withNewSnapshot(DefaultGameRepositorySnapshot newSnapshot) {
        return new CliGameInstance(newSnapshot, id, manifest, this);
    }

    /// {@inheritDoc}
    @Override
    protected CliGameInstance withManifest(
            DefaultGameRepositorySnapshot newSnapshot,
            GameInstanceManifest manifest) {
        return new CliGameInstance(newSnapshot, id, manifest, this);
    }
}
