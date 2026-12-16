/*
 * Copyright Krzysztof Duśko
 * SPDX-License-Identifier: Apache-2.0
 * Original copyright notices are retained in LICENSE.
 */
package com.justybase.netezza;

import java.util.Properties;

/**
 * Per-statement authorization and connection-local policy for external-table
 * transfers. The statement analysis is computed from the SQL actually sent;
 * the kill switch and localDataDir come from the connection properties.
 */
final class ExternalTableContext {
    private final ExternalTableSql.Analysis analysis;
    private final String localDataDir;
    private final boolean transfersEnabled;

    ExternalTableContext(ExternalTableSql.Analysis analysis, String localDataDir, boolean transfersEnabled) {
        this.analysis = analysis == null ? ExternalTableSql.Analysis.NONE : analysis;
        this.localDataDir = localDataDir == null || localDataDir.isBlank() ? null : localDataDir;
        this.transfersEnabled = transfersEnabled;
    }

    static ExternalTableContext denyAll() {
        return new ExternalTableContext(ExternalTableSql.Analysis.NONE, null, true);
    }

    static ExternalTableContext forStatement(Properties options, String sql) {
        boolean enabled = !"false".equalsIgnoreCase(options.getProperty("externalTableTransfers", "true"));
        return new ExternalTableContext(ExternalTableSql.analyze(sql), options.getProperty("localDataDir"), enabled);
    }

    ExternalTableSql.Analysis analysis() {
        return analysis;
    }

    String localDataDir() {
        return localDataDir;
    }

    boolean transfersEnabled() {
        return transfersEnabled;
    }

    boolean permitsTransfers(boolean bulkMode) {
        return transfersEnabled && (bulkMode || analysis.allowsTransfer());
    }

    String describeRefusal() {
        return !transfersEnabled
                ? "external-table transfers are disabled (externalTableTransfers=false)"
                : "the current statement did not name an EXTERNAL table with REMOTESOURCE";
    }

    void requireServerPath(String serverPath) throws ExternalTableRefusedException {
        if (!analysis.matchesPath(serverPath)) {
            throw refuse("the server named '" + serverPath + "', which the current statement did not name");
        }
    }

    void requireLogDirectory(String serverLogDirectory) throws ExternalTableRefusedException {
        if (!analysis.matchesLogDirectory(serverLogDirectory)) {
            throw refuse("the server named log directory '" + serverLogDirectory
                    + "', which the current statement did not declare in LOGDIR");
        }
    }

    ExternalTableRefusedException refuse(String detail) {
        return new ExternalTableRefusedException(detail);
    }
}
