package com.particledb;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Every SDK path binds a whole number with the width its Java type states,
 * as pgjdbc does: Integer integer, Long bigint, Short/Byte smallint,
 * BigInteger numeric. {@code query("SELECT f($1)", 2)} autoboxes to Integer,
 * so it reaches {@code f(int)} exactly as {@code SELECT f(2)} does in
 * PostgreSQL. Before, every whole number was widened to a bigint (42883).
 * Paths: PdbWireClient query/execute, transaction, PdbPreparedStatement
 * setters / bindAll / batch, and the ParticleDB facade.
 */
class IntParamTypingLiveTest {

    private static LiveServer server;
    private static PdbWireClient db;

    @BeforeAll
    static void start() throws Exception {
        assumeTrue(LiveServer.binary() != null, "PDB_BIN not set -- skipping live integer typing tests");
        server = LiveServer.start();
        db = new PdbWireClient(server.options().poolSize(2).build());
        for (String t : new String[] {"smallint", "integer", "bigint", "numeric"}) {
            db.execute("CREATE FUNCTION sipt_f_" + t + "(a " + t + ") RETURNS text AS $$ SELECT '" + t
                    + ":' || a $$ LANGUAGE sql");
        }
        db.execute("CREATE TABLE sipt_k (id bigint PRIMARY KEY, v text)");
        db.execute("INSERT INTO sipt_k SELECT g, 'v' || g FROM generate_series(1, 50) g");
    }

    @AfterAll
    static void stop() {
        if (db != null) db.close();
        if (server != null) server.close();
    }

    private static Object first(List<Map<String, Object>> rows) {
        assertEquals(1, rows.size(), rows.toString());
        return rows.get(0).values().iterator().next();
    }

    @Test
    void queryAndExecuteBindTheBoxedWidth() {
        assertEquals("integer:2", first(db.query("SELECT sipt_f_integer($1)", 2)));
        assertEquals("smallint:2", first(db.query("SELECT sipt_f_smallint($1)", (short) 2)));
        assertEquals("smallint:2", first(db.query("SELECT sipt_f_smallint($1)", (byte) 2)));
        assertEquals("bigint:2", first(db.query("SELECT sipt_f_bigint($1)", 2L)));
        assertEquals("bigint:2", first(db.query("SELECT sipt_f_bigint($1)", 2)));
        assertEquals("numeric:2", first(db.query("SELECT sipt_f_numeric($1)", BigInteger.TWO)));
        PdbException e = assertThrows(PdbException.class, () -> db.query("SELECT sipt_f_integer($1)", 2L));
        assertEquals("42883", e.getSqlState(), e.toString());

        assertEquals("integer", first(db.query("SELECT pg_typeof($1)::text", 2)));
        assertEquals("integer", first(db.query("SELECT pg_typeof($1)::text", Integer.MIN_VALUE)));
        assertEquals("bigint", first(db.query("SELECT pg_typeof($1)::text", 2L)));
        assertEquals("smallint", first(db.query("SELECT pg_typeof($1)::text", (short) 2)));
        assertEquals("numeric", first(db.query("SELECT pg_typeof($1)::text", BigInteger.TWO.pow(70))));
        assertEquals("1180591620717411303424", first(db.query("SELECT $1::text", BigInteger.TWO.pow(70))));
        assertEquals("integer[]", first(db.query("SELECT pg_typeof(ARRAY[$1, $2])::text", 1, 2)));
        // A repeated placeholder binds the same value (and width) at each occurrence.
        assertEquals("integer:7|integer", first(db.query("SELECT sipt_f_integer($1) || '|' || pg_typeof($1)", 7)));

        // Overflow is the declared width's.
        e = assertThrows(PdbException.class, () -> db.query("SELECT ($1 * 100000)::text", 30000));
        assertEquals("22003", e.getSqlState(), e.toString());
        assertEquals("3000000000", first(db.query("SELECT ($1 * 100000)::text", 30000L)));

        // Bigint key: every width finds the row; writes touch exactly it.
        assertEquals("v7", first(db.query("SELECT v FROM sipt_k WHERE id = $1", 7)));
        assertEquals("v7", first(db.query("SELECT v FROM sipt_k WHERE id = $1", (short) 7)));
        assertEquals("v7", first(db.query("SELECT v FROM sipt_k WHERE id = $1", BigInteger.valueOf(7))));
        assertEquals(1L, db.execute("UPDATE sipt_k SET v = $1 WHERE id = $2", "u8", 8));
        assertEquals("u8", first(db.query("SELECT v FROM sipt_k WHERE id = $1", 8L)));
        assertEquals(0L, db.execute("DELETE FROM sipt_k WHERE id = $1", 999));
    }

    @Test
    void transactionBindsTheBoxedWidth() {
        Object[] got = new Object[2];
        db.transaction(tx -> {
            got[0] = first(tx.query("SELECT sipt_f_integer($1)", 3));
            got[1] = first(tx.query("SELECT pg_typeof($1)::text", (short) 3));
        });
        assertEquals("integer:3", got[0]);
        assertEquals("smallint", got[1]);
    }

    @Test
    void preparedStatementSettersAndBatch() {
        try (PdbPreparedStatement ps = db.prepareStatement("SELECT sipt_f_integer($1) || '|' || pg_typeof($2)")) {
            ps.setInt(1, 4).setShort(2, (short) 4);
            assertEquals("integer:4|smallint", first(ps.executeQuery()));
            ps.setInt(1, 5).setLong(2, 5);
            assertEquals("integer:5|bigint", first(ps.executeQuery()));
            ps.bindAll(6, BigInteger.TEN);
            assertEquals("integer:6|numeric", first(ps.executeQuery()));
        }
        db.execute("CREATE TABLE sipt_b (t text)");
        try (PdbPreparedStatement ps = db.prepareStatement(
                "INSERT INTO sipt_b SELECT pg_typeof($1)::text || ':' || sipt_f_integer($2)")) {
            ps.setInt(1, 1).setInt(2, 1).addBatch();
            ps.setShort(1, (short) 2).setInt(2, 2).addBatch();
            ps.setLong(1, 3).setInt(2, 3).addBatch();
            assertArrayEquals(new long[] {1, 1, 1}, ps.executeBatch());
        }
        assertEquals("bigint:integer:3,integer:integer:1,smallint:integer:2",
                first(db.query("SELECT string_agg(t, ',' ORDER BY t) FROM sipt_b")));
    }

    @Test
    void particleDbFacadeBindsTheBoxedWidth() {
        Config cfg = Config.builder().host("127.0.0.1").port(server.port).build();
        try (ParticleDB p = new ParticleDB(cfg)) {
            assertEquals("integer:9", p.query("SELECT sipt_f_integer(?)", 9).getRows().get(0).get(0));
            assertEquals("bigint", p.query("SELECT pg_typeof(?)::text", 9L).getRows().get(0).get(0));
            assertEquals("smallint", p.query("SELECT pg_typeof(?)::text", (short) 9).getRows().get(0).get(0));
        }
    }
}
