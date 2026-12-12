package tv.arcade;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Connects to TV Pad phones (asiangirlzga/tvpad). Every phone runs a TCP server on port 8765 and sends one line per key event:
 * "D96" = Android key 96 down, "U96" = key 96 up (lines that start with anything else, such as the keepalive "P", are ignored).
 *
 * Up to four phones can be connected at once. The first phone is pad 0 (the same player as the TV remote), the next ones are
 * pads 1, 2 and 3 = players 2, 3 and 4. Phones are found by themselves: the default gateway (the phone's hotspot), the typed
 * address, and a quick scan of the TV's own Wi-Fi network (/24) for port 8765.
 */
public class PadClient {
    public static final int PORT = 8765;
    public static final int MAX = 4;

    public interface Listener {
        void onKey(boolean down, int code, int pad);
        /** The set of connected pads changed: pads[i] is true when pad i is connected. */
        void onPads(boolean[] pads);
    }

    private final Context ctx;
    private final Listener listener;
    private volatile String manualHost = "";
    private volatile boolean running;
    private volatile String status = "Starting...";
    private final Map<String, Socket> socks = new HashMap<String, Socket>();      // host -> socket (guarded by this)
    private final String[] slot = new String[MAX];                                // pad index -> host (guarded by this)
    private final Set<String> trying = new HashSet<String>();                     // hosts being connected right now (guarded by this)
    private ExecutorService scan;
    private Thread thread;
    private volatile long lastScan;

    public PadClient(Context c, Listener l) { ctx = c.getApplicationContext(); listener = l; }

    public void setManualHost(String h) {
        String old = manualHost;
        manualHost = h == null ? "" : h.trim();
        if (!old.equals(manualHost)) drop(old);                                   // reconnect to the new address
    }
    public String getManualHost() { return manualHost; }
    public String getStatus() { return status; }
    public synchronized boolean isConnected() { return socks.size() > 0; }
    public synchronized int count() { return socks.size(); }

    public void start() {
        if (running) return;
        running = true;
        scan = Executors.newFixedThreadPool(40);
        thread = new Thread(new Runnable() { public void run() { loop(); } }, "tvpad-client");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        List<Socket> all;
        synchronized (this) { all = new ArrayList<Socket>(socks.values()); }
        for (Socket s : all) { try { s.close(); } catch (IOException ignored) { } }
        if (scan != null) scan.shutdownNow();
        if (thread != null) thread.interrupt();
    }

    private void drop(String host) {
        Socket s;
        synchronized (this) { s = socks.get(host); }
        if (s != null) { try { s.close(); } catch (IOException ignored) { } }
    }

    private void loop() {
        while (running) {
            int n = count();
            String gw = gateway(), man = manualHost;
            if (n < MAX) {
                if (man.length() > 0) tryHost(man);
                if (gw != null) tryHost(gw);
                long now = System.currentTimeMillis();
                long every = n == 0 ? 8000 : 20000;
                if (now - lastScan > every) { lastScan = now; scanLan(); }
            }
            if (n == 0) status = (gw == null && man.length() == 0) ? "No network. Join the phone's hotspot or Wi-Fi." : "Looking for phones (TV Pad app) ...";
            else status = n + (n == 1 ? " phone" : " phones") + " connected";
            sleep(n == 0 ? 2500 : 5000);
        }
    }

    /** Try every address of the TV's own /24 network that is not already connected. */
    private void scanLan() {
        String me = ownIp();
        if (me == null) return;
        int dot = me.lastIndexOf('.');
        if (dot < 0) return;
        String base = me.substring(0, dot + 1);
        for (int i = 1; i < 255; i++) {
            String h = base + i;
            if (h.equals(me)) continue;
            tryHost(h);
        }
    }

    private void tryHost(final String host) {
        synchronized (this) {
            if (socks.containsKey(host) || trying.contains(host) || socks.size() >= MAX) return;
            trying.add(host);
        }
        try {
            scan.execute(new Runnable() { public void run() { connect(host); } });
        } catch (RuntimeException e) {
            synchronized (this) { trying.remove(host); }
        }
    }

    private void connect(String host) {
        Socket s = new Socket();
        int pad = -1;
        try {
            s.connect(new InetSocketAddress(host, PORT), 600);
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            synchronized (this) {
                trying.remove(host);
                for (int i = 0; i < MAX; i++) if (slot[i] == null) { pad = i; break; }
                if (pad < 0) { s.close(); return; }
                slot[pad] = host; socks.put(host, s);
            }
            pads();
            s.setSoTimeout(9000);                 // the phone sends a keepalive every 2 s, so silence for 9 s = dead link
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), "US-ASCII"), 256);
            String line;
            long lastLine = System.currentTimeMillis();
            while (running) {
                try {
                    line = in.readLine();
                } catch (java.net.SocketTimeoutException t) {
                    // old TV Pad phones send no keepalive: only give up when the socket is really dead
                    if (System.currentTimeMillis() - lastLine > 600000L) break;
                    continue;
                }
                if (line == null) break;
                lastLine = System.currentTimeMillis();
                line = line.trim();
                if (line.length() < 2) continue;
                char t = line.charAt(0);
                if (t != 'D' && t != 'U') continue;
                try { listener.onKey(t == 'D', Integer.parseInt(line.substring(1)), pad); } catch (NumberFormatException ignored) { }
            }
        } catch (IOException ignored) {
            // nothing there
        } finally {
            boolean was;
            synchronized (this) {
                trying.remove(host);
                was = pad >= 0 && socks.get(host) == s;
                if (was) { socks.remove(host); slot[pad] = null; }
            }
            try { s.close(); } catch (IOException ignored) { }
            if (was) { pads(); lastScan = 0; }
        }
    }

    private void pads() {
        boolean[] p = new boolean[MAX];
        synchronized (this) { for (int i = 0; i < MAX; i++) p[i] = slot[i] != null; }
        listener.onPads(p);
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }

    /** The TV's own IPv4 address on the active network, or null. */
    private String ownIp() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                Network n = cm == null ? null : cm.getActiveNetwork();
                LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
                if (lp != null) {
                    for (LinkAddress a : lp.getLinkAddresses()) {
                        if (a.getAddress() instanceof Inet4Address && !a.getAddress().isLoopbackAddress()) return a.getAddress().getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int g = wm == null ? 0 : wm.getConnectionInfo().getIpAddress();
            if (g != 0) return (g & 0xff) + "." + ((g >> 8) & 0xff) + "." + ((g >> 16) & 0xff) + "." + ((g >> 24) & 0xff);
        } catch (Exception ignored) { }
        return null;
    }

    /** Default gateway of the active network, or null. */
    private String gateway() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                Network n = cm == null ? null : cm.getActiveNetwork();
                LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
                if (lp != null) {
                    for (RouteInfo r : lp.getRoutes()) {
                        if (r.isDefaultRoute() && r.getGateway() != null && r.getGateway() instanceof Inet4Address) {
                            return r.getGateway().getHostAddress();
                        }
                    }
                }
            }
        } catch (Exception ignored) { }
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int g = wm == null ? 0 : wm.getDhcpInfo().gateway;
            if (g != 0) return (g & 0xff) + "." + ((g >> 8) & 0xff) + "." + ((g >> 16) & 0xff) + "." + ((g >> 24) & 0xff);
        } catch (Exception ignored) { }
        return null;
    }
}
