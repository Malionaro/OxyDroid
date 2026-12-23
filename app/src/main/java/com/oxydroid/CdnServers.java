package com.oxydroid;

import android.util.Log;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent;
import kotlinx.coroutines.Deferred;
import kotlinx.coroutines.GlobalScope;

/**
 * The Steam content servers (CDN) one download uses, and which of them to ask next.
 *
 * <p>Steam's list can mix HTTPS servers with plain HTTP ones. Outside China the HTTPS ones are used
 * and the HTTP ones kept in reserve. When Steam gives a server for China only (dl.steam.clngaa.com,
 * issue #8) the player is there, and it is the other way round: China's servers are plain HTTP, and
 * the foreign HTTPS ones may be slow or blocked. Chunks are encrypted with the depot key and
 * checksummed, so plain HTTP cannot slip in other content.
 *
 * <p>A server that keeps failing rests for a while. When all of them rest, or one chunk has failed
 * several times, the reserve joins the list, then servers of other regions (from Zomdroid, where
 * every server of a player's region answered 503 for hours).
 *
 * <p>Used by many download threads at once: the list only grows.
 */
final class CdnServers {
    private static final String TAG = "OxyDroid/SteamDL";

    /** Where server lists come from: Steam, or a test. Null when there is none. */
    interface Source { List<Server> get(Integer cell); }

    /** One request to one server. */
    interface Request<T> { T run(Server server) throws Exception; }

    /** Any number is a valid cell to Steam; a spread of them reaches other regions. */
    private static final int[] OTHER_CELLS = {1, 4, 5, 14, 15, 25, 32, 33, 38, 50, 52, 63, 64, 66, 92, 116};
    private static final int ENOUGH_NEW = 12;
    /** Failures in a row (a server that cannot be reached at all counts double) before a rest. */
    private static final int REST_AFTER = 3;
    private static final long REST_MS = 60_000L;
    /** Tries of one chunk before the reserve joins, and before the other regions do. */
    private static final int TRIES_BEFORE_RESERVE = 5, TRIES_BEFORE_REGIONS = 10;
    /** Servers asked for a manifest before the reserve gets its turn. */
    private static final int MANIFEST_BEFORE_RESERVE = 4;

    private static final class Health {
        int failures;
        long restUntil;
    }

    private final Source source;
    private final List<Server> list = new CopyOnWriteArrayList<>();
    private final List<Server> reserve = new ArrayList<>();
    private final AtomicInteger cursor = new AtomicInteger();
    private final ConcurrentHashMap<String, Health> health = new ConcurrentHashMap<>();
    /** 0 = the first list, 1 = with the reserve, 2 = with other regions. */
    private volatile int stage;

    CdnServers(Source source, List<Server> first) {
        this.source = source;
        List<Server> https = new ArrayList<>(), http = new ArrayList<>();
        boolean china = false;
        for (Server s : first) {
            if (chinaOnly(s)) china = true;
            // A server for China only stays with the HTTP ones there, whatever its protocol.
            if (s.getProtocol() == Server.ConnectionProtocol.HTTPS && !chinaOnly(s)) https.add(s);
            else http.add(s);
        }
        boolean httpFirst = china || https.isEmpty();
        list.addAll(httpFirst ? http : https);
        reserve.addAll(httpFirst ? https : http);
    }

    /** Steam's servers for this player, or null when it gives none. */
    static CdnServers fetch(SteamContent content) {
        Source source = cell -> request(content, cell);
        List<Server> first = source.get(null);
        if (first == null || first.isEmpty()) return null;
        List<Server> forced = forcedForTest(first);
        CdnServers servers = new CdnServers(source, forced != null ? forced : first);
        if (forced != null) {
            servers.reserve.clear();
            servers.stage = 2;   // no way back to the other servers: the test is about these
        }
        Log.i(TAG, "CDN servers: " + hosts(servers.list) + "; in reserve: " + hosts(servers.reserve)
                + (forced != null ? " (forced for a test)" : ""));
        return servers;
    }

    boolean isEmpty() { return list.isEmpty(); }

    /** The server for try number {@code attempt} (from 0) of a chunk: round-robin, past the resting ones. */
    Server next(int attempt) {
        if (attempt >= TRIES_BEFORE_REGIONS) widen(2);
        else if (attempt >= TRIES_BEFORE_RESERVE) widen(1);
        while (true) {
            int n = list.size();
            for (int i = 0; i < n; i++) {
                Server s = list.get(Math.floorMod(cursor.getAndIncrement(), n));
                if (!resting(s)) return s;
            }
            int now = stage;
            if (now >= 2 || Thread.currentThread().isInterrupted())
                return list.get(Math.floorMod(cursor.getAndIncrement(), n));
            widen(now + 1);
        }
    }

    void succeeded(Server s) { health.remove(host(s)); }

    void failed(Server s, Throwable error) {
        Health h = health.computeIfAbsent(host(s), k -> new Health());
        synchronized (h) {
            h.failures += unreachable(error) ? 2 : 1;
            if (h.failures >= REST_AFTER)
                h.restUntil = System.currentTimeMillis() + REST_MS * Math.min(h.failures - REST_AFTER + 1, 5);
        }
    }

    /**
     * {@code request} on one server after another until one answers. The reserve gets its turn after
     * a few failures instead of after the whole list: with twenty unreachable servers that alone
     * would take minutes. Throws the last error when all have failed.
     */
    <T> T firstAnswer(String what, BooleanSupplier running, Request<T> request) throws Exception {
        Set<String> asked = new HashSet<>();
        Exception last = null;
        while (running.getAsBoolean()) {
            if (asked.size() >= MANIFEST_BEFORE_RESERVE) widen(1);
            Server s = null;
            // The newest servers first, once the first ones have had their chance.
            int n = list.size();
            for (int i = 0; i < n && s == null; i++) {
                Server c = list.get(stage == 0 ? i : n - 1 - i);
                if (!asked.contains(host(c))) s = c;
            }
            if (s == null) {
                if (stage >= 2) break;
                widen(stage + 1);
                continue;
            }
            asked.add(host(s));
            try {
                T answer = request.run(s);
                succeeded(s);
                return answer;
            } catch (InterruptedException cancelled) {
                throw cancelled;
            } catch (Exception e) {
                last = e;
                failed(s, e);
                Log.w(TAG, what + " via " + host(s) + " failed: " + e);
            }
        }
        throw last != null ? last : new java.io.IOException("no content server answered");
    }

    /** Brings the list to {@code target} (see {@link #stage}); each step happens once. */
    private synchronized void widen(int target) {
        if (stage < 1 && target >= 1) {
            list.addAll(reserve);
            if (!reserve.isEmpty()) Log.i(TAG, "CDN: the reserve joins: " + hosts(reserve));
            stage = 1;
        }
        if (stage < 2 && target >= 2) {
            Set<String> known = new HashSet<>();
            for (Server s : list) known.add(host(s));
            int added = 0;
            for (int cell : OTHER_CELLS) {
                List<Server> more = source.get(cell);
                if (more == null) break;   // no connection to Steam, or cancelled: the others would wait too
                for (Server s : more)
                    if (known.add(host(s))) { list.add(s); added++; }
                if (added >= ENOUGH_NEW) break;
            }
            Log.i(TAG, "CDN: " + added + " server(s) of other regions join");
            stage = 2;
        }
    }

    private boolean resting(Server s) {
        Health h = health.get(host(s));
        if (h == null) return false;
        synchronized (h) { return h.restUntil > System.currentTimeMillis(); }
    }

    /** The server did not answer at all (blocked, no route, no such host), rather than with an error. */
    private static boolean unreachable(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause())
            if (t instanceof java.net.SocketException || t instanceof java.net.UnknownHostException
                    || t instanceof java.net.SocketTimeoutException || t instanceof TimeoutException
                    || t instanceof javax.net.ssl.SSLException) return true;
        return false;
    }

    private static boolean chinaOnly(Server s) {
        return s.getSteamChinaOnly() || host(s).endsWith(".clngaa.com");
    }

    static String host(Server s) {
        return s.getHost() != null ? s.getHost() : String.valueOf(s.getVHost());
    }

    private static String hosts(List<Server> servers) {
        StringBuilder b = new StringBuilder().append(servers.size());
        int shown = 0;
        for (Server s : servers) {
            if (shown == 4) { b.append(", …"); break; }
            b.append(shown++ == 0 ? " (" : ", ").append(host(s));
        }
        return b.append(shown > 0 ? ")" : "").toString();
    }

    /**
     * Debug builds: other servers than Steam's choice, to try the HTTP way outside China.
     * "adb shell setprop debug.oxydroid.cdn http" takes the HTTP servers of the list only, "china"
     * Steam China's own server; "" (or a phone restart) ends the test. Null when not asked for.
     */
    private static List<Server> forcedForTest(List<Server> first) {
        if (!BuildConfig.DEBUG) return null;
        String mode = "";
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                new ProcessBuilder("getprop", "debug.oxydroid.cdn").start().getInputStream()))) {
            String line = r.readLine();
            if (line != null) mode = line.trim();
        } catch (Exception e) {
            Log.w(TAG, "getprop failed: " + e);
        }
        List<Server> forced = new ArrayList<>();
        if (mode.equals("china")) forced.add(Server.fromHostAndPort("dl.steam.clngaa.com", 80));
        if (mode.equals("http"))
            for (Server s : first) if (s.getProtocol() == Server.ConnectionProtocol.HTTP) forced.add(s);
        return forced.isEmpty() ? null : forced;
    }

    @SuppressWarnings("unchecked")
    private static List<Server> request(SteamContent content, Integer cell) {
        try {
            Deferred<List<Server>> d = content.getServersForSteamPipe(cell, null, GlobalScope.INSTANCE);
            long deadline = System.currentTimeMillis() + (cell == null ? 30000 : 10000);
            while (!d.isCompleted()) {
                if (System.currentTimeMillis() > deadline) throw new TimeoutException("no answer");
                Thread.sleep(40);
            }
            return (List<Server>) d.getCompleted();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            Log.w(TAG, "CDN server list" + (cell == null ? "" : " of cell " + cell) + " failed: " + e);
            return null;
        }
    }
}
