package com.justybase.netezza;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class ExternalTableSqlTest {
    @Test
    void ordinaryAndIncompleteStatementsDoNotAllowTransfers() {
        String[] statements = {
                null,
                "",
                "SELECT 1",
                "SELECT version()",
                "SELECT * FROM JUST_DATA.ADMIN.DIMDATE",
                "SELECT * FROM EXTERNAL 'C:\\data\\file.csv'",
                "SELECT * FROM T USING (REMOTESOURCE 'jdbc')",
                "CREATE EXTERNAL TABLE 'C:\\data\\out.dat' AS SELECT 1"
        };
        for (String sql : statements) {
            ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(sql);
            assertFalse(analysis.allowsTransfer(), String.valueOf(sql));
            assertFalse(analysis.matchesPath("x"), String.valueOf(sql));
            if (sql == null || !sql.toUpperCase(Locale.ROOT).contains("EXTERNAL")) {
                assertFalse(analysis.matchesPath("C:\\data\\file.csv"), String.valueOf(sql));
            }
        }
    }

    @Test
    void loadStatementAllowsTransferAndMatchesItsLiteralPath() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "INSERT INTO TARGET SELECT * FROM EXTERNAL 'C:\\data\\source.csv' "
                        + "USING (REMOTESOURCE 'jdbc' DELIMITER '|' LOGDIR 'C:\\data\\logs')");
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath("C:\\data\\source.csv"));
        assertFalse(analysis.matchesPath("C:\\data\\other.csv"));
        assertTrue(analysis.matchesLogDirectory("C:\\data\\logs"));
        assertFalse(analysis.matchesLogDirectory("C:\\data\\other"));
    }

    @Test
    void createExternalTableStatementMatchesTargetPath() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "CREATE EXTERNAL TABLE 'C:\\data\\target.dat' "
                        + "USING (REMOTESOURCE 'jdbc' DELIMITER '|') AS SELECT * FROM SRC");
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath("C:\\data\\target.dat"));
        assertFalse(analysis.matchesPath("C:\\data\\another.dat"));
    }

    @Test
    void multipleExternalPathsAreAllAccepted() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc') "
                        + "UNION ALL SELECT * FROM EXTERNAL 'C:\\data\\b.csv' USING (REMOTESOURCE 'jdbc')");
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath("C:\\data\\a.csv"));
        assertTrue(analysis.matchesPath("C:\\data\\b.csv"));
        assertFalse(analysis.matchesPath("C:\\data\\c.csv"));
    }

    @Test
    void dataObjectLiteralIsAcceptedAsAPath() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc') "
                        + "DATAOBJECT('C:\\data\\b.csv')");
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath("C:\\data\\a.csv"));
        assertTrue(analysis.matchesPath("C:\\data\\b.csv"));
    }

    @Test
    void logDirectoryIsMatchedOnlyWhenDeclared() {
        ExternalTableSql.Analysis declared = ExternalTableSql.analyze(
                "CREATE EXTERNAL TABLE 'C:\\data\\target.dat' "
                        + "USING (REMOTESOURCE 'jdbc' LOGDIR 'C:\\data\\logs') AS SELECT 1");
        ExternalTableSql.Analysis undeclared = ExternalTableSql.analyze(
                "CREATE EXTERNAL TABLE 'C:\\data\\target.dat' "
                        + "USING (REMOTESOURCE 'jdbc') AS SELECT 1");
        assertTrue(declared.allowsTransfer());
        assertTrue(declared.matchesLogDirectory("C:\\data\\logs"));
        assertFalse(declared.matchesLogDirectory("C:\\data\\other"));
        assertTrue(undeclared.allowsTransfer());
        assertTrue(undeclared.matchesLogDirectory("C:\\anything\\at\\all"));
    }

    @Test
    void logDirAcceptsBareAndEqualsForms() {
        ExternalTableSql.Analysis bare = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc' LOGDIR C:\\logs\\nz)");
        ExternalTableSql.Analysis equals = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc' LOGDIR = '/var/log/nz')");
        assertTrue(bare.matchesLogDirectory("C:\\logs\\nz"));
        assertFalse(bare.matchesLogDirectory("C:\\logs\\other"));
        assertTrue(equals.matchesLogDirectory("/var/log/nz"));
        assertFalse(equals.matchesLogDirectory("/var/log/other"));
    }

    @Test
    void escapedQuoteInLiteralIsDecoded() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL 'C:\\data\\it''s.csv' USING (REMOTESOURCE 'jdbc')");
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath("C:\\data\\it's.csv"));
        assertFalse(analysis.matchesPath("C:\\data\\its.csv"));
    }

    @Test
    void pathNormalizationMatchesEquivalentForms() throws Exception {
        Path directory = Files.createTempDirectory("nz-extab-sql-norm");
        try {
            String declared = directory.resolve("nested").resolve("..").resolve("file.dat").toString();
            String normalized = directory.resolve("file.dat").toAbsolutePath().normalize().toString();
            String sql = "SELECT * FROM EXTERNAL '" + declared.replace("'", "''")
                    + "' USING (REMOTESOURCE 'jdbc')";
            ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(sql);
            assertTrue(analysis.allowsTransfer());
            assertTrue(analysis.matchesPath(normalized));
            assertTrue(analysis.matchesPath(declared));
            assertFalse(analysis.matchesPath(directory.resolve("other.dat").toString()));
        } finally {
            Files.deleteIfExists(directory);
        }
    }

    @Test
    void pathMatchingDoesNotAcceptPrefixOrTrailingText() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc')");
        assertFalse(analysis.matchesPath("C:\\data\\a.csv.bak"));
        assertFalse(analysis.matchesPath("C:\\data\\a.csv\\x"));
        assertFalse(analysis.matchesPath("C:\\data\\"));
        assertFalse(analysis.matchesPath(""));
    }

    @Test
    void pathMatchingFollowsPlatformCaseRules() throws Exception {
        Path directory = Files.createTempDirectory("nz-extab-sql-case");
        try {
            String mixed = directory.resolve("Data.CSV").toString();
            String lower = directory.resolve("data.csv").toString();
            ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                    "SELECT * FROM EXTERNAL '" + mixed.replace("'", "''") + "' USING (REMOTESOURCE 'jdbc')");
            assertEquals(ExternalTableSql.isWindows(), analysis.matchesPath(lower));
        } finally {
            Files.delete(directory);
        }
    }

    @Test
    void missingPathLiteralAuthorizesNoServerPath() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL source USING (REMOTESOURCE 'jdbc')");
        assertTrue(analysis.allowsTransfer());
        assertFalse(analysis.matchesPath("source"));
        assertFalse(analysis.matchesPath(""));
    }

    @Test
    void wordsInsideLiteralsIdentifiersAndCommentsDoNotEnableTransfers() {
        String[] statements = {
                "SELECT 'REMOTESOURCE' FROM EXTERNAL 'C:\\data\\a.csv'",
                "SELECT 'EXTERNAL' FROM T USING (REMOTESOURCE 'jdbc')",
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' -- REMOTESOURCE 'jdbc'",
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' /* REMOTESOURCE 'jdbc' */",
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (\"REMOTESOURCE\" 'jdbc')",
                "SELECT $$REMOTESOURCE$$ FROM EXTERNAL 'C:\\data\\a.csv'"
        };
        for (String sql : statements) {
            assertFalse(ExternalTableSql.analyze(sql).allowsTransfer(), sql);
        }
    }

    @Test
    void unterminatedConstructsFailClosed() {
        String[] statements = {
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc') /* unterminated",
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc') 'unterminated",
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc') \"unterminated",
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' USING (REMOTESOURCE 'jdbc') $tag$unterminated"
        };
        for (String sql : statements) {
            ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(sql);
            assertFalse(analysis.allowsTransfer(), sql);
            assertFalse(analysis.matchesPath("C:\\data\\a.csv"), sql);
        }
    }

    @Test
    void commentsBetweenTokensAreIgnoredWithoutBreakingTheStatement() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "SELECT * FROM /* c1 */ EXTERNAL 'C:\\data\\a.csv' -- c2\n"
                        + "USING (REMOTESOURCE 'jdbc' /* c3 */ LOGDIR 'C:\\logs')");
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath("C:\\data\\a.csv"));
        assertTrue(analysis.matchesLogDirectory("C:\\logs"));
    }

    @Test
    void nestedBlockCommentsAreHandled() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL 'C:\\data\\a.csv' /* outer /* inner */ still outer */ "
                        + "USING (REMOTESOURCE 'jdbc')");
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath("C:\\data\\a.csv"));
    }

    @Test
    void dollarQuotedLiteralIsDecodedAsAStringToken() {
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(
                "SELECT * FROM EXTERNAL $tag$C:\\data\\dollar.csv$tag$ USING (REMOTESOURCE 'jdbc')");
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath("C:\\data\\dollar.csv"));
    }

    @Test
    void bulkInsertMarkerIsMatchedAsTheOnlyPath() {
        String marker = "NZ_BULK_0123456789abcdef0123456789abcdef";
        String sql = "INSERT INTO TARGET SELECT c0, c1 FROM EXTERNAL '" + marker
                + "' (c0 int, c1 varchar(10)) USING (REMOTESOURCE 'jdbc' DELIMITER '\\t')";
        ExternalTableSql.Analysis analysis = ExternalTableSql.analyze(sql);
        assertTrue(analysis.allowsTransfer());
        assertTrue(analysis.matchesPath(marker));
        assertFalse(analysis.matchesPath("C:\\data\\file.csv"));
        assertTrue(analysis.matchesLogDirectory("C:\\anything"));
    }
}
