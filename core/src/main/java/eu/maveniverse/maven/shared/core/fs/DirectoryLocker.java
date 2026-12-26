/*
 * Copyright (c) 2023-2026 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.shared.core.fs;

import static java.util.Objects.requireNonNull;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;

public final class DirectoryLocker {
    public static final DirectoryLocker INSTANCE = new DirectoryLocker();

    private final HashMap<Path, FileChannel> fileChannels = new HashMap<>();
    private final HashMap<Path, FileLock> fileLocks = new HashMap<>();
    private final HashMap<Path, Integer> references = new HashMap<>();
    // path as given by caller to real path at locking time: symlink may be gone or changed when unlocking
    // ponytail: one real path per alias; re-locking a retargeted symlink forgets the previous one
    private final HashMap<Path, Path> aliases = new HashMap<>();

    private DirectoryLocker() {}

    public synchronized void lockDirectory(Path directory, boolean exclusiveAccess) throws IOException {
        requireNonNull(directory, "directory");
        Path alias = directory.toAbsolutePath();
        // must be real path: same directory reached via other path (symlink) would open and close another channel,
        // and on POSIX closing ANY channel of the file drops all the locks this JVM holds on it
        directory = FileUtils.canonicalPath(directory);

        Path lockFile = directory.resolve(".lock");
        if (!Files.isRegularFile(lockFile)) {
            try {
                Files.createFile(lockFile);
            } catch (FileAlreadyExistsException e) {
                // ignore
            }
        }
        FileLock lock = fileLocks.get(directory);
        if (lock != null) {
            // already locked by this JVM: only shared access may be shared
            if (exclusiveAccess || !lock.isShared()) {
                throw new IOException("Failed to gain " + (exclusiveAccess ? "exclusive" : "shared")
                        + " access to storage: " + directory);
            }
        } else {
            FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
            try {
                lock = channel.tryLock(0, Long.MAX_VALUE, !exclusiveAccess);
            } catch (OverlappingFileLockException e) {
                // locked by some other channel in this JVM
                lock = null;
            } catch (IOException | RuntimeException e) {
                channel.close();
                throw e;
            }
            if (lock == null || lock.isShared() == exclusiveAccess) {
                if (lock != null) {
                    lock.release();
                }
                channel.close();
                throw new IOException("Failed to gain " + (exclusiveAccess ? "exclusive" : "shared")
                        + " access to storage: " + directory);
            }
            fileChannels.put(directory, channel);
            fileLocks.put(directory, lock);
        }
        references.merge(directory, 1, Integer::sum);
        aliases.put(alias, directory);
    }

    public synchronized void unlockDirectory(Path directory) throws IOException {
        requireNonNull(directory, "directory");
        Path locked = aliases.get(directory.toAbsolutePath());
        directory = locked != null ? locked : FileUtils.canonicalPath(directory);
        Integer refs = references.get(directory);
        if (refs == null) {
            throw new IOException("Directory was not locked: " + directory);
        }
        if (refs > 1) {
            references.put(directory, refs - 1);
            return;
        }
        references.remove(directory);
        aliases.values().removeIf(directory::equals);
        try {
            fileLocks.remove(directory).close();
        } catch (IOException e) {
            // ignore
        }
        try {
            fileChannels.remove(directory).close();
        } catch (IOException e) {
            // ignore
        }
    }
}
