package com.justybase.netezza;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ExternalTableSecurityTest {
    @Test
    void ordinaryStatementAndKillSwitchRefuseEveryTransferKind() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-refuse");
        try {
            String validSql = "CREATE EXTERNAL TABLE '" + root.resolve("target.dat")
                    + "' USING (REMOTESOURCE 'jdbc' LOGDIR '" + root + "') AS SELECT 1";
            for (char type : new char[]{'u', 'U', 'l', 'e'}) {
                Protocol ordinary = new Protocol(new ByteArrayInputStream(new byte[0]));
                ordinary.out = new ByteArrayOutputStream();
                ExternalTableHandler handler = new ExternalTableHandler(ordinary,
                        context("SELECT 1", root, true));
                SQLException error = assertThrows(ExternalTableRefusedException.class,
                        () -> handler.handle(type, 0), "type=" + type);
                assertEquals("08006", error.getSQLState());
                assertTrue(error.getMessage().contains("did not name an EXTERNAL table with REMOTESOURCE"));
                assertEquals(0, ((ByteArrayOutputStream) ordinary.out).size());

                Protocol disabledProtocol = new Protocol(new ByteArrayInputStream(new byte[0]));
                disabledProtocol.out = new ByteArrayOutputStream();
                ExternalTableHandler disabled = new ExternalTableHandler(disabledProtocol,
                        context(validSql, root, false));
                SQLException disabledError = assertThrows(ExternalTableRefusedException.class,
                        () -> disabled.handle(type, 0), "kill switch type=" + type);
                assertTrue(disabledError.getMessage().contains("externalTableTransfers=false"));
                assertEquals(0, ((ByteArrayOutputStream) disabledProtocol.out).size());
            }
            assertEquals(0, countEntries(root));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void unterminatedStatementFailsClosed() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-unparseable");
        try {
            String sql = "CREATE EXTERNAL TABLE '" + root.resolve("target.dat")
                    + "' USING (REMOTESOURCE 'jdbc') AS SELECT 1 /* unterminated";
            for (char type : new char[]{'u', 'U', 'l', 'e'}) {
                Protocol protocol = new Protocol(new ByteArrayInputStream(new byte[0]));
                protocol.out = new ByteArrayOutputStream();
                ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
                assertThrows(ExternalTableRefusedException.class, () -> handler.handle(type, 0));
                assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());
            }
            assertEquals(0, countEntries(root));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void loadPathMismatchIsRefusedBeforeWritingToServer() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-mismatch");
        try {
            Path declared = root.resolve("declared.dat");
            Path other = root.resolve("other.dat");
            Files.writeString(declared, "DECLARED");
            Files.writeString(other, "OTHER-SECRET-DATA");
            String sql = "INSERT INTO TARGET SELECT * FROM EXTERNAL '" + declared
                    + "' USING (REMOTESOURCE 'jdbc')";
            Protocol protocol = new Protocol(new ByteArrayInputStream(loadRequest(other.toString())));
            protocol.out = new ByteArrayOutputStream();
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
            SQLException error = assertThrows(ExternalTableRefusedException.class, () -> handler.handle('l', 0));
            assertTrue(error.getMessage().contains("which the current statement did not name"));
            assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());
            assertEquals("OTHER-SECRET-DATA", Files.readString(other));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void loadOutsideLocalDataDirIsRefusedEvenWhenNamedByStatement() throws Exception {
        Path parent = Files.createTempDirectory("nz-extab-outside");
        try {
            Path root = Files.createDirectories(parent.resolve("root"));
            Path outside = Files.createDirectories(parent.resolve("outside"));
            Path file = outside.resolve("secret.dat");
            Files.writeString(file, "OUTSIDE-SECRET");
            String sql = "INSERT INTO TARGET SELECT * FROM EXTERNAL '" + file
                    + "' USING (REMOTESOURCE 'jdbc')";
            Protocol protocol = new Protocol(new ByteArrayInputStream(loadRequest(file.toString())));
            protocol.out = new ByteArrayOutputStream();
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
            SQLException error = assertThrows(ExternalTableRefusedException.class, () -> handler.handle('l', 0));
            assertTrue(error.getMessage().contains("outside the configured localDataDir"));
            assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());
            assertEquals("OUTSIDE-SECRET", Files.readString(file));
        } finally {
            deleteTree(parent);
        }
    }

    @Test
    void loadWithoutLocalDataDirIsRefusedEvenWhenNamedByStatement() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-noroot");
        try {
            Path file = root.resolve("source.dat");
            Files.writeString(file, "LOCAL-SECRET");
            String sql = "INSERT INTO TARGET SELECT * FROM EXTERNAL '" + file
                    + "' USING (REMOTESOURCE 'jdbc')";
            Protocol protocol = new Protocol(new ByteArrayInputStream(loadRequest(file.toString())));
            protocol.out = new ByteArrayOutputStream();
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, null, true));
            SQLException error = assertThrows(ExternalTableRefusedException.class, () -> handler.handle('l', 0));
            assertTrue(error.getMessage().contains("localDataDir is not configured"));
            assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void unloadWithoutLocalDataDirOrWithMismatchedOrOutsidePathIsRefused() throws Exception {
        Path parent = Files.createTempDirectory("nz-extab-unload-refuse");
        try {
            Path root = Files.createDirectories(parent.resolve("root"));
            Path outsideDir = Files.createDirectories(parent.resolve("outside"));
            Path target = root.resolve("target.dat");
            Path outside = outsideDir.resolve("outside.dat");
            Files.writeString(outside, "OUTSIDE");

            String matchedSql = "CREATE EXTERNAL TABLE '" + target
                    + "' USING (REMOTESOURCE 'jdbc' LOGDIR '" + root + "') AS SELECT 1";

            // No localDataDir.
            Protocol noRoot = protocol(unloadRequest(target.toString()));
            ExternalTableHandler handler = new ExternalTableHandler(noRoot, context(matchedSql, null, true));
            SQLException noRootError = assertThrows(ExternalTableRefusedException.class, () -> handler.handle('u', 0));
            assertTrue(noRootError.getMessage().contains("localDataDir is not configured"));
            assertEquals(0, ((ByteArrayOutputStream) noRoot.out).size());
            assertFalse(Files.exists(target));

            // Path outside localDataDir although named by the statement.
            String outsideSql = "CREATE EXTERNAL TABLE '" + outside
                    + "' USING (REMOTESOURCE 'jdbc' LOGDIR '" + root + "') AS SELECT 1";
            Protocol outsideProtocol = protocol(unloadRequest(outside.toString()));
            ExternalTableHandler outsideHandler = new ExternalTableHandler(outsideProtocol,
                    context(outsideSql, root, true));
            SQLException outsideError = assertThrows(ExternalTableRefusedException.class,
                    () -> outsideHandler.handle('u', 0));
            assertTrue(outsideError.getMessage().contains("outside the configured localDataDir"));
            assertEquals(0, ((ByteArrayOutputStream) outsideProtocol.out).size());
            assertEquals("OUTSIDE", Files.readString(outside));

            // Server names a different path than the statement.
            Protocol mismatch = protocol(unloadRequest(outside.toString()));
            ExternalTableHandler mismatchHandler = new ExternalTableHandler(mismatch, context(matchedSql, root, true));
            SQLException mismatchError = assertThrows(ExternalTableRefusedException.class,
                    () -> mismatchHandler.handle('u', 0));
            assertTrue(mismatchError.getMessage().contains("which the current statement did not name"));
            assertEquals(0, ((ByteArrayOutputStream) mismatch.out).size());
        } finally {
            deleteTree(parent);
        }
    }

    @Test
    void unloadDataWithoutPrecedingUnloadRequestIsRefused() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-u-without-u");
        try {
            Path target = root.resolve("target.dat");
            String sql = "CREATE EXTERNAL TABLE '" + target
                    + "' USING (REMOTESOURCE 'jdbc') AS SELECT 1";
            Protocol protocol = new Protocol(new ByteArrayInputStream(new byte[0]));
            protocol.out = new ByteArrayOutputStream();
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
            SQLException error = assertThrows(ExternalTableRefusedException.class, () -> handler.handle('U', 0));
            assertTrue(error.getMessage().contains("without a matching unload request"));
            assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void devicePathsAreRefusedOnEveryPlatform() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-device");
        try {
            String[] devicePaths = {
                    "\\\\.\\C:\\Windows\\win.ini",
                    "\\\\?\\C:\\Windows\\win.ini",
                    "//./C:/Windows/win.ini",
                    "//?/C:/Windows/win.ini"
            };
            for (String devicePath : devicePaths) {
                assertTrue(ExternalTableHandler.isDevicePath(devicePath), devicePath);
                assertFalse(ExternalTableHandler.isDevicePath("C:\\data\\file.csv"));
                String loadSql = "INSERT INTO T SELECT * FROM EXTERNAL '" + devicePath.replace("'", "''")
                        + "' USING (REMOTESOURCE 'jdbc')";
                Protocol protocol = protocol(loadRequest(devicePath));
                ExternalTableHandler handler = new ExternalTableHandler(protocol, context(loadSql, root, true));
                SQLException error = assertThrows(ExternalTableRefusedException.class,
                        () -> handler.handle('l', 0), devicePath);
                assertTrue(error.getMessage().contains("device paths are not allowed"), error.getMessage());
                assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());

                String unloadSql = "CREATE EXTERNAL TABLE '" + devicePath.replace("'", "''")
                        + "' USING (REMOTESOURCE 'jdbc') AS SELECT 1";
                Protocol unload = protocol(unloadRequest(devicePath));
                ExternalTableHandler unloadHandler = new ExternalTableHandler(unload, context(unloadSql, root, true));
                assertThrows(ExternalTableRefusedException.class, () -> unloadHandler.handle('u', 0), devicePath);
                assertEquals(0, ((ByteArrayOutputStream) unload.out).size());
            }
            assertEquals(0, countEntries(root));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void namedPipeIsAcceptedOnlyOnWindowsAndMustBeSimple() throws Exception {
        if (ExternalTableSql.isWindows()) {
            String pipe = "\\\\.\\pipe\\JDE_probe_1";
            assertTrue(ExternalTableHandler.isNamedPipePath(pipe));
            assertFalse(ExternalTableHandler.isNamedPipePath("\\\\.\\pipe\\"));
            assertFalse(ExternalTableHandler.isNamedPipePath("\\\\.\\pipe\\name\\child"));
            assertFalse(ExternalTableHandler.isNamedPipePath("\\\\.\\pipe\\..\\escape"));
            assertFalse(ExternalTableHandler.isNamedPipePath("\\\\.\\pipe\\a:b"));
            assertFalse(ExternalTableHandler.isNamedPipePath("\\\\.\\C:\\Windows\\win.ini"));
            assertEquals(pipe, ExternalTableHandler.resolveLocalPath(null, pipe));
            assertThrows(ExternalTableRefusedException.class,
                    () -> ExternalTableHandler.resolveLocalPath(null, "\\\\.\\C:\\Windows\\win.ini"));
        } else {
            String pipe = "\\\\.\\pipe\\JDE_probe_1";
            assertFalse(ExternalTableHandler.isNamedPipePath(pipe));
            assertThrows(ExternalTableRefusedException.class,
                    () -> ExternalTableHandler.resolveLocalPath(null, pipe));
        }
    }

    @Test
    void pathConfinementRejectsPrefixSiblingAndTraversal() throws Exception {
        Path parent = Files.createTempDirectory("nz-extab-prefix");
        try {
            Path root = Files.createDirectories(parent.resolve("root"));
            Path sibling = Files.createDirectories(parent.resolve("root-sibling"));
            assertTrue(Path.of(ExternalTableHandler.resolveLocalPath(root.toString(),
                    root.resolve("file.dat").toString())).startsWith(root));
            assertTrue(Path.of(ExternalTableHandler.resolveLocalPath(root.toString(),
                    root.resolve("nested").resolve("..").resolve("file.dat").toString())).startsWith(root));
            assertThrows(ExternalTableRefusedException.class,
                    () -> ExternalTableHandler.resolveLocalPath(root.toString(), sibling.resolve("file.dat").toString()));
            assertThrows(ExternalTableRefusedException.class,
                    () -> ExternalTableHandler.resolveLocalPath(root.toString(),
                            root.resolve("..").resolve("escape.dat").toString()));
        } finally {
            deleteTree(parent);
        }
    }

    @Test
    void symlinkedAncestorBelowLocalDataDirIsRefused() throws Exception {
        Path parent = Files.createTempDirectory("nz-extab-symlink-parent");
        try {
            Path root = Files.createDirectories(parent.resolve("root"));
            Path outside = Files.createDirectories(parent.resolve("outside"));
            Path link = root.resolve("linked");
            assumeTrue(tryCreateDirectoryLink(link, outside), "cannot create a directory link");
            Path file = outside.resolve("secret.dat");
            Files.writeString(file, "SECRET");
            String requested = link.resolve("secret.dat").toString();
            String sql = "INSERT INTO TARGET SELECT * FROM EXTERNAL '" + requested
                    + "' USING (REMOTESOURCE 'jdbc')";
            Protocol protocol = protocol(loadRequest(requested));
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
            SQLException error = assertThrows(ExternalTableRefusedException.class, () -> handler.handle('l', 0));
            assertTrue(error.getMessage().contains("symbolic link or reparse point"));
            assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());
            assertEquals("SECRET", Files.readString(file));
        } finally {
            deleteTree(parent);
        }
    }

    @Test
    void localDataDirRootItselfBeingALinkIsNotRejected() throws Exception {
        Path parent = Files.createTempDirectory("nz-extab-rootlink");
        try {
            Path real = Files.createDirectories(parent.resolve("real"));
            Path linkRoot = parent.resolve("root-link");
            assumeTrue(tryCreateDirectoryLink(linkRoot, real), "cannot create a directory link");
            String requested = linkRoot.resolve("file.dat").toString();
            assertEquals(Path.of(requested).toAbsolutePath().normalize().toString(),
                    ExternalTableHandler.resolveLocalPath(linkRoot.toString(), requested));
        } finally {
            deleteTree(parent);
        }
    }

    @Test
    void unloadTargetSymlinkOrReparsePointIsRefused() throws Exception {
        Path parent = Files.createTempDirectory("nz-extab-targetlink");
        try {
            Path root = Files.createDirectories(parent.resolve("root"));
            Path outside = Files.createDirectories(parent.resolve("outside"));
            Path target = root.resolve("linked-target");
            assumeTrue(tryCreateDirectoryLink(target, outside), "cannot create a directory link");
            String sql = "CREATE EXTERNAL TABLE '" + target
                    + "' USING (REMOTESOURCE 'jdbc') AS SELECT 1";
            Protocol protocol = protocol(unloadRequest(target.toString()));
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
            SQLException error = assertThrows(ExternalTableRefusedException.class, () -> handler.handle('u', 0));
            assertTrue(error.getMessage().contains("symbolic link or reparse point"));
            assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());
            assertEquals(0, countEntries(outside));
        } finally {
            deleteTree(parent);
        }
    }

    @Test
    void bulkLoadMatchesOnlyTheStatementMarkerAndNeverOpensItAsAFile() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-bulk");
        try {
            String marker = "NZ_BULK_123_0";
            String sql = "INSERT INTO TARGET SELECT c0 FROM EXTERNAL '" + marker
                    + "' (c0 int) USING (REMOTESOURCE 'jdbc' DELIMITER '\\t' ESCAPECHAR '\\' NULLVALUE '\\N' ENCODING 'UTF8')";
            BulkInsertData bulk = BulkInsertData.create(1,
                    List.<Object[]>of(new Object[]{1}, new Object[]{2}));
            assertNotNull(bulk);
            Protocol protocol = protocol(loadRequest(marker, 1, 0, 64));
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true), bulk);
            handler.handle('l', 0);
            assertNull(handler.deferredError());
            assertEquals(0, countEntries(root), "the in-memory marker must never be opened as a file");

            DataInputStream in = new DataInputStream(
                    new ByteArrayInputStream(((ByteArrayOutputStream) protocol.out).toByteArray()));
            assertEquals(1, in.readInt()); // client version
            ByteArrayOutputStream rows = new ByteArrayOutputStream();
            while (true) {
                int status = in.readInt();
                if (status == 3) break;
                assertEquals(1, status);
                int length = in.readInt();
                rows.write(in.readNBytes(length));
            }
            assertEquals("1\n2\n", rows.toString(StandardCharsets.UTF_8));

            // A load path not equal to the generated marker is refused before
            // any client bytes are written and without touching that file.
            Path other = root.resolve("secret.dat");
            Files.writeString(other, "BULK-SECRET");
            BulkInsertData secondBulk = BulkInsertData.create(1,
                    List.<Object[]>of(new Object[]{1}, new Object[]{2}));
            Protocol mismatch = protocol(loadRequest(other.toString(), 1, 0, 64));
            ExternalTableHandler mismatchHandler = new ExternalTableHandler(mismatch,
                    context(sql, root, true), secondBulk);
            SQLException error = assertThrows(ExternalTableRefusedException.class,
                    () -> mismatchHandler.handle('l', 0));
            assertTrue(error.getMessage().contains("which the current statement did not name"));
            assertEquals(0, ((ByteArrayOutputStream) mismatch.out).size());
            assertEquals("BULK-SECRET", Files.readString(other));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void bulkLoadRefusesUnloadRequestsAndOnlyDrainsLogs() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-bulk-refuse");
        try {
            String marker = "NZ_BULK_123_1";
            String sql = "INSERT INTO TARGET SELECT c0 FROM EXTERNAL '" + marker
                    + "' (c0 int) USING (REMOTESOURCE 'jdbc' DELIMITER '\\t' ESCAPECHAR '\\' NULLVALUE '\\N' ENCODING 'UTF8')";
            BulkInsertData bulk = BulkInsertData.create(1, List.<Object[]>of(new Object[]{1}));
            assertNotNull(bulk);

            Protocol unload = protocol(unloadRequest(marker));
            ExternalTableHandler unloadHandler = new ExternalTableHandler(unload, context(sql, root, true), bulk);
            SQLException unloadError = assertThrows(ExternalTableRefusedException.class,
                    () -> unloadHandler.handle('u', 0));
            assertTrue(unloadError.getMessage().contains("does not unload to a local file"));
            assertEquals(0, ((ByteArrayOutputStream) unload.out).size());
            assertEquals(0, countEntries(root));

            BulkInsertData logBulk = BulkInsertData.create(1, List.<Object[]>of(new Object[]{1}));
            Protocol log = protocol(logFrame("C:\\server\\logs", "../escape", 4,
                    "log payload".getBytes(StandardCharsets.UTF_8)));
            ExternalTableHandler logHandler = new ExternalTableHandler(log, context(sql, root, true), logBulk);
            logHandler.handle('e', 0);
            assertNull(logHandler.deferredError());
            assertEquals(0, countEntries(root));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void logWritesInsideLocalDataDirNeverAtTheServerDirectory() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-log-root");
        Path serverDir = Files.createTempDirectory("nz-extab-log-server");
        try {
            Path target = root.resolve("target.dat");
            String sql = "CREATE EXTERNAL TABLE '" + target
                    + "' USING (REMOTESOURCE 'jdbc' LOGDIR '" + serverDir + "') AS SELECT 1";
            byte[] payload = "line-one\nline-two\n".getBytes(StandardCharsets.UTF_8);
            Protocol protocol = protocol(logFrame(serverDir.toString(), "job", 1, payload));
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
            handler.handle('e', 0);
            assertNull(handler.deferredError());
            assertEquals("line-one\nline-two\n", Files.readString(root.resolve("job.nzlog")));
            assertEquals(0, countEntries(serverDir));
        } finally {
            deleteTree(root);
            deleteTree(serverDir);
        }
    }

    @Test
    void logWithoutDeclaredLogDirIsAcceptedButStillWritesLocal() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-log-nodecl");
        try {
            Path target = root.resolve("target.dat");
            String sql = "CREATE EXTERNAL TABLE '" + target
                    + "' USING (REMOTESOURCE 'jdbc') AS SELECT 1";
            byte[] payload = "bad data".getBytes(StandardCharsets.UTF_8);
            Protocol protocol = protocol(logFrame("C:\\server\\arbitrary", "job", 2, payload));
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
            handler.handle('e', 0);
            assertNull(handler.deferredError());
            assertEquals("bad data", Files.readString(root.resolve("job.nzbad")));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void logDirectoryMismatchInvalidNamesAndInvalidTypesAreRefused() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-log-invalid");
        try {
            Path target = root.resolve("target.dat");
            String declaredSql = "CREATE EXTERNAL TABLE '" + target
                    + "' USING (REMOTESOURCE 'jdbc' LOGDIR '" + root + "') AS SELECT 1";
            String undeclaredSql = "CREATE EXTERNAL TABLE '" + target
                    + "' USING (REMOTESOURCE 'jdbc') AS SELECT 1";

            // Declared LOGDIR does not match the server-named directory.
            Protocol mismatch = protocol(logFrame("C:\\other\\dir", "job", 1, "x".getBytes(StandardCharsets.UTF_8)));
            ExternalTableHandler mismatchHandler = new ExternalTableHandler(mismatch, context(declaredSql, root, true));
            SQLException mismatchError = assertThrows(ExternalTableRefusedException.class,
                    () -> mismatchHandler.handle('e', 0));
            assertTrue(mismatchError.getMessage().contains("did not declare in LOGDIR"));
            assertEquals(0, countEntries(root));

            for (String name : new String[]{"../escape", "/abs/path", "sub/dir", "sub\\dir", "..", "a..b", "name:stream"}) {
                Protocol protocol = protocol(logFrame(root.toString(), name, 1,
                        "LOG".getBytes(StandardCharsets.UTF_8)));
                ExternalTableHandler handler = new ExternalTableHandler(protocol,
                        context("CREATE EXTERNAL TABLE '" + target + "' USING (REMOTESOURCE 'jdbc' LOGDIR '"
                                + root + "') AS SELECT 1", root, true));
                SQLException error = assertThrows(ExternalTableRefusedException.class,
                        () -> handler.handle('e', 0), name);
                assertTrue(error.getMessage().contains("invalid external-table log file name"), name);
                assertEquals(0, countEntries(root), name);
            }

            for (int logType : new int[]{0, 4, -1}) {
                Protocol protocol = protocol(logFrame(root.toString(), "job", logType,
                        "LOG".getBytes(StandardCharsets.UTF_8)));
                ExternalTableHandler handler = new ExternalTableHandler(protocol,
                        context("CREATE EXTERNAL TABLE '" + target + "' USING (REMOTESOURCE 'jdbc' LOGDIR '"
                                + root + "') AS SELECT 1", root, true));
                SQLException error = assertThrows(ExternalTableRefusedException.class,
                        () -> handler.handle('e', 0), "type=" + logType);
                assertTrue(error.getMessage().contains("unknown external-table log type"), "type=" + logType);
                assertEquals(0, countEntries(root), "type=" + logType);
            }

            Protocol noRoot = protocol(logFrame(root.toString(), "job", 1,
                    "LOG".getBytes(StandardCharsets.UTF_8)));
            ExternalTableHandler noRootHandler = new ExternalTableHandler(noRoot,
                    context(undeclaredSql, null, true));
            SQLException noRootError = assertThrows(ExternalTableRefusedException.class,
                    () -> noRootHandler.handle('e', 0));
            assertTrue(noRootError.getMessage().contains("localDataDir is not configured"));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void existingLogFileIsPreservedAndFreshSuffixIsUsed() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-log-existing");
        try {
            Path target = root.resolve("target.dat");
            Path existing = root.resolve("job.nzlog");
            Files.writeString(existing, "original");
            String sql = "CREATE EXTERNAL TABLE '" + target
                    + "' USING (REMOTESOURCE 'jdbc' LOGDIR '" + root + "') AS SELECT 1";
            Protocol protocol = protocol(logFrame(root.toString(), "job", 1,
                    "new".getBytes(StandardCharsets.UTF_8)));
            ExternalTableHandler handler = new ExternalTableHandler(protocol, context(sql, root, true));
            handler.handle('e', 0);
            assertNull(handler.deferredError());
            assertEquals("original", Files.readString(existing));
            assertEquals("new", Files.readString(root.resolve("job.nzlog.2")));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void queryResultRefusesTransferOnUnrelatedStatement() throws Exception {
        Path root = Files.createTempDirectory("nz-extab-queryresult");
        try {
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(wire);
            out.writeByte('l');
            out.writeInt(0); // shared backend header
            Protocol protocol = new Protocol(new ByteArrayInputStream(wire.toByteArray()));
            protocol.out = new ByteArrayOutputStream();
            ExternalTableContext context = new ExternalTableContext(
                    ExternalTableSql.analyze("SELECT 1"), root.toString(), true);
            SQLException error = assertThrows(ExternalTableRefusedException.class,
                    () -> new QueryResult(protocol, context));
            assertEquals("08006", error.getSQLState());
            assertTrue(error.getMessage().contains("did not name an EXTERNAL table with REMOTESOURCE"));
            assertEquals(0, ((ByteArrayOutputStream) protocol.out).size());
        } finally {
            deleteTree(root);
        }
    }

    private static ExternalTableContext context(String sql, Path root, boolean enabled) {
        return new ExternalTableContext(ExternalTableSql.analyze(sql),
                root == null ? null : root.toString(), enabled);
    }

    private static Protocol protocol(byte[] input) {
        Protocol protocol = new Protocol(new ByteArrayInputStream(input));
        protocol.out = new ByteArrayOutputStream();
        return protocol;
    }

    private static byte[] loadRequest(String fileName) throws IOException {
        return loadRequest(fileName, 99, 0, 4096);
    }

    private static byte[] loadRequest(String fileName, int hostVersion, int format, int blockSize) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(0); // frame header consumed by the handler
            writeCString(out, fileName);
            out.writeInt(hostVersion);
            out.writeInt(format);
            out.writeInt(blockSize);
        }
        return bytes.toByteArray();
    }

    private static byte[] unloadRequest(String fileName) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.write(new byte[10]);
            out.write(new byte[16]);
            byte[] name = fileName.getBytes(StandardCharsets.UTF_8);
            out.writeInt(name.length);
            out.write(name);
        }
        return bytes.toByteArray();
    }

    private static byte[] logFrame(String logDir, String fileName, int logType, byte[]... chunks) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] directory = logDir.getBytes(StandardCharsets.UTF_8);
            out.writeInt(directory.length + 1);
            out.write(directory);
            out.writeByte(0);
            writeCString(out, fileName);
            out.writeInt(logType);
            for (byte[] chunk : chunks) {
                out.writeInt(chunk.length);
                out.write(chunk);
            }
            out.writeInt(0);
        }
        return bytes.toByteArray();
    }

    private static void writeCString(DataOutputStream out, String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.UTF_8));
        out.writeByte(0);
    }

    private static int countEntries(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            return (int) entries.count();
        }
    }

    private static boolean tryCreateDirectoryLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (Exception ignored) {
        }
        if (!ExternalTableSql.isWindows()) return false;
        try {
            Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J",
                    link.toString(), target.toString()).redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(10, TimeUnit.SECONDS)
                    && process.exitValue() == 0 && Files.exists(link);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void deleteTree(Path directory) {
        if (directory == null || !Files.exists(directory)) return;
        List<Path> paths = new ArrayList<>();
        try (var walk = Files.walk(directory)) {
            walk.forEach(paths::add);
        } catch (Exception ignored) {
            return;
        }
        paths.sort(java.util.Comparator.reverseOrder());
        for (Path path : paths) {
            try {
                Files.deleteIfExists(path);
            } catch (Exception ignored) {
            }
        }
    }
}
