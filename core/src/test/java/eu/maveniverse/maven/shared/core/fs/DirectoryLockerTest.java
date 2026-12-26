/*
 * Copyright (c) 2023-2026 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.shared.core.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.abort;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class DirectoryLockerTest {
    @Test
    void sharedShared(@TempDir Path basedir) throws IOException {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;

        try {
            locker.lockDirectory(basedir, false);
            locker.lockDirectory(basedir, false);
        } finally {
            locker.unlockDirectory(basedir);
            locker.unlockDirectory(basedir);
        }
    }

    @Test
    void exclusiveShared(@TempDir Path basedir) throws IOException {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;

        try {
            locker.lockDirectory(basedir, true);
            assertThrows(IOException.class, () -> locker.lockDirectory(basedir, false));
        } finally {
            locker.unlockDirectory(basedir);
        }
    }

    @Test
    void sharedExclusive(@TempDir Path basedir) throws IOException {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;

        try {
            locker.lockDirectory(basedir, false);
            assertThrows(IOException.class, () -> locker.lockDirectory(basedir, true));
        } finally {
            locker.unlockDirectory(basedir);
        }
    }

    @Test
    void failedSharedKeepsExclusiveLock(@TempDir Path basedir) throws IOException {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;

        try {
            locker.lockDirectory(basedir, true);
            assertThrows(IOException.class, () -> locker.lockDirectory(basedir, false));
            try (FileChannel channel = FileChannel.open(basedir.resolve(".lock"), StandardOpenOption.WRITE)) {
                // lock still held by this JVM
                assertThrows(OverlappingFileLockException.class, channel::tryLock);
            }
        } finally {
            locker.unlockDirectory(basedir);
        }
    }

    @Test
    void failedLockDoesNotPoisonDirectory(@TempDir Path basedir) throws IOException {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;

        Files.createFile(basedir.resolve(".lock"));
        try (FileChannel channel = FileChannel.open(basedir.resolve(".lock"), StandardOpenOption.WRITE);
                FileLock ignored = channel.lock()) {
            assertThrows(IOException.class, () -> locker.lockDirectory(basedir, true));
        }
        locker.lockDirectory(basedir, true);
        locker.unlockDirectory(basedir);
    }

    @Test
    void differentPathRepresentations(@TempDir Path basedir) throws IOException {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;
        Path other = basedir.resolve("x").resolve("..");

        try {
            locker.lockDirectory(basedir, true);
            assertThrows(IOException.class, () -> locker.lockDirectory(other, true));
        } finally {
            locker.unlockDirectory(other);
        }
        locker.lockDirectory(basedir, false);
        locker.lockDirectory(other, false);
        locker.unlockDirectory(basedir);
        locker.unlockDirectory(other);
        assertThrows(IOException.class, () -> locker.unlockDirectory(basedir));
    }

    @Test
    void exclusiveExclusive(@TempDir Path basedir) throws IOException {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;

        try {
            locker.lockDirectory(basedir, true);
            assertThrows(IOException.class, () -> locker.lockDirectory(basedir, true));
        } finally {
            locker.unlockDirectory(basedir);
        }
    }

    @Test
    void failedLockViaSymlinkKeepsLockAgainstOtherProcess(@TempDir Path basedir) throws Exception {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;
        Path directory = Files.createDirectory(basedir.resolve("directory"));
        Path link = symlink(basedir.resolve("link"), directory);

        locker.lockDirectory(directory, true);
        try {
            assertEquals(LOCKED, tryLockInOtherProcess(directory));
            assertThrows(IOException.class, () -> locker.lockDirectory(link, true));
            assertEquals(LOCKED, tryLockInOtherProcess(directory));
        } finally {
            locker.unlockDirectory(directory);
        }
        assertEquals(ACQUIRED, tryLockInOtherProcess(directory));
    }

    @Test
    void sharedSharedViaSymlink(@TempDir Path basedir) throws IOException {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;
        Path directory = Files.createDirectory(basedir.resolve("directory"));
        Path link = symlink(basedir.resolve("link"), directory);

        locker.lockDirectory(directory, false);
        try {
            locker.lockDirectory(link, false);
            locker.unlockDirectory(link);
        } finally {
            locker.unlockDirectory(directory);
        }
        assertThrows(IOException.class, () -> locker.unlockDirectory(directory));
    }

    @Test
    void unlockAfterSymlinkIsRemovedOrRetargeted(@TempDir Path basedir) throws Exception {
        DirectoryLocker locker = DirectoryLocker.INSTANCE;
        Path directory = Files.createDirectory(basedir.resolve("directory"));
        Path other = Files.createDirectory(basedir.resolve("other"));
        Path link = symlink(basedir.resolve("link"), directory);

        locker.lockDirectory(link, true);
        Files.delete(link);
        locker.unlockDirectory(link);
        assertEquals(ACQUIRED, tryLockInOtherProcess(directory));

        symlink(link, directory);
        locker.lockDirectory(link, true);
        Files.delete(link);
        symlink(link, other);
        locker.unlockDirectory(link);
        assertEquals(ACQUIRED, tryLockInOtherProcess(directory));
    }

    private static final int ACQUIRED = 10;
    private static final int LOCKED = 11;

    private static Path symlink(Path link, Path target) {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            return abort("symlinks not supported: " + e);
        }
    }

    private static int tryLockInOtherProcess(Path directory) throws Exception {
        Path testClasses = Paths.get(DirectoryLockerTest.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        return new ProcessBuilder(
                        Paths.get(System.getProperty("java.home"), "bin", "java")
                                .toString(),
                        "-cp",
                        testClasses.toString(),
                        OtherProcess.class.getName(),
                        directory.resolve(".lock").toString())
                .start()
                .waitFor();
    }

    /**
     * Only another process can tell whether the OS level lock is still held.
     */
    public static class OtherProcess {
        public static void main(String[] args) throws IOException {
            int result;
            try (FileChannel channel = FileChannel.open(Paths.get(args[0]), StandardOpenOption.WRITE)) {
                result = channel.tryLock() != null ? ACQUIRED : LOCKED;
            }
            System.exit(result);
        }
    }
}
