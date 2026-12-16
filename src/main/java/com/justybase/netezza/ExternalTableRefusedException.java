/*
 * Copyright Krzysztof Duśko
 * SPDX-License-Identifier: Apache-2.0
 * Original copyright notices are retained in LICENSE.
 */
package com.justybase.netezza;

import java.sql.SQLException;

/**
 * A server-requested external-table file transfer was refused because the
 * statement, path, directory or log metadata did not pass the transfer gate.
 * The payload may only be half-read, so the connection is faulted and must be
 * re-established instead of being reused.
 */
final class ExternalTableRefusedException extends SQLException {
    ExternalTableRefusedException(String detail) {
        super("Refusing a server-requested external-table file transfer: " + detail + ".\n"
                + "The connection is no longer safe to reuse; reconnect is required. "
                + "External-table files require localDataDir, and transfers are only accepted for "
                + "statements that name an EXTERNAL table with REMOTESOURCE. "
                + "Set externalTableTransfers=false if the application does not use external tables.",
                "08006");
    }
}
