package com.sgmwstarlight.stardash;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only subscriber to StarDash's own AVM frame channel
 * ({@code /data/local/tmp/stardash_capture.sock}, installed by {@link CaptureSupervisor},
 * MT8666 / Android 9).
 *
 * <p>Channel protocol (see stardash_capture.js):
 * <ol>
 *   <li>Server accepts and sends a 24-byte little-endian header:
 *       u32 magic {@code 0x5A430000 | fdCount}, u32 wireW, u32 wireH, u32 fmt,
 *       u32 frameSizeLo, u32 frameSizeHi.</li>
 *   <li>Server sends {@code fdCount} memfds, one per SCM_RIGHTS message; each message
 *       also carries a single {@code 0x58} data byte, so the fd is attached to a 1-byte read.</li>
 *   <li>Client replies {@code 0x01} ACK. We deliberately do <b>not</b> send {@code 0xE1}:
 *       v2 event bytes ({@code 0xF1..0xF4}) would interleave with the 1-byte slot indices.</li>
 *   <li>Each frame the server sends one byte with the memfd slot index.</li>
 *   <li>Client sends {@code 0xA0 | idx} after it is done with a slot.</li>
 * </ol>
 * Slot layout is {@code Y[0..planeLenY) | U | V} with fmt 35 (AImageFormat.YUV_420_888),
 * 5120x960, 7,372,800 bytes. The four camera views are laid out horizontally, each 1280x960.
 *
 * <p>The rest of StarDash (native/dash.c, MirrorController, CamLabels) expects the 2025-model
 * 2560x1920 UYVY mosaic: a 2x2 grid of the same four 1280x960 views. {@link #next()} therefore
 * runs {@link Native#repack} to convert each bridge frame into that layout, so all pixel kernels
 * and floating-view maps stay untouched.
 */
final class AvmSource {
    static final String SOCKET = "/data/local/tmp/stardash_capture.sock";
    static final int WIDTH = 2560, HEIGHT = 1920, SIZE = WIDTH * HEIGHT * 2;
    /** Wire format of one bridge slot: 5120x960 YUV_420_888, tightly packed Y then U then V. */
    static final int BRIDGE_W = 5120, BRIDGE_H = 960;
    static final int FMT_YUV_420_888 = 35;
    static final int BRIDGE_SIZE = BRIDGE_W * BRIDGE_H * 3 / 2;

    private static final String TAG = "StarDash";
    private static final int MAGIC = 0x53440000;
    private static final int MAX_SLOTS = 16;
    private static final int ACK = 0x01;
    private static final int RELEASE = 0xA0;

    private LocalSocket socket;
    private InputStream in;
    private OutputStream out;
    private final List<FileInputStream> owners = new ArrayList<>();
    private ByteBuffer[] maps;
    private ByteBuffer repacked;
    private int slotCount;
    private int lastIndex = -1;

    /** {@code clientId} is kept for call compatibility; the bridge assigns its own connection. */
    AvmSource(int clientId) {
    }

    boolean isOpen() {
        return socket != null;
    }

    void open() throws IOException {
        close();
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
            s.setSoTimeout(4000);
            InputStream input = s.getInputStream();
            OutputStream output = s.getOutputStream();

            ByteBuffer h = ByteBuffer.wrap(exact(input, 24)).order(ByteOrder.LITTLE_ENDIAN);
            int magic = h.getInt(), w = h.getInt(), ht = h.getInt(), fmt = h.getInt();
            long size = (h.getInt() & 0xFFFFFFFFL) | ((long) h.getInt() << 32);
            int fds = magic & 0xFFFF;
            if ((magic & 0xFFFF0000) != MAGIC || fds < 1 || fds > MAX_SLOTS
                    || w != BRIDGE_W || ht != BRIDGE_H || fmt != FMT_YUV_420_888 || size != BRIDGE_SIZE) {
                throw new IOException("bad bridge header: magic=0x" + Integer.toHexString(magic)
                        + " " + w + "x" + ht + " fmt=" + fmt + " size=" + size + " fds=" + fds);
            }

            ByteBuffer[] m = new ByteBuffer[fds];
            for (int i = 0; i < fds; i++) {
                exact(input, 1); // the 0x58 byte that carries this fd
                FileDescriptor[] got = s.getAncillaryFileDescriptors();
                if (got == null || got.length != 1) throw new IOException("missing ancillary fd " + i);
                FileInputStream owner = new FileInputStream(got[0]);
                owners.add(owner);
                m[i] = owner.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, BRIDGE_SIZE);
            }

            output.write(ACK);
            output.flush();
            socket = s;
            in = input;
            out = output;
            maps = m;
            slotCount = fds;
            lastIndex = -1;
            Log.i(TAG, "capture connected " + w + "x" + ht + " fmt=" + fmt + " slots=" + fds);
        } catch (IOException e) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
            closeOwners();
            throw e;
        }
    }

    /** Blocks until the next frame, skips older pending indices, and returns it in mosaic layout. */
    ByteBuffer next() throws IOException {
        if (lastIndex >= 0) release(lastIndex); // previous frame has been consumed
        int index = readIndex();
        while (in.available() >= 1) {
            int newer = readIndex();
            if (newer < 0) break;
            release(index);
            index = newer;
        }
        lastIndex = index;
        if (repacked == null) repacked = ByteBuffer.allocateDirect(SIZE);
        Native.repack(maps[index], repacked);
        return repacked.duplicate();
    }

    private int readIndex() throws IOException {
        int v = in.read();
        if (v < 0) throw new EOFException();
        if (v >= slotCount) throw new IOException("bad slot index " + v);
        return v;
    }

    /** No-op: stardash_capture.js ignores release bytes, and LocalSocketOutputStream.flush()
     *  sleeps waiting for the peer's drain on Android 9, which stalls the capture loop. */
    private void release(int idx) {
    }

    void close() {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        socket = null;
        in = null;
        out = null;
        maps = null;
        repacked = null;
        slotCount = 0;
        lastIndex = -1;
        closeOwners();
    }

    private void closeOwners() {
        for (FileInputStream o : owners) {
            try {
                o.close();
            } catch (IOException ignored) {
            }
        }
        owners.clear();
    }

    private static byte[] exact(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int p = 0;
        while (p < n) {
            int r = in.read(b, p, n - p);
            if (r < 0) throw new EOFException();
            p += r;
        }
        return b;
    }
}
