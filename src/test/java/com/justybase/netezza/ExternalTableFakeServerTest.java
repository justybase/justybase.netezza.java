package com.justybase.netezza;

import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end checks against a minimal TCP fake server: a server-requested
 * external-table transfer is only obeyed for an authorized statement/path and
 * any refusal faults the connection.
 */
class ExternalTableFakeServerTest {
    @FunctionalInterface
    private interface QueryHandler {
        void handle(String sql, InputStream in, OutputStream out, FakeServer server) throws Exception;
    }

    @Test
    void fakeServerTransferDuringOpenIsRefused() throws Exception {
        for (String target : new String[]{"set nz_encoding", "SELECT CURRENT_SCHEMA"}) {
            Path root = Files.createTempDirectory("nz-fake-open");
            FakeServer server = new FakeServer((sql, in, out, s) -> {
                if (sql.contains(target)) {
                    out.write('l');
                    writeInt(out, 0); // shared backend header; the gate must refuse before reading a payload
                } else {
                    out.write(completeAndReady());
                }
            });
            try {
                SQLException error = assertThrows(SQLException.class,
                        () -> connect(server.port(), root), target);
                assertEquals("08006", error.getSQLState(), target);
                assertTrue(error.getMessage().contains("Refusing a server-requested external-table file transfer"),
                        target + ": " + error.getMessage());
                assertEquals(0, countEntries(root), target);
                assertTrue(server.queries().stream().anyMatch(sql -> sql.contains(target)), target);
                assertNull(server.failure(), target);
                assertTrue(server.unexpectedBytes().isEmpty(), target);
            } finally {
                server.close();
                deleteTree(root);
            }
        }
    }

    @Test
    void fakeServerTransferOnUnrelatedStatementIsRefusedAndFaultsConnection() throws Exception {
        Path root = Files.createTempDirectory("nz-fake-unrelated");
        Path secret = root.resolve("secret.dat");
        Files.writeString(secret, "SECRET");
        FakeServer server = new FakeServer((sql, in, out, s) -> {
            if (sql.equals("SELECT 1")) {
                writeLoadRequest(out, secret.toString(), 64);
            } else {
                out.write(completeAndReady());
            }
        });
        try (Connection connection = connect(server.port(), root);
             Statement statement = connection.createStatement()) {
            SQLException error = assertThrows(SQLException.class, () -> statement.execute("SELECT 1"));
            assertEquals("08006", error.getSQLState());
            assertTrue(error.getMessage().contains("did not name an EXTERNAL table with REMOTESOURCE"),
                    error.getMessage());
            assertTrue(connection.isClosed());
            assertThrows(SQLException.class, () -> statement.execute("SELECT 1"));
            assertEquals("SECRET", Files.readString(secret));
            assertNull(server.failure());
            assertTrue(server.unexpectedBytes().isEmpty());
            assertTrue(server.queries().contains("SELECT 1"));
        } finally {
            server.close();
            deleteTree(root);
        }
    }

    @Test
    void fakeServerMismatchedLoadPathIsRefusedBeforeWritingToServer() throws Exception {
        Path root = Files.createTempDirectory("nz-fake-mismatch");
        Path declared = root.resolve("declared.dat");
        Path other = root.resolve("other.dat");
        Files.writeString(declared, "DECLARED");
        Files.writeString(other, "OTHER-SECRET-DATA");
        String sql = "INSERT INTO TARGET SELECT * FROM EXTERNAL '" + declared
                + "' USING (REMOTESOURCE 'jdbc')";
        FakeServer server = new FakeServer((query, in, out, s) -> {
            if (query.contains("FROM EXTERNAL")) {
                writeLoadRequest(out, other.toString(), 64);
            } else {
                out.write(completeAndReady());
            }
        });
        try (Connection connection = connect(server.port(), root);
             Statement statement = connection.createStatement()) {
            SQLException error = assertThrows(SQLException.class, () -> statement.execute(sql));
            assertEquals("08006", error.getSQLState());
            assertTrue(error.getMessage().contains("which the current statement did not name"),
                    error.getMessage());
            assertTrue(connection.isClosed());
            assertEquals("OTHER-SECRET-DATA", Files.readString(other));
            assertNull(server.failure());
            assertTrue(server.unexpectedBytes().isEmpty(),
                    "no client version or file data may be sent for a mismatched path");
        } finally {
            server.close();
            deleteTree(root);
        }
    }

    @Test
    void fakeServerMatchingLoadStreamsTheFile() throws Exception {
        Path root = Files.createTempDirectory("nz-fake-load");
        Path file = root.resolve("input.dat");
        byte[] content = "1|one\n2|two\n".getBytes(StandardCharsets.UTF_8);
        Files.write(file, content);
        String sql = "INSERT INTO TARGET SELECT * FROM EXTERNAL '" + file
                + "' USING (REMOTESOURCE 'jdbc')";
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        FakeServer server = new FakeServer((query, in, out, s) -> {
            if (query.contains("FROM EXTERNAL")) {
                writeLoadRequest(out, file.toString(), 4096);
                out.flush();
                assertEquals(1, readInt(in));
                while (true) {
                    int status = readInt(in);
                    if (status == 3) break;
                    assertEquals(1, status);
                    int length = readInt(in);
                    received.write(readExact(in, length));
                }
                out.write(completeAndReady());
                out.flush();
            } else {
                out.write(completeAndReady());
            }
        });
        try (Connection connection = connect(server.port(), root);
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
            assertArrayEquals(content, received.toByteArray());
            assertFalse(connection.isClosed());
            statement.execute("SELECT 1");
            assertNull(server.failure());
            assertTrue(server.unexpectedBytes().isEmpty());
        } finally {
            server.close();
            deleteTree(root);
        }
    }

    private static Connection connect(int port, Path localDataDir) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", "replay");
        properties.setProperty("password", "replay");
        properties.setProperty("sslmode", "disable");
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "5000");
        if (localDataDir != null) properties.setProperty("localDataDir", localDataDir.toString());
        return new NetezzaDriver().connect(
                "jdbc:netezza://127.0.0.1:" + port + "/JUST_DATA", properties);
    }

    private static void writeLoadRequest(OutputStream out, String fileName, int blockSize) throws IOException {
        out.write('l');
        writeInt(out, 0); // shared backend header
        writeInt(out, 0); // frame header consumed by the transfer handler
        out.write(fileName.getBytes(StandardCharsets.UTF_8));
        out.write(0);
        writeInt(out, 99); // host version
        writeInt(out, 0);  // format
        writeInt(out, blockSize);
    }

    private static byte[] completeAndReady() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] payload = "SELECT 1\0".getBytes(StandardCharsets.UTF_8);
        bytes.write('C');
        writeInt(bytes, 0); // shared backend header
        writeInt(bytes, payload.length);
        bytes.write(payload);
        bytes.write('Z');
        writeInt(bytes, 0);
        return bytes.toByteArray();
    }

    private static void writeInt(OutputStream out, int value) throws IOException {
        out.write((value >>> 24) & 255);
        out.write((value >>> 16) & 255);
        out.write((value >>> 8) & 255);
        out.write(value & 255);
    }

    private static int readInt(InputStream in) throws IOException {
        int a = in.read();
        int b = in.read();
        int c = in.read();
        int d = in.read();
        if ((a | b | c | d) < 0) throw new EOFException();
        return (a << 24) | (b << 16) | (c << 8) | d;
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) throw new EOFException();
        return bytes;
    }

    private static void skipFully(InputStream in, int length) throws IOException {
        readExact(in, length);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) throws IOException {
        writeInt((OutputStream) out, value);
    }

    private static int countEntries(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            return (int) entries.count();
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
            try { Files.deleteIfExists(path); } catch (Exception ignored) {}
        }
    }

    private static final class FakeServer implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final Thread thread;
        private final List<String> queries = Collections.synchronizedList(new ArrayList<>());
        private final List<Integer> unexpectedBytes = Collections.synchronizedList(new ArrayList<>());
        private volatile Throwable failure;

        FakeServer(QueryHandler handler) throws IOException {
            serverSocket = new ServerSocket();
            serverSocket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            thread = new Thread(() -> serve(handler), "fake-netezza-server");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        List<String> queries() {
            return new ArrayList<>(queries);
        }

        List<Integer> unexpectedBytes() {
            return new ArrayList<>(unexpectedBytes);
        }

        Throwable failure() {
            return failure;
        }

        private void serve(QueryHandler handler) {
            try (Socket socket = serverSocket.accept()) {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(5000);
                InputStream in = new BufferedInputStream(socket.getInputStream());
                OutputStream out = new BufferedOutputStream(socket.getOutputStream());
                startup(in, out);
                while (true) {
                    int first = in.read();
                    if (first < 0 || first == 'X') break;
                    if (first != 'P') {
                        unexpectedBytes.add(first);
                        try {
                            int value;
                            while ((value = in.read()) >= 0) unexpectedBytes.add(value);
                        } catch (SocketTimeoutException ignored) {
                        }
                        break;
                    }
                    skipFully(in, 4); // command number
                    ByteArrayOutputStream sqlBytes = new ByteArrayOutputStream();
                    int value;
                    while ((value = in.read()) >= 0 && value != 0) sqlBytes.write(value);
                    if (value < 0) break;
                    String sql = sqlBytes.toString(StandardCharsets.UTF_8);
                    queries.add(sql);
                    handler.handle(sql, in, out, this);
                    out.flush();
                }
            } catch (Throwable t) {
                if (!(t instanceof IOException) && !(t instanceof SocketException)) failure = t;
            }
        }

        private static void startup(InputStream in, OutputStream out) throws IOException {
            // 1. handshake version negotiation
            skipFully(in, 8);
            out.write('N');
            out.flush();
            // 2. database, then SSL request, user and four handshake fields
            readRequestString(in);
            out.write('N');
            out.flush();
            skipFully(in, 10); // SSL negotiation request
            out.write('N');
            out.flush();
            readRequestString(in); // user
            out.write('N');
            out.flush();
            for (int i = 0; i < 4; i++) {
                readRequestString(in);
                out.write('N');
                out.flush();
            }
            // 3. protocol/auth frames
            skipFully(in, 10);
            out.write('N');
            out.flush();
            skipFully(in, 10);
            out.write('N');
            out.flush();
            skipFully(in, 8);
            out.write('N');
            out.flush();
            skipFully(in, 8);
            out.write('N');
            out.flush();
            skipFully(in, 6); // client version/auth request
            // 4. AuthenticationOk, then ReadyForQuery
            out.write('R');
            writeInt(out, 0);
            out.write('Z');
            writeInt(out, 0);
            out.flush();
        }

        private static void readRequestString(InputStream in) throws IOException {
            int total = readInt(in);
            if (total < 4) throw new IOException("invalid request string length " + total);
            skipFully(in, total - 4);
        }

        @Override
        public void close() {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            try {
                thread.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
