package com.particledb;

import org.junit.jupiter.api.Test;
import org.particledb.PdbServerError;
import org.particledb.PdbSqlState;

import java.sql.BatchUpdateException;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A server error's DETAIL / HINT reach {@link PdbException#getDetail()} /
 * {@link PdbException#getHint()}: from the driver's exception directly and
 * through a batch failure's wrapper (unit), and from a live server
 * ({@code PDB_NATIVE_PORT}, skipped when unset).
 */
class DiagFieldsTest {

    @Test
    void fieldsComeFromTheDriverError() {
        SQLException se = PdbSqlState.serverErrorToSqlException("m", 0xea85, "d", "h", null);
        PdbException e = PdbException.fromSqlError(se);
        assertEquals("P0001", e.getSqlState());
        assertEquals("d", e.getDetail());
        assertEquals("h", e.getHint());

        BatchUpdateException be = new BatchUpdateException(se.getMessage(), "P0001", 0, new int[0], se);
        PdbException b = PdbException.fromSqlError(be);
        assertEquals("d", b.getDetail());
        assertEquals("h", b.getHint());

        PdbException none = PdbException.fromSqlError(new SQLException("x", "42000"));
        assertNull(none.getDetail());
        assertNull(none.getHint());
        assertNull(new PdbException("plain").getDetail());

        ParticleDBException pe = new ParticleDBException("Query failed: x", se);
        assertEquals("d", pe.getDetail());
        assertEquals("h", pe.getHint());
        assertNull(new ParticleDBException("plain").getHint());
    }

    @Test
    void liveRaiseCarriesDetailAndHint() {
        String portEnv = System.getenv("PDB_NATIVE_PORT");
        assumeTrue(portEnv != null && !portEnv.isEmpty(), "PDB_NATIVE_PORT not set -- skipping");
        ConnectionOptions opts = ConnectionOptions.builder()
                .host("127.0.0.1")
                .port(Integer.parseInt(portEnv))
                .user("postgres")
                .poolSize(1)
                .maxRetries(0)
                .build();
        try (PdbWireClient db = new PdbWireClient(opts)) {
            PdbException e = assertThrows(PdbException.class, () -> db.execute(
                    "DO $$ BEGIN RAISE EXCEPTION 'm' USING DETAIL = 'd', HINT = 'h'; END $$"));
            assertEquals("P0001", e.getSqlState());
            assertEquals("d", e.getDetail());
            assertEquals("h", e.getHint());
            assertTrue(e.getMessage().contains("m"), e.getMessage());

            e = assertThrows(PdbException.class, () -> db.execute("SELECT 1/0"));
            assertNull(e.getDetail());
            assertNull(e.getHint());
        }
        System.out.println("DIAG_PASS java");
    }
}
