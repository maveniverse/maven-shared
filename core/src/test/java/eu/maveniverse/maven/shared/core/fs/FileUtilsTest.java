/*
 * Copyright (c) 2023-2026 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.shared.core.fs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class FileUtilsTest {
    @Test
    void javaHome() throws IOException {
        Path path = FileUtils.discoverCanonicalDirectoryFromSystemProperty("java.home", null);
        assertNotNull(path);
    }

    @Test
    void canonicalPathOfRelativeNonExistent() {
        Path path = FileUtils.canonicalPath(Paths.get("does-not-exist"));
        assertEquals(FileUtils.discoverUserCurrentWorkingDirectory().resolve("does-not-exist"), path);
    }

    @Test
    void collocatedTempFileRemovedWhenMoveFails(@TempDir Path basedir) throws IOException {
        // target is a non-empty directory: move over it fails
        Path target = basedir.resolve("target");
        Files.createDirectories(target.resolve("child"));
        Path[] temp = new Path[1];
        assertThrows(IOException.class, () -> {
            try (FileUtils.CollocatedTempFile tempFile = FileUtils.newCollocatedTempFile(target)) {
                temp[0] = tempFile.getPath();
                Files.write(temp[0], new byte[] {1});
                tempFile.move();
            }
        });
        assertFalse(Files.exists(temp[0]));
    }

    @Test
    void canonicalPathRemovesDotDotBelowNonExistent(@TempDir Path basedir) throws IOException {
        Path real = basedir.toRealPath();
        assertEquals(real.resolve("b"), FileUtils.canonicalPath(basedir.resolve("nope/../b")));
        assertEquals(real.resolve("b"), FileUtils.canonicalPath(basedir.resolve("nope/nope/../../b")));
    }

    @Test
    void canonicalPathResolvesSymlinkBehindDotDot(@TempDir Path basedir) throws IOException {
        Path directory = Files.createDirectory(basedir.resolve("directory"));
        symlink(basedir.resolve("link"), directory);
        assertEquals(directory.toRealPath(), FileUtils.canonicalPath(basedir.resolve("nope/../link")));
        assertEquals(
                directory.toRealPath().resolve("b"),
                FileUtils.canonicalPath(basedir.resolve("nope/../link/nope/../b")));
    }

    @Test
    void collocatedTempFileCloseIsIdempotent(@TempDir Path basedir) throws IOException {
        Path target = basedir.resolve("target");
        FileUtils.CollocatedTempFile tempFile = FileUtils.newCollocatedTempFile(target);
        Files.write(tempFile.getPath(), new byte[] {1});
        tempFile.move();
        tempFile.close();
        tempFile.close();
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(target));
    }

    @Test
    void copyOrLinkFallsBackToCopy(@TempDir Path basedir) throws IOException {
        // directories cannot be hard-linked: portable way to make link fail while mayLink says "yes"
        Path src = Files.createDirectory(basedir.resolve("src"));
        Path dst = basedir.resolve("dst");
        assertTrue(FileUtils.mayLink(src, dst));
        assertThrows(IOException.class, () -> FileUtils.link(src, dst));
        FileUtils.copyOrLink(src, dst, true);
        assertTrue(Files.isDirectory(dst));
    }

    @Test
    void copyOrLinkDoesNotOverwrite(@TempDir Path basedir) throws IOException {
        Path src = Files.write(basedir.resolve("src"), new byte[] {1});
        Path dst = Files.write(basedir.resolve("dst"), new byte[] {2});
        assertThrows(FileAlreadyExistsException.class, () -> FileUtils.copyOrLink(src, dst, true));
        assertArrayEquals(new byte[] {2}, Files.readAllBytes(dst));
    }

    @Test
    void copyRecursivelyFollowsSymlinks(@TempDir Path basedir) throws IOException {
        Path real = Files.createDirectory(basedir.resolve("real"));
        Files.write(real.resolve("file"), new byte[] {1});
        Path src = Files.createDirectory(basedir.resolve("src"));
        symlink(src.resolve("dirLink"), real);
        symlink(src.resolve("fileLink"), real.resolve("file"));

        Path dst = basedir.resolve("dst");
        FileUtils.copyRecursively(src, dst, p -> true, false);

        assertFalse(Files.isSymbolicLink(dst.resolve("dirLink")));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(dst.resolve("dirLink/file")));
        assertFalse(Files.isSymbolicLink(dst.resolve("fileLink")));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(dst.resolve("fileLink")));
    }

    @Test
    void copyRecursivelyIntoOwnSubdirectory(@TempDir Path basedir) throws IOException {
        Files.write(basedir.resolve("file"), new byte[] {1});
        Path dst = Files.createDirectory(basedir.resolve("sub")).resolve("dst");
        FileUtils.copyRecursively(basedir, dst, p -> true, false);
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(dst.resolve("file")));
        assertFalse(Files.exists(dst.resolve("sub/dst")));
    }

    @Test
    void copyRecursivelyRejectsSymlinkIntoTarget(@TempDir Path basedir) throws IOException {
        Path src = basedir.resolve("src");
        Path dst = basedir.resolve("dst");
        Files.createDirectories(src.resolve("sub"));
        Files.createDirectories(dst.resolve("sub"));
        symlink(src.resolve("sub/link"), dst.resolve("sub"));

        assertThrows(FileSystemLoopException.class, () -> FileUtils.copyRecursively(src, dst, p -> true, true));
        assertFalse(Files.exists(dst.resolve("sub/link")));
    }

    @Test
    void copyRecursivelyIntoParentDirectory(@TempDir Path basedir) throws IOException {
        Path src = basedir.resolve("src");
        Files.createDirectories(src.resolve("sub"));
        Files.write(src.resolve("sub/file"), new byte[] {1});

        FileUtils.copyRecursively(src, basedir, p -> true, false);
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(basedir.resolve("sub/file")));
    }

    @Test
    void writeFileKeepsPermissions(@TempDir Path basedir) throws IOException {
        assumeTrue(Files.getFileAttributeView(basedir, PosixFileAttributeView.class) != null, "POSIX only");
        Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rw-------");
        Path target = Files.write(basedir.resolve("target"), new byte[] {1});
        Files.setPosixFilePermissions(target, ownerOnly);

        FileUtils.writeFileWithBackup(target, p -> Files.write(p, new byte[] {2}));

        assertArrayEquals(new byte[] {2}, Files.readAllBytes(target));
        assertEquals(ownerOnly, Files.getPosixFilePermissions(target));
        assertEquals(ownerOnly, Files.getPosixFilePermissions(basedir.resolve("target.bak")));
    }

    private static Path symlink(Path link, Path target) {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            return abort("symlinks not supported: " + e);
        }
    }
}
