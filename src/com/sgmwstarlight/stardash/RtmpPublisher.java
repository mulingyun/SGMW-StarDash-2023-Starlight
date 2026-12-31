package com.sgmwstarlight.stardash;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Minimal RTMP publisher for the main encoder's H.264 stream (no third-party libraries).
 *
 * <p>Implements the simple (non-HMAC) handshake, AMF0 connect/createStream/publish, chunk stream
 * framing, protocol control messages and the FLV/RTMP AVC video tag layout. Encoded samples are
 * handed in by {@link Recorder#drainLoop} and pushed from a dedicated socket thread, so a slow or
 * unreachable server never blocks the capture or MP4 writer threads. Only AVC is supported: RTMP's
 * classic video tag has no HEVC codec id, so the publisher is started only when H.264 is selected.
 */
final class RtmpPublisher {
    private static final String TAG = "StarDash";
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int OUT_CHUNK = 60000;
    private static final int QUEUE_CAP = 90;
    private static final int CSID_CONTROL = 2, CSID_COMMAND = 3, CSID_VIDEO = 6;

    private final String url;
    private final Object lock = new Object();
    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(QUEUE_CAP);

    private volatile boolean running;
    private volatile boolean ready;
    private volatile byte[] csd;
    private volatile String lastError = "";
    private Thread thread;
    private Socket socket;
    private OutputStream out;
    private int outChunkSize = OUT_CHUNK;
    private int inChunkSize = 128;
    private long windowAck = 0;
    private long bytesRead = 0, lastAckSent = 0;

    // Server replies, guarded by lock.
    private boolean connectResult;
    private int streamId = 1;
    private boolean publishStarted;
    private String serverError = "";

    private static final class Frame {
        byte[] data;
        long ptsUs;
        boolean key;
    }

    private static final class ChunkState {
        int type = -1, len, msid;
        long ts, delta;
        boolean extTs, complete;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
    }

    RtmpPublisher(String url) {
        this.url = url;
    }

    String lastError() {
        return lastError;
    }

    boolean isReady() {
        return ready;
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::run, "RtmpPublish");
        thread.start();
    }

    void stop() {
        running = false;
        closeSocket();
        Thread t = thread;
        if (t != null) t.interrupt();
        ready = false;
    }

    /** Non-blocking hand-off; the encoder thread must never wait on the network. */
    void offer(byte[] data, long ptsUs, boolean key, byte[] config) {
        if (!running) return;
        if (config != null && csd == null) csd = config;
        Frame f = new Frame();
        f.data = data;
        f.ptsUs = ptsUs;
        f.key = key;
        if (!queue.offer(f)) {
            // Realtime beats completeness: drop the oldest frames and wait for the next keyframe.
            int dropped = 0;
            while (queue.poll() != null) dropped++;
            queue.offer(f);
            Log.w(TAG, "rtmp queue full, dropped " + dropped + " frames");
        }
    }

    private void closeSocket() {
        Socket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void run() {
        while (running) {
            try {
                session();
            } catch (Throwable t) {
                if (running) {
                    lastError = "推流断开：" + t;
                    Log.w(TAG, "rtmp session failed: " + t);
                }
            } finally {
                ready = false;
                closeSocket();
                queue.clear();
            }
            if (!running) break;
            long until = System.currentTimeMillis() + 5000;
            while (running && System.currentTimeMillis() < until) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    // ------------------------------------------------------------ URL and handshake

    private static final class Target {
        String host, app, stream, tcUrl;
        int port = 1935;
    }

    private static Target parse(String url) {
        // rtmp://host[:port]/app[/app2]/stream[?query]
        String s = url == null ? "" : url.trim();
        if (!s.toLowerCase(Locale.US).startsWith("rtmp://")) throw new IllegalArgumentException("地址需以 rtmp:// 开头");
        s = s.substring(7);
        int slash = s.indexOf('/');
        if (slash <= 0) throw new IllegalArgumentException("缺少应用名和流名");
        String authority = s.substring(0, slash);
        String path = s.substring(slash + 1);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String[] parts = path.split("/");
        List<String> seg = new ArrayList<>();
        for (String p : parts) if (!p.isEmpty()) seg.add(p);
        if (seg.size() < 2) throw new IllegalArgumentException("地址需包含应用名/流名，如 rtmp://host/live/cam");
        Target t = new Target();
        int colon = authority.indexOf(':');
        t.host = colon < 0 ? authority : authority.substring(0, colon);
        if (colon >= 0) {
            try {
                t.port = Integer.parseInt(authority.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("端口无效");
            }
        }
        t.stream = seg.get(seg.size() - 1);
        StringBuilder app = new StringBuilder();
        for (int i = 0; i < seg.size() - 1; i++) {
            if (i > 0) app.append('/');
            app.append(seg.get(i));
        }
        t.app = app.toString();
        t.tcUrl = "rtmp://" + t.host + (t.port == 1935 ? "" : ":" + t.port) + "/" + t.app;
        return t;
    }

    private void session() throws Exception {
        Target t = parse(url);
        synchronized (lock) {
            connectResult = false;
            publishStarted = false;
            serverError = "";
        }
        Socket s = new Socket();
        s.connect(new InetSocketAddress(t.host, t.port), CONNECT_TIMEOUT_MS);
        // No read timeout: a quiet RTMP server sends nothing for minutes at a time. closeSocket()
        // in stop() / a failed session is what unblocks the reader thread.
        s.setSoTimeout(0);
        s.setTcpNoDelay(true);
        socket = s;
        out = s.getOutputStream();
        DataInputStream in = new DataInputStream(s.getInputStream());
        handshake(out, in);
        send(CSID_CONTROL, 0, 1, 0, be32(OUT_CHUNK)); // Set Chunk Size
        outChunkSize = OUT_CHUNK;

        Thread reader = new Thread(() -> {
            try {
                readLoop(in);
            } catch (Throwable e) {
                if (running) Log.w(TAG, "rtmp reader ended: " + e);
                closeSocket();
            }
        }, "RtmpRead");
        reader.setDaemon(true);
        reader.start();

        sendCommand(CSID_COMMAND, 0, "connect", 1, connectObject(t), null);
        if (!await(10, () -> connectResult || !serverError.isEmpty())) throw new IOException("connect 超时");
        if (!serverError.isEmpty()) throw new IOException(serverError);

        sendCommand(CSID_COMMAND, 0, "createStream", 2, null, null);
        if (!await(10, () -> streamId > 0 || !serverError.isEmpty())) throw new IOException("createStream 超时");
        if (!serverError.isEmpty()) throw new IOException(serverError);

        sendCommand(CSID_COMMAND, streamId, "publish", 0, null, new Object[]{t.stream, "live"});
        if (!await(10, () -> publishStarted || !serverError.isEmpty())) throw new IOException("publish 超时");
        if (!serverError.isEmpty()) throw new IOException(serverError);
        ready = true;
        lastError = "";
        Log.i(TAG, "rtmp publishing " + t.tcUrl + "/" + t.stream + " streamId=" + streamId);

        sendMetadata();

        // Wait for the first csd (encoder output format) before sending any video tag.
        long csdDeadline = System.currentTimeMillis() + 15000;
        while (running && csd == null && System.currentTimeMillis() < csdDeadline) Thread.sleep(50);
        if (csd == null) throw new IOException("未收到编码器 SPS/PPS");
        send(CSID_VIDEO, 0, 9, streamId, avcSequenceHeader(csd));
        Log.i(TAG, "rtmp AVC sequence header " + avcSequenceHeader(csd).length + " bytes");

        boolean needKey = true;
        long basePts = -1, lastTs = 0;
        int sent = 0;
        while (running && socket == s) {
            Frame f = queue.poll(500, TimeUnit.MILLISECONDS);
            if (f == null) continue;
            if (needKey) {
                if (!f.key) continue;
                needKey = false;
                basePts = f.ptsUs;
            }
            long ts = (f.ptsUs - basePts) / 1000;
            if (ts < 0) ts = 0;
            if (ts < lastTs) ts = lastTs;
            if (ts > 0xFFFFFFL) ts = 0xFFFFFFL; // avoid extended timestamps; ~4.6 h is enough
            lastTs = ts;
            byte[] tag = avcNaluTag(f.data, f.key);
            if (tag == null) continue;
            send(CSID_VIDEO, ts, 9, streamId, tag);
            if (++sent % 250 == 0) Log.i(TAG, "rtmp sent " + sent + " video tags, last " + tag.length + " B");
        }
    }

    private boolean await(int seconds, java.util.function.BooleanSupplier done) {
        long until = System.currentTimeMillis() + seconds * 1000L;
        synchronized (lock) {
            while (running) {
                if (done.getAsBoolean()) return true;
                long left = until - System.currentTimeMillis();
                if (left <= 0) return false;
                try {
                    lock.wait(Math.min(250, left));
                } catch (InterruptedException e) {
                    return false;
                }
            }
        }
        return false;
    }

    private static Object connectObject(Target t) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("app", t.app);
        o.put("tcUrl", t.tcUrl);
        o.put("flashVer", "FMLE/3.0 (compatible; StarDash)");
        o.put("type", "nonprivate");
        o.put("fpad", Boolean.FALSE);
        o.put("capabilities", 15.0);
        o.put("audioCodecs", 0.0);
        o.put("videoCodecs", 0.0);
        o.put("videoFunction", 0.0);
        return o;
    }

    private static void handshake(OutputStream out, DataInputStream in) throws IOException {
        byte[] c1 = new byte[1536];
        putIntBE(c1, 0, (int) (System.currentTimeMillis() / 1000));
        for (int i = 8; i < c1.length; i++) c1[i] = (byte) (i * 31 + 7);
        out.write(0x03);
        out.write(c1);
        out.flush();
        if (in.readUnsignedByte() != 0x03) throw new IOException("bad S0");
        byte[] s1 = new byte[1536];
        in.readFully(s1);
        byte[] c2 = new byte[1536];
        System.arraycopy(s1, 0, c2, 0, 8);
        putIntBE(c2, 4, (int) (System.currentTimeMillis() / 1000));
        System.arraycopy(s1, 8, c2, 8, 1528);
        out.write(c2);
        out.flush();
        byte[] s2 = new byte[1536];
        in.readFully(s2);
    }

    // ------------------------------------------------------------ outgoing messages

    /** AMF0 command message on the given chunk stream. */
    private void sendCommand(int csid, int msid, String name, double txn, Object props, Object[] extra)
            throws IOException {
        Amf a = new Amf();
        a.string(name);
        a.number(txn);
        a.value(props);
        if (extra != null) for (Object o : extra) a.value(o);
        send(csid, 0, 20, msid, a.toByteArray());
    }

    private void sendMetadata() throws IOException {
        Amf a = new Amf();
        a.string("@setDataFrame");
        a.string("onMetaData");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("duration", 0.0);
        m.put("width", (double) Recorder.OUT_W);
        m.put("height", (double) Recorder.liveHeight);
        m.put("videodatarate", 8000.0);
        m.put("framerate", 25.0);
        m.put("videocodecid", 7.0);
        m.put("encoder", "StarDash MediaCodec");
        a.ecma(m);
        send(CSID_COMMAND, 0, 18, streamId, a.toByteArray());
    }

    /** Writes one complete RTMP message, split into chunks of {@link #outChunkSize}. */
    private void send(int csid, long ts, int type, int msid, byte[] payload) throws IOException {
        OutputStream o = out;
        if (o == null) throw new IOException("socket closed");
        synchronized (o) {
            int ext = ts > 0xFFFFFFL ? 1 : 0;
            o.write((csid & 0x3f)); // fmt 0
            write3(o, ext != 0 ? 0xFFFFFF : (int) ts);
            write3(o, payload.length);
            o.write(type);
            writeIntLE(o, msid);
            if (ext != 0) writeIntBE(o, (int) ts);
            int p = 0;
            while (p < payload.length) {
                if (p > 0) {
                    o.write(0xC0 | (csid & 0x3f)); // fmt 3 continuation
                    if (ext != 0) writeIntBE(o, (int) ts);
                }
                int n = Math.min(outChunkSize, payload.length - p);
                o.write(payload, p, n);
                p += n;
            }
            o.flush();
        }
    }

    // ------------------------------------------------------------ incoming chunk stream

    private void readLoop(DataInputStream in) throws IOException {
        Map<Integer, ChunkState> states = new HashMap<>();
        while (running && socket != null) {
            int bh = readByte(in);
            bytesRead++;
            int fmt = bh >>> 6;
            int csid = bh & 0x3f;
            if (csid == 0) csid = 64 + readByte(in);
            else if (csid == 1) csid = 64 + readByte(in) + (readByte(in) << 8);
            ChunkState st = states.get(csid);
            if (st == null) {
                if (fmt != 0) throw new IOException("fmt " + fmt + " without header");
                st = new ChunkState();
                states.put(csid, st);
            }
            int tsField = -1;
            if (fmt == 0) {
                tsField = read3(in);
                st.len = read3(in);
                st.type = readByte(in);
                st.msid = readIntLE(in);
                st.extTs = tsField == 0xFFFFFF;
                st.ts = st.extTs ? (readIntBE(in) & 0xFFFFFFFFL) : tsField;
                st.delta = 0;
                st.complete = false;
                st.buf.reset();
            } else {
                if (st.type < 0) throw new IOException("fmt " + fmt + " without initial header");
                if (fmt == 1) {
                    tsField = read3(in);
                    st.len = read3(in);
                    st.type = readByte(in);
                    st.extTs = tsField == 0xFFFFFF;
                    st.delta = st.extTs ? (readIntBE(in) & 0xFFFFFFFFL) : tsField;
                } else if (fmt == 2) {
                    tsField = read3(in);
                    st.extTs = tsField == 0xFFFFFF;
                    st.delta = st.extTs ? (readIntBE(in) & 0xFFFFFFFFL) : tsField;
                } else if (st.extTs) {
                    readIntBE(in); // extended timestamp on a fmt3 chunk
                }
                if (st.complete) {
                    st.ts += st.delta;
                    st.complete = false;
                    st.buf.reset();
                }
            }
            int want = Math.min(inChunkSize, st.len - st.buf.size());
            if (want > 0) {
                byte[] b = new byte[want];
                in.readFully(b);
                bytesRead += want;
                st.buf.write(b, 0, want);
            }
            if (st.buf.size() >= st.len) {
                st.complete = true;
                handleMessage(st.type, st.buf.toByteArray(), st.ts);
            }
            if (windowAck > 0 && bytesRead - lastAckSent >= windowAck) {
                lastAckSent = bytesRead;
                send(CSID_CONTROL, 0, 3, 0, be32((int) Math.min(bytesRead, 0x7fffffffL)));
            }
        }
    }

    private void handleMessage(int type, byte[] body, long ts) throws IOException {
        switch (type) {
            case 1: // Set Chunk Size
                if (body.length >= 4) inChunkSize = (int) (u32(body, 0) & 0x7fffffffL);
                return;
            case 5: // Window Acknowledgement Size
                if (body.length >= 4) windowAck = u32(body, 0) & 0xFFFFFFFFL;
                return;
            case 6: // Set Peer Bandwidth
            case 3: // Acknowledgement
                return;
            case 4: // User Control
                if (body.length >= 6 && u16(body, 0) == 6) { // PingRequest -> PingResponse
                    byte[] r = new byte[6];
                    r[1] = 7;
                    System.arraycopy(body, 2, r, 2, 4);
                    send(CSID_CONTROL, 0, 4, 0, r);
                }
                return;
            case 20:
            case 17: // AMF0 / AMF3 command
                handleCommand(body);
                return;
            default:
                return;
        }
    }

    private void handleCommand(byte[] body) {
        AmfReader r = new AmfReader(body);
        Object name = r.value();
        Object txn = r.value();
        Object props = r.value();
        Object info = r.value();
        if (name instanceof String && txn instanceof Number) {
            double id = ((Number) txn).doubleValue();
            if ("_result".equals(name)) {
                if (id == 1) {
                    synchronized (lock) {
                        connectResult = true;
                        lock.notifyAll();
                    }
                } else if (id == 2 && info instanceof Number) {
                    synchronized (lock) {
                        streamId = (int) ((Number) info).intValue();
                        lock.notifyAll();
                    }
                }
                return;
            }
            if ("_error".equals(name)) {
                String desc = description(props) + " " + description(info);
                synchronized (lock) {
                    serverError = desc.trim().isEmpty() ? "服务器拒绝 connect" : desc.trim();
                    lock.notifyAll();
                }
                return;
            }
        }
        if ("onStatus".equals(name)) {
            String code = codeOf(props) + " " + codeOf(info);
            if (code.contains("NetStream.Publish.Start")) {
                synchronized (lock) {
                    publishStarted = true;
                    lock.notifyAll();
                }
            } else if (code.contains("NetStream.Publish.BadName") || code.contains("NetStream.Publish.Denied")
                    || code.contains("NetConnection.Connect.")) {
                synchronized (lock) {
                    serverError = code.trim();
                    lock.notifyAll();
                }
            }
        }
    }

    private static String description(Object o) {
        if (!(o instanceof Map)) return "";
        Object d = ((Map<?, ?>) o).get("description");
        return d instanceof String ? (String) d : "";
    }

    private static String codeOf(Object o) {
        if (!(o instanceof Map)) return "";
        Object c = ((Map<?, ?>) o).get("code");
        return c instanceof String ? (String) c : "";
    }

    // ------------------------------------------------------------ AVC packaging

    /** FLV AVC sequence header: AVCDecoderConfigurationRecord built from MediaCodec's Annex-B csd. */
    static byte[] avcSequenceHeader(byte[] csd) {
        List<byte[]> nals = nals(csd);
        byte[] sps = null, pps = null;
        for (byte[] n : nals) {
            int type = n.length > 0 ? n[0] & 0x1f : 0;
            if (type == 7) sps = n;
            else if (type == 8) pps = n;
        }
        if (sps == null || pps == null) throw new IllegalStateException("csd 缺少 SPS/PPS");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x17); // keyframe + AVC
        o.write(0x00); // AVC sequence header
        o.write(0); o.write(0); o.write(0); // composition time
        o.write(0x01);
        o.write(sps.length >= 1 ? sps[1] : 0);
        o.write(sps.length >= 2 ? sps[2] : 0);
        o.write(sps.length >= 3 ? sps[3] : 0);
        o.write(0xFF); // lengthSizeMinusOne = 3
        o.write(0xE1); // one SPS
        o.write(sps.length >>> 8); o.write(sps.length);
        o.write(sps, 0, sps.length);
        o.write(0x01); // one PPS
        o.write(pps.length >>> 8); o.write(pps.length);
        o.write(pps, 0, pps.length);
        return o.toByteArray();
    }

    /** Annex-B (MediaCodec) -> one RTMP AVC NALU tag with 4-byte length prefixes. */
    static byte[] avcNaluTag(byte[] annexb, boolean key) {
        List<byte[]> ns = nals(annexb);
        int size = 0, count = 0;
        for (byte[] n : ns) {
            int type = n.length > 0 ? n[0] & 0x1f : 0;
            if (type == 7 || type == 8 || type == 9) continue; // SPS/PPS/AUD belong to the seq header
            size += 4 + n.length;
            count++;
        }
        if (count == 0) return null;
        byte[] tag = new byte[5 + size];
        tag[0] = (byte) (key ? 0x17 : 0x27);
        tag[1] = 0x01; // AVC NALU
        tag[2] = tag[3] = tag[4] = 0; // composition time offset
        int p = 5;
        for (byte[] n : ns) {
            int type = n.length > 0 ? n[0] & 0x1f : 0;
            if (type == 7 || type == 8 || type == 9) continue;
            putIntBE(tag, p, n.length);
            p += 4;
            System.arraycopy(n, 0, tag, p, n.length);
            p += n.length;
        }
        return tag;
    }

    /** Splits a start-code-delimited Annex-B buffer into NAL units (without start codes). */
    private static List<byte[]> nals(byte[] b) {
        List<byte[]> out = new ArrayList<>();
        List<int[]> ranges = new ArrayList<>();
        int start = -1;
        for (int i = 0; i + 2 < b.length; i++) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) {
                if (start >= 0) ranges.add(new int[]{start, i - (i > start + 2 && b[i - 1] == 0 ? 1 : 0)});
                start = i + 3;
                i += 2;
            }
        }
        if (start >= 0 && start < b.length) ranges.add(new int[]{start, b.length});
        for (int[] r : ranges) {
            int end = r[1];
            while (end > r[0] && b[end - 1] == 0) end--; // trailing zero bytes
            if (end > r[0]) {
                byte[] n = new byte[end - r[0]];
                System.arraycopy(b, r[0], n, 0, n.length);
                out.add(n);
            }
        }
        return out;
    }

    // ------------------------------------------------------------ AMF0

    private static final class Amf {
        private final ByteArrayOutputStream b = new ByteArrayOutputStream();

        void string(String s) {
            byte[] v = s.getBytes(StandardCharsets.UTF_8);
            if (v.length > 0xffff) {
                b.write(0x0c);
                writeIntBE(b, v.length);
            } else {
                b.write(0x02);
                b.write(v.length >>> 8);
                b.write(v.length);
            }
            b.write(v, 0, v.length);
        }

        void number(double d) {
            b.write(0x00);
            long bits = Double.doubleToLongBits(d);
            for (int i = 7; i >= 0; i--) b.write((int) (bits >>> (i * 8)) & 0xff);
        }

        void value(Object o) {
            if (o == null) b.write(0x05);
            else if (o instanceof String) string((String) o);
            else if (o instanceof Number) number(((Number) o).doubleValue());
            else if (o instanceof Boolean) {
                b.write(0x01);
                b.write(((Boolean) o) ? 1 : 0);
            } else if (o instanceof Map) {
                b.write(0x03);
                for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                    property(String.valueOf(e.getKey()));
                    value(e.getValue());
                }
                b.write(0); b.write(0); b.write(9);
            } else b.write(0x05);
        }

        void ecma(Map<String, Object> m) {
            b.write(0x08);
            writeIntBE(b, m.size());
            for (Map.Entry<String, Object> e : m.entrySet()) {
                property(e.getKey());
                value(e.getValue());
            }
            b.write(0); b.write(0); b.write(9);
        }

        private void property(String key) {
            byte[] v = key.getBytes(StandardCharsets.UTF_8);
            b.write(v.length >>> 8);
            b.write(v.length);
            b.write(v, 0, v.length);
        }

        byte[] toByteArray() {
            return b.toByteArray();
        }
    }

    private static final class AmfReader {
        private final byte[] b;
        private int p;

        AmfReader(byte[] b) {
            this.b = b;
        }

        Object value() {
            if (p >= b.length) return null;
            int t = b[p++] & 0xff;
            switch (t) {
                case 0x00: {
                    if (p + 8 > b.length) return null;
                    long bits = 0;
                    for (int i = 0; i < 8; i++) bits = (bits << 8) | (b[p++] & 0xffL);
                    return Double.longBitsToDouble(bits);
                }
                case 0x01:
                    return p < b.length && b[p++] != 0;
                case 0x02:
                case 0x0c: {
                    int n;
                    if (t == 0x02) {
                        if (p + 2 > b.length) return null;
                        n = u16(b, p);
                        p += 2;
                    } else {
                        if (p + 4 > b.length) return null;
                        n = (int) u32(b, p);
                        p += 4;
                    }
                    if (n < 0 || p + n > b.length) return null;
                    String s = new String(b, p, n, StandardCharsets.UTF_8);
                    p += n;
                    return s;
                }
                case 0x03:
                    return object(false);
                case 0x08: {
                    p += 4; // array count (advisory)
                    return object(true);
                }
                case 0x05:
                case 0x06:
                    return null;
                case 0x0b:
                    p += 10;
                    return null;
                case 0x0a: {
                    if (p + 4 > b.length) return null;
                    int n = (int) u32(b, p);
                    p += 4;
                    List<Object> a = new ArrayList<>();
                    for (int i = 0; i < n && i < 10000; i++) a.add(value());
                    return a;
                }
                default:
                    return null;
            }
        }

        private Object object(boolean ecma) {
            Map<String, Object> m = new LinkedHashMap<>();
            while (p + 3 <= b.length) {
                if (b[p] == 0 && b[p + 1] == 0 && b[p + 2] == 9) {
                    p += 3;
                    break;
                }
                if (p + 2 > b.length) break;
                int n = u16(b, p);
                p += 2;
                if (n == 0 && b[p] == 9) { p++; break; }
                if (p + n > b.length) break;
                String k = new String(b, p, n, StandardCharsets.UTF_8);
                p += n;
                m.put(k, value());
            }
            return m;
        }
    }

    // ------------------------------------------------------------ byte helpers

    private static long u32(byte[] b, int p) {
        return ((long) (b[p] & 0xff) << 24) | ((b[p + 1] & 0xffL) << 16) | ((b[p + 2] & 0xffL) << 8) | (b[p + 3] & 0xffL);
    }

    private static int u16(byte[] b, int p) {
        return ((b[p] & 0xff) << 8) | (b[p + 1] & 0xff);
    }

    private static void putIntBE(byte[] b, int p, int v) {
        b[p] = (byte) (v >>> 24);
        b[p + 1] = (byte) (v >>> 16);
        b[p + 2] = (byte) (v >>> 8);
        b[p + 3] = (byte) v;
    }

    private static void writeIntBE(ByteArrayOutputStream o, int v) {
        o.write(v >>> 24); o.write(v >>> 16); o.write(v >>> 8); o.write(v);
    }

    private static void writeIntBE(OutputStream o, int v) throws IOException {
        o.write(v >>> 24); o.write(v >>> 16); o.write(v >>> 8); o.write(v);
    }

    private static void writeIntLE(OutputStream o, int v) throws IOException {
        o.write(v); o.write(v >>> 8); o.write(v >>> 16); o.write(v >>> 24);
    }

    private static int readIntLE(DataInputStream in) throws IOException {
        return (in.readUnsignedByte()) | (readByte(in) << 8) | (readByte(in) << 16) | (readByte(in) << 24);
    }

    private static int readIntBE(DataInputStream in) throws IOException {
        return (readByte(in) << 24) | (readByte(in) << 16) | (readByte(in) << 8) | readByte(in);
    }

    private static int read3(DataInputStream in) throws IOException {
        return (readByte(in) << 16) | (readByte(in) << 8) | readByte(in);
    }

    private static void write3(OutputStream o, int v) throws IOException {
        o.write(v >>> 16); o.write(v >>> 8); o.write(v);
    }

    private static byte[] be32(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static int readByte(DataInputStream in) throws IOException {
        return in.readUnsignedByte();
    }
}
