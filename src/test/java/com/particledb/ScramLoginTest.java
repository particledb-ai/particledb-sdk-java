package com.particledb;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Native-wire login through {@link PdbWireClient}: the SDK hands
 * {@link ConnectionOptions} credentials and the cleartext opt-in to the
 * JDBC driver, which runs SCRAM-SHA-256 (the native wire's {@code AUTH_SASL} exchange).
 *
 * <p>{@link WireStub} is a plain {@link ServerSocket} speaking the frame
 * layout (v1-framed HELLO / HELLO_OK offering the v2 mux, v2 frames after
 * that, as the driver requires) and the SERVER half of SCRAM
 * with its own math (JDK PBKDF2), recording every frame the client sends. It
 * asserts what reaches the wire from the SDK's options, not the driver's
 * internals; the driver's own suite covers SCRAM in depth.
 */
public class ScramLoginTest {

    static final int AUTH = 0x20;      // CAP_AUTH_REQUIRED (caps byte)
    static final int SCRAM = 0x40;     // CAP_EXT_SCRAM (ext byte 0)
    static final int CAP_V2_MUX = 0x02;
    static final byte FLAG_END_STREAM = 0x01;
    static final String SERVER_PASSWORD = "s3cret";
    static final byte[] SALT = "pdb-test-salt-16".getBytes(StandardCharsets.US_ASCII);

    // ── option plumbing ───────────────────────────────────────────────────

    @Test
    void driverPropertiesCarryCredentialsAndOptIn() {
        Properties p = PdbWireClient.Pool.driverProperties(ConnectionOptions.builder()
                .user("alice").password("pw").allowCleartextPassword(true).build());
        assertEquals("alice", p.getProperty("user"));
        assertEquals("pw", p.getProperty("password"));
        assertEquals("true", p.getProperty("allowCleartextPassword"));
    }

    @Test
    void driverPropertiesDefaultToNoCredentialsAndNoOptIn() {
        Properties p = PdbWireClient.Pool.driverProperties(ConnectionOptions.defaults());
        assertTrue(p.isEmpty(), p.toString());
        assertFalse(ConnectionOptions.defaults().isAllowCleartextPassword());
    }

    @Test
    void toStringNeverPrintsThePassword() {
        String s = ConnectionOptions.builder().user("alice").password("hunter2").build().toString();
        assertFalse(s.contains("hunter2"), s);
        assertTrue(s.contains("<redacted>"), s);
    }

    @Test
    void theDriverOnTheClasspathSpeaksNativeScram() {
        // The SDK delegates login to the JDBC driver (1.0.13 or later); an
        // older driver would send the password in cleartext.
        assertDoesNotThrow(() -> Class.forName("org.particledb.wire.ScramClient"),
                "particledb-jdbc on the classpath predates native SCRAM; use particledb-jdbc 1.0.13 or later");
    }

    // ── fake server ───────────────────────────────────────────────────────

    enum Mode { HONEST, FORGED_SIGNATURE, LOW_ITERATIONS, FOREIGN_NONCE }

    static final class Frame {
        final int type; final int stream; final byte[] payload;
        Frame(int type, int stream, byte[] payload) { this.type = type; this.stream = stream; this.payload = payload; }
    }

    static final class WireStub implements AutoCloseable {
        final ServerSocket server;
        final int caps, ext;
        final Mode mode;
        final List<Frame> received = new CopyOnWriteArrayList<>();
        volatile String saslUser;
        volatile boolean authenticated;
        final Thread thread;

        WireStub(int caps, int ext, Mode mode) throws IOException {
            this.caps = caps; this.ext = ext; this.mode = mode;
            server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(this::serve, "pdb-wire-stub");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return server.getLocalPort(); }

        List<Integer> types() {
            List<Integer> t = new ArrayList<>();
            for (Frame f : received) t.add(f.type);
            return t;
        }

        private void serve() {
            try (Socket s = server.accept()) {
                DataInputStream in = new DataInputStream(s.getInputStream());
                OutputStream out = s.getOutputStream();
                Frame h = read(in);
                if (h == null) return;
                byte hc = (byte) (caps | CAP_V2_MUX);
                byte[] ok = ext == 0
                        ? new byte[]{2, hc, 1, 100, 0, 0, 0, 0, 0, 1, 0}
                        : new byte[]{2, hc, 1, 100, 0, 0, 0, 0, 0, 1, 0, 1, (byte) ext};
                writeV1(out, 0x80, h.stream, ok);
                String bare = "", serverFirst = "", nonce = "";
                while (true) {
                    Frame f = readV2(in);
                    if (f == null) return;
                    received.add(f);
                    if (f.type == 0x0C && f.payload[0] == 1) {
                        ByteBuffer b = ByteBuffer.wrap(f.payload).order(ByteOrder.LITTLE_ENDIAN);
                        b.get();
                        byte[] m = new byte[b.getShort()]; b.get(m);
                        byte[] u = new byte[b.getInt()]; b.get(u);
                        byte[] c = new byte[b.getInt()]; b.get(c);
                        saslUser = new String(u, StandardCharsets.UTF_8);
                        bare = new String(c, StandardCharsets.UTF_8).substring(3);
                        String cn = bare.substring(bare.indexOf(",r=") + 3);
                        nonce = mode == Mode.FOREIGN_NONCE ? "other" + cn : cn + "SrvNonce42";
                        int iters = mode == Mode.LOW_ITERATIONS ? 1024 : 4096;
                        serverFirst = "r=" + nonce + ",s=" + Base64.getEncoder().encodeToString(SALT) + ",i=" + iters;
                        write(out, 0x9A, 0, saslResp(1, serverFirst));
                    } else if (f.type == 0x0C && f.payload[0] == 2) {
                        int len = ByteBuffer.wrap(f.payload, 1, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                        String cf = new String(f.payload, 5, len, StandardCharsets.UTF_8);
                        int pAt = cf.lastIndexOf(",p=");
                        String withoutProof = cf.substring(0, pAt);
                        byte[] proof = Base64.getDecoder().decode(cf.substring(pAt + 3));
                        String am = bare + "," + serverFirst + "," + withoutProof;
                        byte[] salted = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                                .generateSecret(new PBEKeySpec(SERVER_PASSWORD.toCharArray(), SALT, 4096, 256))
                                .getEncoded();
                        byte[] stored = sha256(hmac(salted, "Client Key"));
                        byte[] sig = hmac(stored, am);
                        byte[] ck = new byte[32];
                        for (int k = 0; k < 32; k++) ck[k] = (byte) (proof[k] ^ sig[k]);
                        if (!withoutProof.equals("c=biws,r=" + nonce) || !MessageDigest.isEqual(sha256(ck), stored)) {
                            error(out, 0x14, "28P01: password authentication failed for user \"" + saslUser + "\"");
                            return;
                        }
                        byte[] v = hmac(hmac(salted, "Server Key"), am);
                        if (mode == Mode.FORGED_SIGNATURE) v[0]++;
                        authenticated = true;
                        write(out, 0x9A, 0, saslResp(2, "v=" + Base64.getEncoder().encodeToString(v)));
                    } else if (f.type == 0x09) {
                        authenticated = true;
                        write(out, 0x82, f.stream, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(1).array());
                    } else if (f.type == 0x03) {
                        write(out, 0x84, f.stream, new byte[0]);
                    } else if (f.type == 0x04) {
                        return;
                    } else if (f.type == 0x01) {
                        // A statement the driver sends at connect (session settings): OK.
                        write(out, 0x82, f.stream, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(0).array());
                    }
                    // Flow-control frames (WINDOW_UPDATE, ...) need no answer.
                }
            } catch (Exception ignored) {
                // the client hung up
            }
        }

        static Frame readV2(DataInputStream in) throws IOException {
            byte[] hdr = new byte[11];
            try { in.readFully(hdr); } catch (IOException e) { return null; }
            ByteBuffer b = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            if (b.get() != 2) throw new IOException("expected a v2 frame");
            int type = b.get() & 0xFF;
            b.get();
            int stream = b.getInt();
            byte[] p = new byte[b.getInt()];
            in.readFully(p);
            return new Frame(type, stream, p);
        }

        /** v2 frame: [u8 2][u8 type][u8 flags=END_STREAM][u32 stream][u32 len]. */
        static void write(OutputStream out, int type, int stream, byte[] p) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(11 + p.length).order(ByteOrder.LITTLE_ENDIAN);
            b.put((byte) 2).put((byte) type).put(FLAG_END_STREAM).putInt(stream).putInt(p.length).put(p);
            out.write(b.array());
            out.flush();
        }

        static Frame read(DataInputStream in) throws IOException {
            byte[] hdr = new byte[8];
            try { in.readFully(hdr); } catch (IOException e) { return null; }
            ByteBuffer b = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            int len = b.getInt();
            int stream = b.getShort() & 0xFFFF;
            int type = b.get() & 0xFF;
            byte[] p = new byte[len];
            in.readFully(p);
            return new Frame(type, stream, p);
        }

        static void writeV1(OutputStream out, int type, int stream, byte[] p) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(8 + p.length).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(p.length).putShort((short) stream).put((byte) type).put((byte) 0).put(p);
            out.write(b.array());
            out.flush();
        }

        static void error(OutputStream out, int code, String text) throws IOException {
            byte[] t = text.getBytes(StandardCharsets.UTF_8);
            write(out, 0x83, 0, ByteBuffer.allocate(2 + t.length).order(ByteOrder.LITTLE_ENDIAN)
                    .putShort((short) code).put(t).array());
        }

        static byte[] saslResp(int step, String msg) {
            byte[] m = msg.getBytes(StandardCharsets.UTF_8);
            return ByteBuffer.allocate(5 + m.length).order(ByteOrder.LITTLE_ENDIAN)
                    .put((byte) step).putInt(m.length).put(m).array();
        }

        static byte[] hmac(byte[] key, String data) throws Exception {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        }

        static byte[] sha256(byte[] b) throws Exception {
            return MessageDigest.getInstance("SHA-256").digest(b);
        }

        @Override
        public void close() throws Exception {
            server.close();
            thread.join(2000);
        }
    }

    private final List<WireStub> stubs = new ArrayList<>();

    private WireStub stub(int caps, int ext, Mode mode) throws IOException {
        WireStub s = new WireStub(caps, ext, mode);
        stubs.add(s);
        return s;
    }

    @AfterEach
    void closeStubs() throws Exception {
        for (WireStub s : stubs) s.close();
    }

    private static ConnectionOptions.Builder opts(WireStub s) {
        return ConnectionOptions.builder().host("127.0.0.1").port(s.port())
                .poolSize(1).maxRetries(0).timeoutMs(5_000);
    }

    /** Open one pooled connection the way every SDK call does, then close it. */
    private static void open(ConnectionOptions o) throws Exception {
        PdbWireClient.Pool pool = new PdbWireClient.Pool(o, new PdbWireClient.Metrics());
        java.sql.Connection c = pool.acquireWithRetry();
        pool.release(c, true);
        pool.closeAll();
    }

    private static PdbException.PdbConnectionException refused(ConnectionOptions o) {
        return assertThrows(PdbException.PdbConnectionException.class, () -> open(o));
    }

    @Test
    void scramLoginWithTheSdkOptionsNeverSendsThePassword() throws Exception {
        WireStub s = stub(AUTH, SCRAM, Mode.HONEST);
        open(opts(s).user("alice").password(SERVER_PASSWORD).build());
        assertTrue(s.authenticated);
        assertEquals("alice", s.saslUser);
        assertEquals(List.of(0x0C, 0x0C), s.types().subList(0, 2));
        assertFalse(s.types().contains(0x09));
        for (Frame f : s.received) {
            assertFalse(new String(f.payload, StandardCharsets.ISO_8859_1).contains(SERVER_PASSWORD));
        }
    }

    @Test
    void wrongPasswordIs28P01AndNotRetried() throws Exception {
        WireStub s = stub(AUTH, SCRAM, Mode.HONEST);
        PdbException.PdbConnectionException e = refused(opts(s).user("alice").password("wrong").maxRetries(3).build());
        assertEquals("28P01", e.getSqlState());
        assertTrue(e.getMessage().contains("password authentication failed for user \"alice\""), e.getMessage());
    }

    @Test
    void forgedServerSignatureFailsTheConnect() throws Exception {
        WireStub s = stub(AUTH, SCRAM, Mode.FORGED_SIGNATURE);
        PdbException.PdbConnectionException e = refused(opts(s).user("alice").password(SERVER_PASSWORD).build());
        assertEquals("28000", e.getSqlState());
        assertTrue(e.getMessage().contains("server signature mismatch"), e.getMessage());
    }

    @Test
    void lowIterationCountIsRefused() throws Exception {
        WireStub s = stub(AUTH, SCRAM, Mode.LOW_ITERATIONS);
        assertEquals("28000", refused(opts(s).user("alice").password(SERVER_PASSWORD).build()).getSqlState());
    }

    @Test
    void foreignServerNonceIsRefused() throws Exception {
        WireStub s = stub(AUTH, SCRAM, Mode.FOREIGN_NONCE);
        assertEquals("28000", refused(opts(s).user("alice").password(SERVER_PASSWORD).build()).getSqlState());
    }

    @Test
    void oldAuthRequiredServerIsRefused28000WithoutCleartext() throws Exception {
        WireStub s = stub(AUTH, 0, Mode.HONEST);
        PdbException.PdbConnectionException e = refused(opts(s).user("alice").password(SERVER_PASSWORD).build());
        assertEquals("28000", e.getSqlState());
        assertTrue(e.getMessage().contains("server predates native SCRAM"), e.getMessage());
        Thread.sleep(100);
        assertFalse(s.types().contains(0x09), s.types().toString());
    }

    @Test
    void oldServerWithTheOptInGetsTheLegacyLogin() throws Exception {
        WireStub s = stub(AUTH, 0, Mode.HONEST);
        open(opts(s).user("alice").password(SERVER_PASSWORD).allowCleartextPassword(true).build());
        assertEquals(0x09, (int) s.types().get(0));
        assertTrue(s.authenticated);
    }

    @Test
    void serverThatNeedsNoLoginGetsTheUserNeverThePassword() throws Exception {
        // A server that checks no credential (--no-auth / trust: AUTH_REQUIRED
        // clear, SCRAM still echoed) gets no SASL exchange and never the
        // password. The driver names the configured user in the legacy
        // credential frame with an EMPTY password so the session runs as that
        // role (org.particledb.AuthHandshake.decide, Login.IDENTITY).
        WireStub s = stub(0, SCRAM, Mode.HONEST);
        open(opts(s).user("alice").password(SERVER_PASSWORD).build());
        assertFalse(s.types().contains(0x0C), s.types().toString());
        assertEquals(0x09, (int) s.types().get(0), "the user name comes first: " + s.types());
        assertArrayEquals(new byte[] {5, 0, 0, 0, 'a', 'l', 'i', 'c', 'e', 0, 0, 0, 0},
                s.received.get(0).payload);
        for (Frame f : s.received) {
            assertFalse(new String(f.payload, StandardCharsets.ISO_8859_1).contains(SERVER_PASSWORD));
        }
    }

    @Test
    void serverThatNeedsNoLoginAndNoUserGetsNoLoginFrame() throws Exception {
        WireStub s = stub(0, SCRAM, Mode.HONEST);
        open(opts(s).build());
        assertFalse(s.types().contains(0x09), s.types().toString());
        assertFalse(s.types().contains(0x0C), s.types().toString());
    }

    @Test
    void authRequiredWithoutUserIs28000() throws Exception {
        WireStub s = stub(AUTH, SCRAM, Mode.HONEST);
        PdbException.PdbConnectionException e = refused(opts(s).build());
        assertEquals("28000", e.getSqlState());
        Thread.sleep(100);
        assertFalse(s.types().contains(0x0C));
        assertFalse(s.types().contains(0x09));
    }
}
