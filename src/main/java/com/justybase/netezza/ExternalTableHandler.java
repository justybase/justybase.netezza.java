/*
 * Copyright Krzysztof Duśko
 * SPDX-License-Identifier: Apache-2.0
 * Original copyright notices are retained in LICENSE.
 */
package com.justybase.netezza;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;

/**
 * Handles Netezza external-table file transfer messages that are interleaved
 * with normal query responses. A transfer is authorized only by the statement
 * that produced the current response and is confined to {@code localDataDir};
 * every refusal faults the connection. All payload lengths are bounded before
 * use.
 */
final class ExternalTableHandler implements Closeable {
    private static final int DATA = 1;
    private static final int ERROR = 2;
    private static final int DONE = 3;
    private static final int MAX_FILE_NAME = 1 << 20;
    private static final int MAX_CHUNK = 32 * 1024 * 1024;

    private final Protocol protocol;
    private final ExternalTableContext context;
    private final boolean bulkMode;
    private BulkInsertData bulkData;
    private OutputStream exportStream;
    private boolean unloadRequestSeen;
    private SQLException deferredError;

    ExternalTableHandler(Protocol protocol, ExternalTableContext context) {
        this(protocol, context, null);
    }

    ExternalTableHandler(Protocol protocol, ExternalTableContext context, BulkInsertData bulkData) {
        this.protocol = protocol;
        this.context = context == null ? ExternalTableContext.denyAll() : context;
        this.bulkData = bulkData;
        this.bulkMode = bulkData != null;
    }

    void handle(int type, int header) throws IOException, SQLException {
        // Decide before parsing the server's payload: a refused transfer is
        // not consumed because the rest of the response cannot be trusted.
        if (type != 'x' && !context.permitsTransfers(bulkMode)) {
            throw context.refuse(context.describeRefusal());
        }
        switch (type) {
            case 'u' -> startExport();
            case 'U' -> receiveExportData();
            case 'l' -> importFile();
            case 'e' -> receiveLog();
            case 'x' -> protocol.readExact(4);
            default -> throw new IOException("Unexpected external-table message " + (char) type);
        }
    }

    SQLException deferredError() {
        return deferredError;
    }

    private void startExport() throws IOException, SQLException {
        protocol.readExact(10);
        protocol.readExact(16);
        String fileName = readString(protocol.readInt());
        context.requireServerPath(fileName);
        if (bulkMode) {
            throw context.refuse("a bulk copy does not unload to a local file");
        }
        String resolved = requireLocalFile(context.localDataDir(), fileName);
        unloadRequestSeen = true;
        try {
            closeExport();
            exportStream = openOutput(resolved);
            writeStatus(0);
        } catch (Exception e) {
            closeExport();
            writeStatus(1);
            deferredError = new SQLException("Could not open external export file: " + fileName, "HY000", e);
        }
    }

    private void receiveExportData() throws IOException, SQLException {
        if (!unloadRequestSeen) {
            throw context.refuse("an unload data block arrived without a matching unload request");
        }
        protocol.readExact(4);
        while (true) {
            int status = protocol.readInt();
            if (status == DATA) {
                int length = protocol.readInt();
                validateLength(length);
                byte[] data = protocol.readExactReusable(length);
                if (exportStream != null) {
                    try {
                        exportStream.write(data, 0, length);
                    } catch (IOException e) {
                        closeExport();
                        deferredError = new SQLException("Could not write external export file", "HY000", e);
                    }
                }
                continue;
            }
            if (status == DONE) {
                closeExport();
                unloadRequestSeen = false;
                return;
            }
            if (status == ERROR) {
                String message = readShortString();
                String object = readShortString();
                closeExport();
                unloadRequestSeen = false;
                deferredError = new SQLException("External export failed: " + message +
                        (object.isEmpty() ? "" : " (object: " + object + ")"), "HY000");
                return;
            }
            closeExport();
            unloadRequestSeen = false;
            deferredError = new SQLException("Unknown external export status " + status, "HY000");
            return;
        }
    }

    private void importFile() throws IOException, SQLException {
        protocol.readExact(4);
        String fileName = readCString();
        // Check before reading the remaining handshake fields or writing the
        // client version back to the server: a mismatched path never opens a
        // file and never sends a response.
        context.requireServerPath(fileName);
        String resolved = null;
        boolean pipe = false;
        if (!bulkMode) {
            resolved = requireLocalFile(context.localDataDir(), fileName);
            pipe = isNamedPipePath(resolved);
        }
        protocol.readInt(); // host version
        writeStatus(1);    // client version
        protocol.readInt(); // format
        int blockSize = protocol.readInt();
        validateLength(blockSize);
        if (blockSize == 0) blockSize = 64 * 1024;

        if (bulkMode) {
            BulkInsertData data = bulkData;
            bulkData = null;
            if (data == null) {
                sendImportError(new IOException("Bulk insert data was already consumed"));
                deferredError = new SQLException("Bulk insert data was already consumed", "HY000");
                return;
            }
            try {
                data.writeRows(protocol.out, blockSize);
            } catch (Exception e) {
                sendImportError(e);
                deferredError = new SQLException("Could not stream bulk insert rows", "HY000", e);
            }
            return;
        }

        Path path = Path.of(resolved);
        if (!pipe && !Files.isRegularFile(path)) {
            writeStatus(ERROR);
            deferredError = new SQLException("External import file does not exist: " + fileName, "HY000");
            return;
        }
        try (InputStream input = pipe ? new FileInputStream(resolved) : Files.newInputStream(path)) {
            // Read directly into the packet payload so each chunk leaves as one
            // socket write instead of a status/length/data sequence of small writes.
            byte[] packet = new byte[8 + Math.min(blockSize, MAX_CHUNK)];
            int read;
            while ((read = input.read(packet, 8, packet.length - 8)) >= 0) {
                if (read == 0) continue;
                putInt(packet, 0, DATA);
                putInt(packet, 4, read);
                protocol.out.write(packet, 0, 8 + read);
                protocol.out.flush();
            }
            writeStatus(DONE);
        } catch (Exception e) {
            sendImportError(e);
            deferredError = new SQLException("Could not read external import file: " + fileName, "HY000", e);
        }
    }

    private void sendImportError(Exception failure) throws IOException {
        String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        int length = Math.min(bytes.length, 0x7fff);
        byte[] packet = new byte[6 + length];
        putInt(packet, 0, ERROR);
        packet[4] = (byte) (length >>> 8);
        packet[5] = (byte) length;
        System.arraycopy(bytes, 0, packet, 6, length);
        protocol.out.write(packet);
        protocol.out.flush();
    }

    private void receiveLog() throws IOException, SQLException {
        int directoryLength = protocol.readInt();
        validateLength(directoryLength);
        if (directoryLength < 1) throw new IOException("Invalid external log directory length " + directoryLength);
        String directory = readString(directoryLength - 1);
        protocol.readU8(); // NUL terminator
        String fileName = readCString();
        int logType = protocol.readInt();
        context.requireLogDirectory(directory);
        if (bulkMode) {
            // The server may send load logs when a bulk insert fails. Drain
            // the payload without creating any appliance-named local file.
            drainLogPayload();
            return;
        }
        String extension = switch (logType) {
            case 1 -> ".nzlog";
            case 2 -> ".nzbad";
            case 3 -> ".nzstats";
            default -> throw context.refuse("unknown external-table log type " + logType);
        };
        validateLogFileName(fileName);
        Path base = prepareLogTarget(context, fileName + extension);
        OutputStream output = null;
        Path target = base;
        try {
            int suffix = 2;
            while (true) {
                try {
                    output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                    break;
                } catch (FileAlreadyExistsException e) {
                    target = Path.of(base + "." + suffix++);
                }
            }
        } catch (IOException | RuntimeException e) {
            deferredError = new SQLException("Could not create external log file: " + target, "HY000", e);
        }
        try {
            while (true) {
                int length = protocol.readInt();
                if (length == 0) break;
                validateLength(length);
                byte[] data = protocol.readExactReusable(length);
                if (output != null) {
                    try {
                        output.write(data, 0, length);
                    } catch (IOException e) {
                        if (deferredError == null)
                            deferredError = new SQLException("Could not write external log file: " + target, "HY000", e);
                    }
                }
            }
        } finally {
            closeQuietly(output);
        }
    }

    private void drainLogPayload() throws IOException {
        while (true) {
            int length = protocol.readInt();
            if (length == 0) break;
            validateLength(length);
            protocol.readExactReusable(length);
        }
    }

    private String readCString() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            int value = protocol.readU8();
            if (value == 0) return bytes.toString(StandardCharsets.UTF_8);
            if (bytes.size() >= MAX_FILE_NAME) throw new IOException("External-table filename is too long");
            bytes.write(value);
        }
    }

    private String readShortString() throws IOException {
        int length = protocol.readShort();
        validateLength(length);
        return new String(protocol.readExact(length), StandardCharsets.UTF_8);
    }

    private String readString(int length) throws IOException {
        validateLength(length);
        if (length > MAX_FILE_NAME) throw new IOException("External-table filename is too long");
        return new String(protocol.readExact(length), StandardCharsets.UTF_8);
    }

    private void writeStatus(int status) throws IOException {
        byte[] bytes = {
                (byte) (status >>> 24), (byte) (status >>> 16), (byte) (status >>> 8), (byte) status
        };
        protocol.out.write(bytes);
        protocol.out.flush();
    }

    private static void putInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    private static void validateLength(int length) throws IOException {
        if (length < 0 || length > MAX_CHUNK) throw new IOException("Invalid external-table payload length " + length);
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    private void closeExport() {
        closeQuietly(exportStream);
        exportStream = null;
    }

    @Override
    public void close() {
        closeExport();
        unloadRequestSeen = false;
    }

    // ----- Local path policy ------------------------------------------------

    static boolean isDevicePath(String path) {
        return path != null && (path.startsWith("\\\\.\\")
                || path.startsWith("\\\\?\\")
                || path.startsWith("//./")
                || path.startsWith("//?/"));
    }

    /**
     * A named pipe is the one device path an external load/unload may use,
     * and only on Windows with a single simple pipe name: no separators, no
     * colon and no ".." that another platform could step through.
     */
    static boolean isNamedPipePath(String path) {
        if (!ExternalTableSql.isWindows() || path == null) return false;
        String prefix = "\\\\.\\pipe\\";
        if (path.length() <= prefix.length()
                || !path.regionMatches(true, 0, prefix, 0, prefix.length())) return false;
        String name = path.substring(prefix.length());
        if (name.isEmpty() || name.contains("..")) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '\\' || c == '/' || c == ':') return false;
        }
        return true;
    }

    static boolean isLinkOrReparsePoint(Path path) {
        if (path == null) return true;
        try {
            BasicFileAttributes attributes = Files.readAttributes(
                    path, BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            // On Windows a junction is reported as another/reparse entry
            // rather than a symbolic link.
            return attributes.isSymbolicLink() || attributes.isOther();
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /**
     * Resolves an external-table path. Named pipes on Windows are handed
     * through untouched (probing them would consume the pipe instance).
     * Every other path needs {@code localDataDir} and must resolve inside it.
     */
    static String resolveLocalPath(String localDataDir, String fileName) throws ExternalTableRefusedException {
        if (fileName == null || fileName.isEmpty()) {
            throw new ExternalTableRefusedException("the server supplied an empty external-table file path");
        }
        if (isNamedPipePath(fileName)) return fileName;
        if (isDevicePath(fileName)) {
            throw new ExternalTableRefusedException(
                    "external-table file '" + fileName + "': device paths are not allowed. "
                            + "Only a Windows named pipe (\\\\.\\pipe\\NAME) is accepted");
        }
        if (localDataDir == null || localDataDir.isBlank()) {
            throw new ExternalTableRefusedException(
                    "external-table file '" + fileName + "': localDataDir is not configured. "
                            + "Set localDataDir to the directory external-table files may use");
        }
        Path root;
        Path full;
        try {
            root = Path.of(localDataDir).toAbsolutePath().normalize();
            full = Path.of(fileName).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            throw new ExternalTableRefusedException(
                    "external-table file '" + fileName + "': invalid local path");
        }
        if (!full.startsWith(root)) {
            throw new ExternalTableRefusedException(
                    "external-table file '" + fileName + "' is outside the configured localDataDir '"
                            + localDataDir + "'");
        }
        ensureNoLinkedAncestor(full, root);
        return full.toString();
    }

    static String requireLocalFile(String localDataDir, String fileName) throws ExternalTableRefusedException {
        String resolved = resolveLocalPath(localDataDir, fileName);
        ensureNotLink(resolved);
        return resolved;
    }

    static void ensureNotLink(String path) throws ExternalTableRefusedException {
        if (isNamedPipePath(path)) return;
        if (isLinkOrReparsePoint(Path.of(path))) {
            throw new ExternalTableRefusedException(
                    "external-table file '" + path + "' is a symbolic link or reparse point");
        }
    }

    /**
     * Checks directories between the target and the localDataDir root. The
     * configured root itself is the operator's responsibility and is not
     * probed; checking it would also reject a root that is itself a mount or
     * link provided by the deployment.
     */
    static void ensureNoLinkedAncestor(Path fullPath, Path root) throws ExternalTableRefusedException {
        Path directory = fullPath.getParent();
        int depth = 0;
        while (directory != null && depth++ < 256) {
            if (samePath(directory, root)) return;
            if (isLinkOrReparsePoint(directory)) {
                throw new ExternalTableRefusedException(
                        "external-table path contains a symbolic link or reparse point: '" + directory + "'");
            }
            Path parent = directory.getParent();
            if (parent == null || samePath(parent, directory)) return;
            directory = parent;
        }
    }

    private static boolean samePath(Path left, Path right) {
        if (left.equals(right)) return true;
        return ExternalTableSql.isWindows() && left.toString().equalsIgnoreCase(right.toString());
    }

    private static void validateLogFileName(String fileName) throws ExternalTableRefusedException {
        if (fileName == null || fileName.isBlank()
                || fileName.equals(".") || fileName.equals("..")
                || fileName.contains("..")
                || fileName.indexOf('\\') >= 0
                || fileName.indexOf('/') >= 0
                || fileName.indexOf(':') >= 0
                || fileName.indexOf('\0') >= 0) {
            throw new ExternalTableRefusedException(
                    "the server supplied an invalid external-table log file name");
        }
    }

    private static Path prepareLogTarget(ExternalTableContext context, String leafName)
            throws ExternalTableRefusedException {
        if (context.localDataDir() == null) {
            throw context.refuse("localDataDir is not configured");
        }
        String candidate;
        try {
            candidate = Path.of(context.localDataDir()).toAbsolutePath().normalize().resolve(leafName).toString();
        } catch (RuntimeException e) {
            throw context.refuse("invalid external-table log file path");
        }
        String resolved = requireLocalFile(context.localDataDir(), candidate);
        return Path.of(resolved);
    }

    private static OutputStream openOutput(String path) throws IOException {
        if (isNamedPipePath(path)) return new FileOutputStream(path);
        return Files.newOutputStream(Path.of(path),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }
}
