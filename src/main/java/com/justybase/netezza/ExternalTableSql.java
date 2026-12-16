/*
 * Copyright Krzysztof Duśko
 * SPDX-License-Identifier: Apache-2.0
 * Original copyright notices are retained in LICENSE.
 */
package com.justybase.netezza;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Classifies one statement for external-table transfers and extracts the
 * literal local paths it names. A server-provided transfer message is only
 * honoured when the statement the driver just sent names an EXTERNAL table
 * with REMOTESOURCE and the path the server names matches a literal from that
 * statement.
 *
 * <p>The scanner skips string literals, quoted identifiers, dollar-quoted
 * strings, line comments and block comments, so a keyword inside a literal or
 * comment never activates transfers. Unterminated constructs make the
 * statement unparseable, and an unparseable statement fails closed.</p>
 */
final class ExternalTableSql {
    private enum Kind { WORD, STRING, OTHER }

    private record Token(Kind kind, String value, int start, int end) {}

    private ExternalTableSql() {}

    static final class Analysis {
        static final Analysis NONE = new Analysis(false, false, List.of(), List.of(), false);

        private final boolean hasExternal;
        private final boolean hasRemoteSource;
        private final boolean unparseable;
        private final List<String> paths;
        private final List<String> logDirectories;

        Analysis(boolean hasExternal, boolean hasRemoteSource, List<String> paths,
                 List<String> logDirectories, boolean unparseable) {
            this.hasExternal = hasExternal;
            this.hasRemoteSource = hasRemoteSource;
            this.paths = List.copyOf(paths);
            this.logDirectories = List.copyOf(logDirectories);
            this.unparseable = unparseable;
        }

        boolean allowsTransfer() {
            return !unparseable && hasExternal && hasRemoteSource;
        }

        boolean matchesPath(String serverPath) {
            return serverPath != null && matches(serverPath, paths);
        }

        /**
         * When the statement declared LOGDIR the server directory must match
         * one of them; without LOGDIR any server directory passes the check
         * (the log is still written inside localDataDir, never there).
         */
        boolean matchesLogDirectory(String serverLogDirectory) {
            return logDirectories.isEmpty() || (serverLogDirectory != null && matches(serverLogDirectory, logDirectories));
        }

        private static boolean matches(String serverValue, List<String> declared) {
            if (declared.isEmpty()) return false;
            boolean windows = isWindows();
            for (String candidate : declared) {
                if (equalsPath(candidate, serverValue, windows)) return true;
                String normalizedCandidate = normalizePath(candidate);
                String normalizedServer = normalizePath(serverValue);
                if (normalizedCandidate != null && normalizedServer != null
                        && equalsPath(normalizedCandidate, normalizedServer, windows)) return true;
            }
            return false;
        }

        private static boolean equalsPath(String left, String right, boolean windows) {
            return windows ? left.equalsIgnoreCase(right) : left.equals(right);
        }

        private static String normalizePath(String path) {
            try {
                Path normalized = Path.of(path).toAbsolutePath().normalize();
                String text = normalized.toString();
                Path root = normalized.getRoot();
                String rootText = root == null ? "" : root.toString();
                while (text.length() > 1 && (text.endsWith("\\") || text.endsWith("/"))
                        && !text.equals(rootText)) {
                    text = text.substring(0, text.length() - 1);
                }
                return text;
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    static Analysis analyze(String sql) {
        if (sql == null || sql.isEmpty()) return Analysis.NONE;
        String lower = sql.toLowerCase(Locale.ROOT);
        if (!lower.contains("external") && !lower.contains("remotesource")) return Analysis.NONE;

        List<Token> tokens = tokenize(sql);
        if (tokens == null) return new Analysis(false, false, List.of(), List.of(), true);

        boolean hasExternal = false;
        boolean hasRemoteSource = false;
        List<String> paths = new ArrayList<>(4);
        List<String> logDirectories = new ArrayList<>(2);

        for (int index = 0; index < tokens.size(); index++) {
            Token token = tokens.get(index);
            if (token.kind != Kind.WORD) continue;
            switch (token.value.toUpperCase(Locale.ROOT)) {
                case "EXTERNAL" -> {
                    hasExternal = true;
                    if (index + 1 < tokens.size() && tokens.get(index + 1).kind == Kind.WORD
                            && tokens.get(index + 1).value.equalsIgnoreCase("TABLE")) {
                        String tablePath = stringAfter(tokens, index + 2);
                        if (tablePath != null) paths.add(tablePath);
                    } else {
                        String loadPath = stringAfter(tokens, index + 1);
                        if (loadPath != null) paths.add(loadPath);
                    }
                }
                case "REMOTESOURCE" -> hasRemoteSource = true;
                case "DATAOBJECT" -> {
                    String dataObjectPath = stringAfter(tokens, index + 1);
                    if (dataObjectPath != null) paths.add(dataObjectPath);
                }
                case "LOGDIR" -> {
                    String logDirectory = stringAfter(tokens, index + 1);
                    if (logDirectory != null) {
                        logDirectories.add(logDirectory);
                    } else {
                        String bare = bareValueAfter(sql, tokens, index + 1);
                        if (bare != null) logDirectories.add(bare);
                    }
                }
                default -> {
                }
            }
        }

        if (!hasExternal && !hasRemoteSource) return Analysis.NONE;
        return new Analysis(hasExternal, hasRemoteSource, paths, logDirectories, false);
    }

    private static String stringAfter(List<Token> tokens, int index) {
        if (index >= tokens.size()) return null;
        Token token = tokens.get(index);
        if (token.kind == Kind.STRING) return token.value;
        if (token.kind == Kind.OTHER && (token.value.equals("=") || token.value.equals("("))) {
            if (index + 1 < tokens.size() && tokens.get(index + 1).kind == Kind.STRING) {
                return tokens.get(index + 1).value;
            }
        }
        return null;
    }

    private static String bareValueAfter(String sql, List<Token> tokens, int index) {
        if (index >= tokens.size()) return null;
        if (tokens.get(index).kind == Kind.OTHER && tokens.get(index).value.equals("=")) {
            index++;
            if (index >= tokens.size()) return null;
        }
        int start = tokens.get(index).start;
        int end = start;
        while (end < sql.length()) {
            char c = sql.charAt(end);
            if (Character.isWhitespace(c) || c == ')' || c == ',' || c == ';') break;
            end++;
        }
        return end > start ? sql.substring(start, end) : null;
    }

    private static List<Token> tokenize(String sql) {
        List<Token> tokens = new ArrayList<>(16);
        int index = 0;
        int length = sql.length();
        while (index < length) {
            char current = sql.charAt(index);

            if (Character.isWhitespace(current)) {
                index++;
                continue;
            }

            if (current == '\'') {
                int start = index++;
                StringBuilder value = new StringBuilder();
                boolean closed = false;
                while (index < length) {
                    char ch = sql.charAt(index);
                    if (ch == '\'') {
                        if (index + 1 < length && sql.charAt(index + 1) == '\'') {
                            value.append('\'');
                            index += 2;
                            continue;
                        }
                        index++;
                        closed = true;
                        break;
                    }
                    value.append(ch);
                    index++;
                }
                if (!closed) return null;
                tokens.add(new Token(Kind.STRING, value.toString(), start, index));
                continue;
            }

            if (current == '"') {
                int start = index++;
                boolean closed = false;
                while (index < length) {
                    if (sql.charAt(index) == '"') {
                        if (index + 1 < length && sql.charAt(index + 1) == '"') {
                            index += 2;
                            continue;
                        }
                        index++;
                        closed = true;
                        break;
                    }
                    index++;
                }
                if (!closed) return null;
                // A quoted identifier is never a keyword or a path literal.
                tokens.add(new Token(Kind.OTHER, "", start, index));
                continue;
            }

            if (current == '-' && index + 1 < length && sql.charAt(index + 1) == '-') {
                index += 2;
                while (index < length && sql.charAt(index) != '\n') index++;
                continue;
            }

            if (current == '/' && index + 1 < length && sql.charAt(index + 1) == '*') {
                int depth = 1;
                index += 2;
                while (index < length && depth > 0) {
                    if (index + 1 < length && sql.charAt(index) == '/' && sql.charAt(index + 1) == '*') {
                        depth++;
                        index += 2;
                    } else if (index + 1 < length && sql.charAt(index) == '*' && sql.charAt(index + 1) == '/') {
                        depth--;
                        index += 2;
                    } else {
                        index++;
                    }
                }
                if (depth != 0) return null;
                continue;
            }

            if (current == '$') {
                int start = index;
                int tagEnd = index + 1;
                while (tagEnd < length) {
                    char ch = sql.charAt(tagEnd);
                    if (!(Character.isLetterOrDigit(ch) || ch == '_')) break;
                    tagEnd++;
                }
                if (tagEnd < length && sql.charAt(tagEnd) == '$') {
                    String tag = sql.substring(index + 1, tagEnd);
                    String terminator = "$" + tag + "$";
                    int contentStart = tagEnd + 1;
                    int close = sql.indexOf(terminator, contentStart);
                    if (close < 0) return null;
                    tokens.add(new Token(Kind.STRING, sql.substring(contentStart, close), start, close + terminator.length()));
                    index = close + terminator.length();
                    continue;
                }
                tokens.add(new Token(Kind.OTHER, "$", start, start + 1));
                index++;
                continue;
            }

            if (Character.isLetter(current) || current == '_') {
                int start = index++;
                while (index < length) {
                    char ch = sql.charAt(index);
                    if (!(Character.isLetterOrDigit(ch) || ch == '_' || ch == '$')) break;
                    index++;
                }
                tokens.add(new Token(Kind.WORD, sql.substring(start, index), start, index));
                continue;
            }

            tokens.add(new Token(Kind.OTHER, String.valueOf(current), index, index + 1));
            index++;
        }
        return tokens;
    }
}
