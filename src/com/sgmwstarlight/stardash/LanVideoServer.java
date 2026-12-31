package com.sgmwstarlight.stardash;

import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Small read-only HTTP server for LAN playback of recorded clips.
 *
 * <p>Exposes a list page and the clip files themselves with HTTP Range support. Range is essential
 * here: {@link Mp4Writer} writes the {@code moov} box at the end of the file, so a browser must be
 * able to seek to the tail before it can start playing. Responses always declare
 * {@code video/mp4}, which is why the ".mp4.1" files (invisible to the head unit's MediaStore)
 * are still playable through this server.
 *
 * <p>The server only reads files below {@link Storage#ROOT} (or the mounted USB root), never writes,
 * and never touches the recording pipeline. There is no authentication: it is meant for a trusted
 * car/phone LAN only.
 */
final class LanVideoServer {
    private static final String TAG = "StarDash";
    private static final int BUF = 64 * 1024;
    private static final String VIDEO = "video/mp4";

    private final int port;
    private volatile boolean running;
    private ServerSocket server;
    private Thread acceptThread;
    private ExecutorService pool;

    LanVideoServer(int port) {
        this.port = port;
    }

    boolean isRunning() {
        return running;
    }

    synchronized void start() {
        if (running) return;
        try {
            ServerSocket s = new ServerSocket(port);
            s.setReuseAddress(true);
            server = s;
            pool = Executors.newFixedThreadPool(4);
            running = true;
            acceptThread = new Thread(this::acceptLoop, "LanHttp");
            acceptThread.start();
            Log.i(TAG, "lan server on port " + port + " at " + localIps());
        } catch (IOException e) {
            Log.w(TAG, "lan server start failed on " + port + ": " + e);
            closeServer();
        }
    }

    synchronized void stop() {
        running = false;
        closeServer();
        Thread t = acceptThread;
        acceptThread = null;
        if (t != null) t.interrupt();
        Log.i(TAG, "lan server stopped");
    }

    private void closeServer() {
        ServerSocket s = server;
        server = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        ExecutorService p = pool;
        pool = null;
        if (p != null) p.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket s = server;
            if (s == null) break;
            Socket c;
            try {
                c = s.accept();
            } catch (IOException e) {
                if (running) Log.w(TAG, "lan accept: " + e);
                break;
            }
            ExecutorService p = pool;
            if (p == null || p.isShutdown()) {
                try {
                    c.close();
                } catch (IOException ignored) {
                }
                break;
            }
            try {
                p.execute(() -> serve(c));
            } catch (RuntimeException e) {
                try {
                    c.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ request handling

    private void serve(Socket socket) {
        try (Socket c = socket) {
            c.setSoTimeout(20000);
            BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.ISO_8859_1));
            String line = in.readLine();
            if (line == null) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.US);
            String rawPath = parts[1];
            String range = null;
            String header;
            while ((header = in.readLine()) != null && !header.isEmpty()) {
                int colon = header.indexOf(':');
                if (colon > 0 && header.substring(0, colon).trim().equalsIgnoreCase("Range")) {
                    range = header.substring(colon + 1).trim();
                }
            }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                status(c, 405, "text/plain; charset=utf-8", -1, null);
                return;
            }
            boolean head = "HEAD".equals(method);
            String path;
            try {
                int q = rawPath.indexOf('?');
                path = URLDecoder.decode(q < 0 ? rawPath : rawPath.substring(0, q), "UTF-8");
            } catch (Exception e) {
                status(c, 400, "text/plain; charset=utf-8", -1, null);
                return;
            }
            if ("/".equals(path) || path.isEmpty()) {
                sendHtml(c, head, listPage());
            } else if (path.startsWith("/clip/")) {
                sendClip(c, head, path.substring("/clip/".length()), range);
            } else if (path.startsWith("/play/")) {
                sendHtml(c, head, playPage(path.substring("/play/".length())));
            } else {
                status(c, 404, "text/plain; charset=utf-8", -1, null);
            }
        } catch (IOException e) {
            Log.w(TAG, "lan connection: " + e);
        } catch (Throwable t) {
            Log.w(TAG, "lan serve failed: " + t);
        }
    }

    /** Only clips below the local root or the mounted stick may be served. */
    private static File resolve(String rel) {
        File f = new File(rel);
        try {
            String canonical = f.getCanonicalPath();
            if (allowed(new File(Storage.ROOT.getCanonicalPath()), canonical)) return new File(canonical);
            File usb = Storage.usbRoot;
            if (usb != null && allowed(new File(usb.getCanonicalPath()), canonical)) return new File(canonical);
        } catch (IOException ignored) {
        }
        return null;
    }

    private static boolean allowed(File root, String canonical) {
        String base = root.getPath();
        return canonical.startsWith(base + File.separator) && Storage.isClip(canonical);
    }

    private void sendClip(Socket c, boolean head, String rel, String range) throws IOException {
        File f = resolve(rel);
        if (f == null || !f.isFile()) {
            status(c, 404, "text/plain; charset=utf-8", -1, null);
            return;
        }
        long total = f.length();
        long start = 0, end = total - 1;
        boolean partial = range != null && range.startsWith("bytes=");
        if (partial) {
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash < 0) {
                status(c, 416, VIDEO, -1, "bytes */" + total);
                return;
            }
            String a = spec.substring(0, dash).trim(), b = spec.substring(dash + 1).trim();
            try {
                if (a.isEmpty()) {
                    long suffix = Long.parseLong(b);
                    if (suffix <= 0) throw new NumberFormatException();
                    start = Math.max(0, total - suffix);
                } else {
                    start = Long.parseLong(a);
                    if (!b.isEmpty()) end = Math.min(total - 1, Long.parseLong(b));
                }
            } catch (NumberFormatException e) {
                status(c, 416, VIDEO, -1, "bytes */" + total);
                return;
            }
            if (start > end || start >= total || end >= total) {
                status(c, 416, VIDEO, -1, "bytes */" + total);
                return;
            }
        }
        long len = end - start + 1;
        String contentRange = partial ? "bytes " + start + "-" + end + "/" + total : null;
        status(c, partial ? 206 : 200, VIDEO, len, contentRange);
        if (head) return;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            OutputStream out = c.getOutputStream();
            byte[] buf = new byte[BUF];
            long left = len;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
            out.flush();
        }
    }

    private static void status(Socket c, int code, String type, long len, String contentRange) throws IOException {
        String reason = code == 200 ? "OK" : code == 206 ? "Partial Content" : code == 400 ? "Bad Request"
                : code == 404 ? "Not Found" : code == 405 ? "Method Not Allowed" : code == 416 ? "Range Not Satisfiable" : "Error";
        StringBuilder h = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                .append("Content-Type: ").append(type).append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Connection: close\r\n")
                .append("Cache-Control: no-store\r\n");
        if (contentRange != null) h.append("Content-Range: ").append(contentRange).append("\r\n");
        if (len >= 0) h.append("Content-Length: ").append(len).append("\r\n");
        else h.append("Content-Length: 0\r\n");
        h.append("\r\n");
        c.getOutputStream().write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        c.getOutputStream().flush();
    }

    private static void sendHtml(Socket c, boolean head, String html) throws IOException {
        byte[] b = html.getBytes(StandardCharsets.UTF_8);
        status(c, 200, "text/html; charset=utf-8", b.length, null);
        if (!head) {
            c.getOutputStream().write(b);
            c.getOutputStream().flush();
        }
    }

    // ------------------------------------------------------------------ pages

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String human(long bytes) {
        if (bytes >= 1L << 30) return String.format(Locale.US, "%.2f GB", bytes / (double) (1L << 30));
        if (bytes >= 1L << 20) return String.format(Locale.US, "%.1f MB", bytes / (double) (1L << 20));
        return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
    }

    // Kept inline (no external assets) so the page works offline on a car/phone LAN.
    private static final String CSS =
            "*{box-sizing:border-box}"
            + ":root{--bg:#0b0e13;--card:#141a24;--line:#242e3d;--txt:#e9edf2;--sub:#8a94a3;--blue:#4da6ff}"
            + "body{margin:0;font:15px/1.6 -apple-system,BlinkMacSystemFont,'Segoe UI',system-ui,sans-serif;color:var(--txt);"
            + "background:radial-gradient(900px 420px at 12% -8%,#16324e 0%,transparent 60%),radial-gradient(700px 380px at 92% 0%,#142b3a 0%,transparent 60%),var(--bg) fixed;"
            + "-webkit-font-smoothing:antialiased}"
            + "body:before{content:'';position:fixed;top:0;left:0;right:0;height:3px;background:linear-gradient(90deg,#2b7de9,#4dd0e1,#7c9cff);z-index:9}"
            + ".wrap{max-width:1080px;margin:0 auto;padding:32px 20px 64px}"
            + "a{color:var(--blue);text-decoration:none}a:hover{text-decoration:underline}"
            + "header{display:flex;align-items:center;justify-content:space-between;gap:20px;flex-wrap:wrap;margin-bottom:20px}"
            + ".brand{display:flex;align-items:center;gap:13px}"
            + ".mark{width:42px;height:42px;border-radius:12px;background:linear-gradient(135deg,#2563eb,#4dd0e1);"
            + "display:flex;align-items:center;justify-content:center;font-size:18px;color:#fff;box-shadow:0 6px 20px rgba(37,99,235,.35)}"
            + "h1{font-size:22px;font-weight:650;letter-spacing:.4px;margin:0;line-height:1.25}"
            + ".sub{color:var(--sub);font-size:12px;margin-top:2px;letter-spacing:.3px}"
            + ".stats{display:flex;gap:9px;flex-wrap:wrap}"
            + ".stat{position:relative;background:var(--card);border:1px solid var(--line);border-radius:11px;padding:9px 15px;min-width:104px;overflow:hidden}"
            + ".stat:before{content:'';position:absolute;top:0;left:0;right:0;height:2px;background:var(--accent,#2b7de9)}"
            + ".stat b{display:block;font-size:19px;font-weight:650;line-height:1.3;font-variant-numeric:tabular-nums}"
            + ".stat span{font-size:11px;color:var(--sub);letter-spacing:.5px}"
            + ".bar{height:5px;border-radius:99px;background:#1c2431;display:flex;overflow:hidden;margin:0 0 8px}"
            + ".bar i{display:block;height:100%}"
            + ".legend{display:flex;gap:15px;flex-wrap:wrap;color:var(--sub);font-size:11px;margin-bottom:16px}"
            + ".legend s{display:inline-block;width:7px;height:7px;border-radius:50%;margin-right:5px;text-decoration:none}"
            + ".tools{display:flex;gap:10px;flex-wrap:wrap;align-items:center;margin-bottom:8px}"
            + ".search{flex:1;min-width:210px;position:relative}"
            + ".search input{width:100%;padding:9px 32px 9px 34px;border-radius:10px;border:1px solid var(--line);"
            + "background:var(--card);color:var(--txt);font-size:13px;outline:none;transition:border-color .15s,box-shadow .15s}"
            + ".search input:focus{border-color:#3b82f6;box-shadow:0 0 0 3px rgba(59,130,246,.14)}"
            + ".search input::-webkit-search-cancel-button{display:none}"
            + ".search svg{position:absolute;left:11px;top:11px;opacity:.5}"
            + ".clear{position:absolute;right:8px;top:5px;color:var(--sub);cursor:pointer;font-size:16px;padding:2px 6px;border-radius:6px;display:none}"
            + ".clear:hover{color:var(--txt);background:#1f2b3d}"
            + ".chips{display:flex;gap:6px;flex-wrap:wrap}"
            + ".chip{display:inline-flex;align-items:center;gap:6px;text-decoration:none;cursor:pointer;user-select:none;padding:7px 12px;border-radius:999px;"
            + "border:1px solid var(--line);background:var(--card);color:#a8b2c0;font-size:12px;transition:all .15s}"
            + ".chip:hover{border-color:#3d5674;color:var(--txt);text-decoration:none}"
            + ".chip.on{background:linear-gradient(135deg,#1d4ed8,#2563eb);border-color:#3b82f6;color:#fff;box-shadow:0 3px 12px rgba(37,99,235,.28)}"
            + ".chip i{width:7px;height:7px;border-radius:50%;display:inline-block;background:var(--dot,#4da6ff)}"
            + ".chip.on i{background:#fff}"
            + ".chip u{text-decoration:none;opacity:.6;font-size:11px;font-variant-numeric:tabular-nums}"
            + ".day{margin:22px 0 10px;display:flex;align-items:center;gap:12px;color:#c3ccd8;font-size:13px;font-weight:600;letter-spacing:.4px}"
            + ".day em{font-style:normal;color:var(--sub);font-size:11px;font-weight:400;letter-spacing:0}"
            + ".day:after{content:'';flex:1;height:1px;background:linear-gradient(90deg,#2c394c,transparent)}"
            + ".row{display:flex;align-items:center;gap:13px;background:var(--card);border:1px solid var(--line);"
            + "border-left:3px solid var(--edge,#2b7de9);border-radius:10px;padding:9px 13px;margin-bottom:8px;"
            + "transition:border-color .15s,background .15s,transform .15s}"
            + ".row:hover{background:#192130;border-color:#3d5674;transform:translateX(2px)}"
            + ".play{width:36px;height:36px;flex:none;border-radius:9px;background:linear-gradient(135deg,#1e3a5f,#1b2b45);color:#67b7ff;"
            + "display:flex;align-items:center;justify-content:center;text-decoration:none;font-size:13px;transition:all .15s}"
            + ".play:hover{background:linear-gradient(135deg,#2563eb,#3b82f6);color:#fff;text-decoration:none;box-shadow:0 3px 12px rgba(37,99,235,.35)}"
            + ".meta{flex:1;min-width:0}"
            + ".l1{display:flex;align-items:center;gap:9px;flex-wrap:wrap}"
            + ".tm{font:600 14px/1.4 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-variant-numeric:tabular-nums}"
            + ".l2{margin-top:2px;display:flex;align-items:center;gap:10px;color:var(--sub);font-size:11px;flex-wrap:wrap}"
            + ".fn{font:11px/1.4 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:100%}"
            + ".badge{display:inline-block;padding:1px 7px;border-radius:5px;font-size:10px;font-weight:600;letter-spacing:.3px}"
            + ".t-DRIVE{background:#123a5c;color:#67b7ff}"
            + ".t-PARKING{background:#2c2a10;color:#e0c264}"
            + ".t-EVENT{background:#4a1d1d;color:#ff8d8d}"
            + ".t-LOCKED{background:#243a2a;color:#84d6a0}"
            + ".dl{flex:none;color:var(--sub);text-decoration:none;font-size:16px;padding:5px 8px;border-radius:8px;transition:all .15s}"
            + ".dl:hover{color:var(--blue);background:#1b2b45;text-decoration:none}"
            + ".empty{text-align:center;color:var(--sub);padding:56px 20px;background:var(--card);border:1px dashed #2a3444;border-radius:12px;margin-top:20px}"
            + ".empty b{display:block;font-size:26px;opacity:.4;margin-bottom:6px}"
            + ".back{display:inline-flex;align-items:center;gap:6px;font-size:12px;color:#a8b2c0;margin-bottom:20px;padding:6px 11px;border:1px solid var(--line);border-radius:8px;background:var(--card)}"
            + ".back:hover{color:var(--txt);border-color:#3d5674;text-decoration:none}"
            + ".ptitle{font-size:19px;font-weight:600;margin:0 0 7px;word-break:break-all}"
            + ".pinfo{color:var(--sub);font-size:12px;margin:0;display:flex;gap:10px;align-items:center;flex-wrap:wrap}"
            + ".pfoot{margin-top:18px;display:flex;gap:10px;flex-wrap:wrap}"
            + "video{width:100%;max-width:1000px;background:#000;border:1px solid #242e3d;border-radius:12px;margin-top:16px;display:block;box-shadow:0 14px 44px rgba(0,0,0,.5)}"
            + "::-webkit-scrollbar{width:9px}::-webkit-scrollbar-thumb{background:#2a3444;border-radius:9px}"
            + "@media(max-width:640px){.wrap{padding:20px 12px 40px}.stat{min-width:auto;flex:1}.row{gap:10px;padding:9px 10px}.l2{gap:6px}}";

    private static final String JS =
            "var cur='ALL';"
            + "function setType(t,el){cur=t;var c=document.getElementsByClassName('chip');"
            + "for(var i=0;i<c.length;i++)if(c[i].getAttribute('data-k'))c[i].className='chip'+(c[i]===el?' on':'');apply();}"
            + "function clearQ(){var e=document.getElementById('q');if(e){e.value='';apply();e.focus();}}"
            + "function apply(){var e=document.getElementById('q');var q=e?(e.value||'').toLowerCase().trim():'';var n=0;"
            + "var x=document.getElementById('cl');if(x)x.style.display=q?'block':'none';"
            + "var rows=document.getElementsByClassName('row');"
            + "for(var i=0;i<rows.length;i++){var r=rows[i];"
            + "var ok=(cur==='ALL'||r.getAttribute('data-t')===cur)&&(!q||(r.getAttribute('data-n')||'').toLowerCase().indexOf(q)>=0);"
            + "r.style.display=ok?'':'none';if(ok)n++;}"
            + "var gs=document.getElementsByClassName('grp');"
            + "for(var g=0;g<gs.length;g++){var rs=gs[g].getElementsByClassName('row'),v=0;"
            + "for(var k=0;k<rs.length;k++)if(rs[k].style.display!=='none')v++;gs[g].style.display=v?'':'none';}"
            + "var z=document.getElementById('none');if(z)z.style.display=n?'none':'';"
            + "var s=document.getElementById('shown');if(s)s.textContent=n;}";

    private static String shell(String body) {
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>StarDash 录像</title><style>" + CSS + "</style></head><body>"
                + body + "<script>" + JS + "</script></body></html>";
    }

    private static String chip(String key, String label, int count, boolean on) {
        return "<div class=\"chip" + (on ? " on" : "") + "\" data-k=\"" + key
                + "\" style=\"--dot:" + typeColor(key) + "\" onclick=\"setType('" + key + "',this)\">"
                + "<i></i>" + label + " <u>" + count + "</u></div>";
    }

    private static String typeClass(String type) {
        switch (type) {
            case "PARKING": return "PARKING";
            case "EVENT": return "EVENT";
            case "LOCKED": return "LOCKED";
            default: return "DRIVE";
        }
    }

    private static String typeColor(String type) {
        switch (type) {
            case "PARKING": return "#d9b84a";
            case "EVENT": return "#f27b7b";
            case "LOCKED": return "#5ec98a";
            default: return "#4da6ff";
        }
    }

    private static String listPage() {
        List<Storage.Clip> clips = Storage.list(true);
        long total = 0;
        int drives = 0, parks = 0, events = 0, locks = 0;
        for (Storage.Clip c : clips) {
            total += c.file.length();
            if ("PARKING".equals(c.type)) parks++;
            else if ("EVENT".equals(c.type)) events++;
            else if ("LOCKED".equals(c.type)) locks++;
            else drives++;
        }
        StringBuilder b = new StringBuilder("<div class=\"wrap\"><header><div class=\"brand\">")
                .append("<div class=\"mark\">▶</div><div>")
                .append("<h1>StarDash 录像</h1><div class=\"sub\">局域网播放 · 只读访问 · 支持拖动进度</div>")
                .append("</div></div><div class=\"stats\">")
                .append("<div class=\"stat\" style=\"--accent:#2b7de9\"><b>").append(clips.size())
                .append("</b><span>片段总数</span></div>")
                .append("<div class=\"stat\" style=\"--accent:#4dd0e1\"><b>").append(human(total))
                .append("</b><span>占用空间</span></div>")
                .append("<div class=\"stat\" style=\"--accent:#7c9cff\"><b id=\"shown\">").append(clips.size())
                .append("</b><span>当前显示</span></div>")
                .append("</div></header>");

        int denom = Math.max(1, clips.size());
        int wd = (int) Math.round(drives * 100.0 / denom);
        int wp = (int) Math.round(parks * 100.0 / denom);
        int we = (int) Math.round(events * 100.0 / denom);
        int wl = Math.max(0, 100 - wd - wp - we);
        b.append("<div class=\"bar\" title=\"类型分布\">");
        if (wd > 0) b.append("<i style=\"width:").append(wd).append("%;background:#4da6ff\"></i>");
        if (wp > 0) b.append("<i style=\"width:").append(wp).append("%;background:#d9b84a\"></i>");
        if (we > 0) b.append("<i style=\"width:").append(we).append("%;background:#f27b7b\"></i>");
        if (wl > 0) b.append("<i style=\"width:").append(wl).append("%;background:#5ec98a\"></i>");
        b.append("</div><div class=\"legend\">");
        if (drives > 0) b.append("<span><s style=\"background:#4da6ff\"></s>行车 ").append(drives).append("</span>");
        if (parks > 0) b.append("<span><s style=\"background:#d9b84a\"></s>停车缩时 ").append(parks).append("</span>");
        if (events > 0) b.append("<span><s style=\"background:#f27b7b\"></s>停车事件 ").append(events).append("</span>");
        if (locks > 0) b.append("<span><s style=\"background:#5ec98a\"></s>已锁定 ").append(locks).append("</span>");
        b.append("</div>");

        b.append("<div class=\"tools\"><div class=\"search\">")
                .append("<svg width=\"14\" height=\"14\" viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2\">")
                .append("<circle cx=\"11\" cy=\"11\" r=\"7\"></circle><path d=\"M20 20l-4-4\"></path></svg>")
                .append("<input id=\"q\" type=\"search\" placeholder=\"搜索文件名…\" oninput=\"apply()\">")
                .append("<span class=\"clear\" id=\"cl\" onclick=\"clearQ()\" title=\"清除\">×</span></div>")
                .append("<div class=\"chips\">");
        b.append(chip("ALL", "全部", clips.size(), true));
        b.append(chip("DRIVE", "行车", drives, false));
        b.append(chip("PARKING", "停车缩时", parks, false));
        b.append(chip("EVENT", "停车事件", events, false));
        b.append(chip("LOCKED", "已锁定", locks, false));
        b.append("</div></div>");

        SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy年M月d日 EEEE", Locale.CHINA);
        SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
        java.util.Map<String, long[]> dayStats = new java.util.HashMap<>();
        for (Storage.Clip c : clips) {
            String d = dayFmt.format(new Date(c.time));
            long[] v = dayStats.get(d);
            if (v == null) {
                v = new long[2];
                dayStats.put(d, v);
            }
            v[0]++;
            v[1] += c.file.length();
        }
        String lastDay = null;
        for (Storage.Clip c : clips) {
            String name = c.file.getName();
            String rel = c.file.getAbsolutePath();
            String day = dayFmt.format(new Date(c.time));
            if (!day.equals(lastDay)) {
                if (lastDay != null) b.append("</div>");
                long[] ds = dayStats.get(day);
                b.append("<div class=\"grp\"><div class=\"day\">").append(esc(day))
                        .append("<em>").append(ds[0]).append(" 个 · ").append(human(ds[1])).append("</em></div>");
                lastDay = day;
            }
            b.append("<div class=\"row\" style=\"--edge:").append(typeColor(c.type))
                    .append("\" data-t=\"").append(esc(c.type)).append("\" data-n=\"").append(esc(name)).append("\">")
                    .append("<a class=\"play\" href=\"/play/").append(esc(rel)).append("\" title=\"播放\">▶</a>")
                    .append("<div class=\"meta\"><div class=\"l1\"><span class=\"tm\">")
                    .append(timeFmt.format(new Date(c.time))).append("</span>")
                    .append("<span class=\"badge t-").append(typeClass(c.type)).append("\">")
                    .append(typeLabel(c.type)).append("</span></div>")
                    .append("<div class=\"l2\"><span class=\"fn\">").append(esc(name)).append("</span>")
                    .append("<span>").append(human(c.file.length())).append("</span></div></div>")
                    .append("<a class=\"dl\" href=\"/clip/").append(esc(rel))
                    .append("\" title=\"下载原文件\" download>↓</a></div>");
        }
        if (lastDay != null) b.append("</div>");
        b.append("<div class=\"empty\" id=\"none\" style=\"display:none\"><b>⌕</b>没有匹配的片段</div></div>");
        return shell(b.toString());
    }

    private static String typeLabel(String type) {
        switch (type) {
            case "PARKING": return "停车缩时";
            case "EVENT": return "停车事件";
            case "LOCKED": return "已锁定";
            default: return "行车";
        }
    }

    private static String clipType(File f) {
        if (f == null) return "DRIVE";
        String p = f.getAbsolutePath();
        if (p.contains("/" + Storage.LOCKED + "/")) return "LOCKED";
        if (p.contains("/" + Storage.EVENT + "/")) return "EVENT";
        if (p.contains("/" + Storage.PARKING + "/")) return "PARKING";
        return "DRIVE";
    }

    private static String playPage(String rel) {
        File f = resolve(rel);
        String path = f == null ? rel : f.getAbsolutePath();
        String name = f == null ? rel : f.getName();
        long size = f == null ? 0 : f.length();
        String ct = clipType(f);
        String when = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date(f == null ? 0 : f.lastModified()));
        return shell("<div class=\"wrap\">"
                + "<a class=\"back\" href=\"/\">← 返回列表</a>"
                + "<h1 class=\"ptitle\">" + esc(name) + "</h1>"
                + "<p class=\"pinfo\"><span class=\"badge t-" + typeClass(ct) + "\">"
                + typeLabel(ct) + "</span><span>" + human(size) + "</span><span>" + when + "</span></p>"
                + "<video controls autoplay playsinline preload=\"metadata\" src=\"/clip/" + esc(path) + "\"></video>"
                + "<div class=\"pfoot\"><a class=\"chip\" style=\"--dot:" + typeColor(ct)
                + "\" href=\"/clip/" + esc(path) + "\" download>↓ 下载原文件</a>"
                + "<a class=\"chip\" style=\"--dot:#4da6ff\" href=\"/\">← 返回列表</a></div>"
                + "</div>");
    }

    // ------------------------------------------------------------------ address

    /**
     * All usable non-loopback IPv4 addresses. A head unit or phone can expose several interfaces
     * (Wi-Fi, USB tethering, virtual adapters), and only some are reachable from the LAN, so the
     * settings page shows every candidate rather than guessing one.
     */
    static List<String> localIps() {
        List<String> out = new java.util.ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()
                            && !out.contains(a.getHostAddress())) {
                        out.add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }
}
