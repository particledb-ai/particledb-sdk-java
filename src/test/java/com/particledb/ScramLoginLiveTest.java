package com.particledb;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * SCRAM login through {@link PdbWireClient} against a REAL server (the
 * shipped binary). Skipped unless PDB_AUTH_PORT points at a server started
 * with {@code --auth-method scram-sha-256 --pg-password <pw>}; PDB_AUTH_USER
 * (default {@code postgres}) and PDB_AUTH_PASS name the role, PDB_AUTH_HOST
 * defaults to 127.0.0.1.
 */
public class ScramLoginLiveTest {

    private static final String PORT = System.getenv("PDB_AUTH_PORT");
    private static final String USER = System.getenv().getOrDefault("PDB_AUTH_USER", "postgres");
    private static final String PASS = System.getenv().getOrDefault("PDB_AUTH_PASS", "");
    private static final String HOST = System.getenv().getOrDefault("PDB_AUTH_HOST", "127.0.0.1");

    private static ConnectionOptions opts(String user, String pass) {
        return ConnectionOptions.builder().host(HOST).port(Integer.parseInt(PORT))
                .poolSize(1).maxRetries(0).user(user).password(pass).build();
    }

    @Test
    void rightPasswordLogsInAsTheRole() {
        assumeTrue(PORT != null, "PDB_AUTH_PORT not set");
        try (PdbWireClient db = new PdbWireClient(opts(USER, PASS))) {
            List<Map<String, Object>> rows = db.query("SELECT current_user AS u");
            assertEquals(1, rows.size(), rows.toString());
            assertEquals(USER, String.valueOf(rows.get(0).get("u")));
        }
    }

    @Test
    void wrongPasswordIs28P01() {
        assumeTrue(PORT != null, "PDB_AUTH_PORT not set");
        try (PdbWireClient db = new PdbWireClient(opts(USER, PASS + "-wrong"))) {
            PdbException e = assertThrows(PdbException.class, () -> db.query("SELECT 1"));
            assertEquals("28P01", e.getSqlState(), e.getMessage());
            assertTrue(e.getMessage().contains("password authentication failed for user \"" + USER + "\""),
                    e.getMessage());
        }
    }

    @Test
    void unknownUserIsTheSame28P01() {
        assumeTrue(PORT != null, "PDB_AUTH_PORT not set");
        try (PdbWireClient db = new PdbWireClient(opts("no_such_role_e2e", PASS))) {
            PdbException e = assertThrows(PdbException.class, () -> db.query("SELECT 1"));
            assertEquals("28P01", e.getSqlState(), e.getMessage());
            assertTrue(e.getMessage().contains("password authentication failed for user \"no_such_role_e2e\""),
                    e.getMessage());
        }
    }
}
