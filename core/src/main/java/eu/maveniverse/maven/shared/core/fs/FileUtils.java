/*
 * Copyright (c) 2023-2026 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
package eu.maveniverse.maven.shared.core.fs;

import static java.util.Objects.requireNonNull;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.FileSystemLoopException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

public final class FileUtils {
    // Logic borrowed from Commons-Lang3: we really need only this, to decide do we "atomic move" or not
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "unknown").startsWith("Windows");

    private FileUtils() {
        // hide constructor
    }

    /**
     * Returns path of some directory set as Java System Property.
     * If property was set, the value is returned as path, otherwise default value, if given, is returned as
     * path. If not set nor default value was given, property is considered mandatory and exception is thrown.
     *
     * @param key The Java System Property key to look for value (and use it if set).
     * @param defValue The default value to use if Java System Property is not set, may be {@code null},
     *                 in which case property is considered mandatory.
     * @return The path discovered, as is.
     * @since 0.2.0
     */
    public static Path discoverPathFromSystemProperty(String key, String defValue) {
        requireNonNull(key, "key");
        String dir = System.getProperty(key);
        if (dir == null) {
            if (defValue == null) {
                throw new IllegalStateException("Mandatory property " + key + " is not set");
            }
            return Paths.get(defValue);
        }
        return Paths.get(dir);
    }

    /**
     * Returns "canonical" (real) path of some directory set as Java System Property.
     * If property was set, the value is resolved against CWD, otherwise default value, if given, is resolved
     * against user $HOME. Finally, if default value was not set, and property was not set either,
     * exception is thrown.
     *
     * @param key The Java System Property key to look for value (and use it if set).
     * @param defValue The default value of basedir if Java System Property is not set, may be {@code null},
     *                 in which case property is considered mandatory.
     * @return The canonical path of directory. It is resolved from CWD and canonicalized if set, or is
     * resolved from HOME if property was not set, but default value was provided.
     * @since 0.2.0
     */
    public static Path discoverCanonicalDirectoryFromSystemProperty(String key, String defValue) {
        requireNonNull(key, "key");
        String dir = System.getProperty(key);
        if (dir == null) {
            if (defValue == null) {
                throw new IllegalStateException("Mandatory property " + key + " is not set");
            }
            return canonicalPath(discoverUserHomeDirectory().resolve(defValue));
        }
        return canonicalPath(discoverUserCurrentWorkingDirectory().resolve(dir));
    }

    /**
     * Returns "normalized" (abs+normalized) path of some directory set as Java System Property.
     * If property was set, the value is resolved against CWD, otherwise default value, if given, is resolved
     * against user $HOME. Finally, if default value was not set, and property was not set either,
     * exception is thrown.
     *
     * @param key The Java System Property key to look for value (and use it if set).
     * @param defValue The default value of basedir if Java System Property is not set, may be {@code null},
     *                 in which case property is considered mandatory.
     * @return The normalized path of directory. It is resolved from CWD and normalized if set, or is
     * resolved from HOME if property was not set, but default value was provided.
     * @since 0.2.0
     */
    public static Path discoverNormalizedDirectoryFromSystemProperty(String key, String defValue) {
        requireNonNull(key, "key");
        String dir = System.getProperty(key);
        if (dir == null) {
            if (defValue == null) {
                throw new IllegalStateException("Mandatory property " + key + " is not set");
            }
            return normalizePath(discoverUserHomeDirectory().resolve(defValue));
        }
        return normalizePath(discoverUserCurrentWorkingDirectory().resolve(dir));
    }

    /**
     * Returns "canonical" (real) path of user current working directory as discovered from Java system properties.
     *
     * @since 0.1.8
     */
    public static Path discoverUserCurrentWorkingDirectory() {
        return canonicalPath(Paths.get(System.getProperty("user.dir")));
    }

    /**
     * Returns "canonical" (real) path of user home as discovered from Java system properties.
     *
     * @since 0.1.7
     */
    public static Path discoverUserHomeDirectory() {
        return canonicalPath(Paths.get(System.getProperty("user.home")));
    }

    /**
     * Returns "canonical" (real) path of passed in non-null path. The path does not have to exist: in that case
     * the existing part of it is made real, while the non-existing part is normalized.
     *
     * @param path The path to canonicalize, must not be null.
     * @return The canonicalized path.
     * @since 0.1.7
     */
    public static Path canonicalPath(Path path) {
        requireNonNull(path, "path");
        try {
            return path.toRealPath();
        } catch (IOException e) {
            Path absolute = path.toAbsolutePath();
            Path parent = absolute.getParent();
            if (parent == null) {
                return absolute;
            }
            Path resolved =
                    canonicalPath(parent).resolve(absolute.getFileName()).normalize();
            // if anything changed, it may exist now (ie. "nonexistent/../symlink")
            return resolved.equals(absolute) ? resolved : canonicalPath(resolved);
        }
    }

    /**
     * Returns "normalized" (absolute and normalized) path of passed in non-null path.
     *
     * @param path The path to normalize, must not be null.
     * @return The normalized path.
     * @since 0.2.0
     */
    public static Path normalizePath(Path path) {
        requireNonNull(path, "path");
        return path.toAbsolutePath().normalize();
    }

    /**
     * A temporary file, that is removed when closed.
     */
    public interface TempFile extends Closeable {
        /**
         * Returns the path of the created temp file.
         */
        Path getPath();
    }

    /**
     * A collocated temporary file, that resides next to a "target" file, and is removed when closed.
     */
    public interface CollocatedTempFile extends TempFile {
        /**
         * Upon close, atomically moves temp file to target file it is collocated with overwriting target (if exists).
         * Note: on Windows the move is not atomic, the temp file contents are copied over the target file.
         * Invocation of this method merely signals that caller ultimately wants temp file to replace the target
         * file, but when this method returns, the move operation did not yet happen, it will happen when this
         * instance is closed.
         * <p>
         * Invoking this method <em>without writing to temp file</em> {@link #getPath()} (thus, not creating a temp
         * file to be moved) is considered a bug, a mistake of the caller. Caller of this method should ensure
         * that this method is invoked ONLY when the temp file is created and moving it to its final place is
         * required.
         */
        void move() throws IOException;
    }

    /**
     * Creates a {@link TempFile} instance and backing temporary file on file system. It will be located in the default
     * temporary-file directory. Returned instance should be handled in try-with-resource construct and created
     * temp file is removed (if exists) when returned instance is closed.
     * <p>
     * This method uses {@link Files#createTempFile(String, String, java.nio.file.attribute.FileAttribute[])} to create
     * the temporary file on file system.
     */
    public static TempFile newTempFile() throws IOException {
        return newTempFile(normalizePath(Paths.get(System.getProperty("java.io.tmpdir"))));
    }

    /**
     * Creates a {@link TempFile} instance and backing temporary file on file system. It will be located in the default
     * temporary-file directory. Returned instance should be handled in try-with-resource construct and created
     * temp file is removed (if exists) when returned instance is closed.
     * <p>
     * This method uses {@link Files#createTempFile(Path, String, String, java.nio.file.attribute.FileAttribute[])} to create
     * the temporary file on file system.
     *
     * @since 0.2.0
     */
    public static TempFile newTempFile(Path tempDirectory) throws IOException {
        return newTempFile(tempDirectory, null);
    }

    /**
     * Creates a {@link TempFile} instance and backing temporary file on file system. It will be located in the default
     * temporary-file directory. Returned instance should be handled in try-with-resource construct and created
     * temp file is removed (if exists) when returned instance is closed.
     * <p>
     * This method uses {@link Files#createTempFile(Path, String, String, java.nio.file.attribute.FileAttribute[])} to create
     * the temporary file on file system.
     *
     * @since 0.2.2
     */
    public static TempFile newTempFile(Path tempDirectory, String suffix) throws IOException {
        Files.createDirectories(tempDirectory);
        Path tempFile = Files.createTempFile(tempDirectory, "mvnvrs", suffix);
        return new TempFile() {
            @Override
            public Path getPath() {
                return tempFile;
            }

            @Override
            public void close() throws IOException {
                Files.deleteIfExists(tempFile);
            }
        };
    }

    /**
     * Creates a {@link CollocatedTempFile} instance for given file without backing file. The path will be located in
     * same directory where given file is, and will reuse its name for generated (randomized) name. Returned instance
     * should be handled in try-with-resource and created temp path is removed (if exists) when returned instance is
     * closed. The {@link CollocatedTempFile#move()} makes possible to atomically replace passed in file with the
     * processed content written into a file backing the {@link CollocatedTempFile} instance.
     * <p>
     * The {@code file} nor it's parent directories have to exist. The parent directories are created if needed.
     * <p>
     * This method uses {@link Path#resolve(String)} to create the temporary file path in passed in file parent
     * directory, but it does NOT create backing file on file system.
     */
    public static CollocatedTempFile newCollocatedTempFile(Path file) throws IOException {
        Path parent = requireNonNull(file.getParent(), "file must have parent");
        Files.createDirectories(parent);
        Path tempFile = parent.resolve(file.getFileName() + "."
                + Long.toUnsignedString(ThreadLocalRandom.current().nextLong()) + ".tmp");
        return new CollocatedTempFile() {
            private final AtomicBoolean wantsMove = new AtomicBoolean(false);

            @Override
            public Path getPath() {
                return tempFile;
            }

            @Override
            public void move() {
                wantsMove.set(true);
            }

            @Override
            public void close() throws IOException {
                try {
                    if (wantsMove.getAndSet(false)) {
                        if (IS_WINDOWS) {
                            winCopy(tempFile, file);
                        } else {
                            Files.move(tempFile, file, StandardCopyOption.ATOMIC_MOVE);
                        }
                    }
                } finally {
                    Files.deleteIfExists(tempFile);
                }
            }
        };
    }

    /**
     * On Windows we use pre-NIO2 way to copy files, as for some reason it works. Beat me why.
     */
    private static void winCopy(Path source, Path target) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(1024 * 32);
        byte[] array = buffer.array();
        try (InputStream is = Files.newInputStream(source);
                OutputStream os = Files.newOutputStream(target)) {
            while (true) {
                int bytes = is.read(array);
                if (bytes < 0) {
                    break;
                }
                os.write(array, 0, bytes);
            }
        }
    }

    /**
     * Performs a hard-linking of files (if possible), otherwise plain copies file contents. Does not check for
     * any precondition (source must exist and be a regular file, destination does not exist but parents of it does),
     * it is caller job.
     */
    public static void copyOrLink(Path src, Path dst, boolean mayLink) throws IOException {
        if (mayLink && mayLink(src, dst)) {
            try {
                link(src, dst);
                return;
            } catch (IOException | UnsupportedOperationException e) {
                // mayLink is only a guess; fall back to copy, that fails as well if the problem is not the linking
            }
        }
        copy(src, dst);
    }

    /**
     * Extended check should caller link or not. Both path must point to files, and {@code src} must exist while
     * {@code dst} parents must as well. Checks:
     * <ul>
     *     <li>Java FileStore equality check (unreliable; Java on Fedora42 says true for different volumes coming from same btrfs pool</li>
     *     <li>both path below $HOME or both outside of it: we assume user home is on single volume, and that
     *     paths on different sides of $HOME are on different volumes</li>
     * </ul>
     */
    public static boolean mayLink(Path src, Path dst) throws IOException {
        src = canonicalPath(src);
        dst = canonicalPath(dst);
        // same store; unreliable, as on Fedora says true for two different volumes on same BTRFS pool
        if (!Objects.equals(Files.getFileStore(src), Files.getFileStore(dst.getParent()))) {
            return false;
        }
        // paths on same side of user home: let's assume user home is on one volume
        Path userHome = discoverUserHomeDirectory();
        return src.startsWith(userHome) == dst.startsWith(userHome);
    }

    /**
     * Performs a hard-linking of files. Does not check for any precondition (source exists and is regular file,
     * destination does not exist but parents do), it is caller job.
     */
    public static void link(Path src, Path dst) throws IOException {
        Files.createLink(dst, src);
    }

    /**
     * Performs plain copy of file contents and sets last modified of new file. Does not check for
     * any precondition (source exists and is regular file, destination does not exist but parents do), it is caller job.
     */
    public static void copy(Path src, Path dst) throws IOException {
        Files.copy(src, dst);
        Files.setLastModifiedTime(dst, Files.getLastModifiedTime(src));
    }

    /**
     * Copies directory recursively. Symbolic links are followed: the target will contain copies of files and
     * directories they point at. If {@code to} is below {@code from}, it is not copied into itself. A symbolic link
     * that points at some directory below {@code to} is rejected with {@link FileSystemLoopException}.
     */
    public static void copyRecursively(Path from, Path to, Predicate<Path> predicate, boolean overwrite)
            throws IOException {
        Path canonicalFrom = canonicalPath(from);
        Path canonicalTo = canonicalPath(to);
        Set<FileVisitOption> options = EnumSet.of(FileVisitOption.FOLLOW_LINKS);
        Files.walkFileTree(from, options, Integer.MAX_VALUE, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path canonicalDir = canonicalPath(dir);
                if (predicate.test(dir) && !canonicalDir.equals(canonicalTo)) {
                    // reading from what is being written may never end; except if source itself is below target
                    if (canonicalDir.startsWith(canonicalTo)
                            && !(canonicalFrom.startsWith(canonicalTo) && canonicalDir.startsWith(canonicalFrom))) {
                        throw new FileSystemLoopException(dir.toString());
                    }
                    Path target = to.resolve(from.relativize(dir).toString());
                    Files.createDirectories(target);
                    return FileVisitResult.CONTINUE;
                } else {
                    return FileVisitResult.SKIP_SUBTREE;
                }
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (predicate.test(file)) {
                    Path target = to.resolve(from.relativize(file).toString());
                    if (overwrite) {
                        Files.copy(
                                file, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    } else {
                        Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Deletes directory recursively.
     */
    public static void deleteRecursively(Path path) throws IOException {
        Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * A file writer, that accepts a {@link Path} to write some content to. Note: the file denoted by path may exist,
     * hence implementation have to ensure it is able to achieve its goal ("replace existing" option or equivalent
     * should be used).
     */
    @FunctionalInterface
    public interface FileWriter {
        void write(Path path) throws IOException;
    }

    /**
     * Writes file without backup.
     *
     * @param target that is the target file (must be file, the path must have parent).
     * @param writer the writer that will accept a {@link Path} to write content to.
     * @throws IOException if at any step IO problem occurs.
     */
    public static void writeFile(Path target, FileWriter writer) throws IOException {
        writeFile(target, writer, false);
    }

    /**
     * Writes file with backup copy (appends ".bak" extension).
     *
     * @param target that is the target file (must be file, the path must have parent).
     * @param writer the writer that will accept a {@link Path} to write content to.
     * @throws IOException if at any step IO problem occurs.
     */
    public static void writeFileWithBackup(Path target, FileWriter writer) throws IOException {
        writeFile(target, writer, true);
    }

    /**
     * Utility method to write out file to disk in "atomic" manner, with optional backups (".bak") if needed. This
     * ensures that no other thread or process will be able to read not fully written files (except on Windows,
     * see {@link CollocatedTempFile#move()}). Finally, this method
     * may create the needed parent directories, if the passed in target parents does not exist. On POSIX file systems
     * the permissions of overwritten target file are preserved.
     *
     * @param target   that is the target file (must be an existing or non-existing file, the path must have parent).
     * @param writer   the writer that will accept a {@link Path} to write content to.
     * @param doBackup if {@code true}, and target file is about to be overwritten, a ".bak" file with old contents will
     *                 be created/overwritten.
     * @throws IOException if at any step IO problem occurs.
     */
    private static void writeFile(Path target, FileWriter writer, boolean doBackup) throws IOException {
        requireNonNull(target, "target is null");
        requireNonNull(writer, "writer is null");
        Path parent = requireNonNull(target.getParent(), "target must have parent");

        try (CollocatedTempFile tempFile = newCollocatedTempFile(target)) {
            writer.write(tempFile.getPath());
            copyPosixPermissions(target, tempFile.getPath());
            if (doBackup && Files.isRegularFile(target)) {
                Files.copy(target, parent.resolve(target.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
            }
            tempFile.move();
        }
    }

    private static void copyPosixPermissions(Path from, Path to) throws IOException {
        if (Files.isRegularFile(from)
                && Files.isRegularFile(to)
                && Files.getFileAttributeView(from, PosixFileAttributeView.class) != null) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(from);
            // set only if needed: some file systems (ie. FAT) refuse any change
            if (!permissions.equals(Files.getPosixFilePermissions(to))) {
                Files.setPosixFilePermissions(to, permissions);
            }
        }
    }
}
