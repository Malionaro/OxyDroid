package com.oxydroid;

import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.cdn.Client;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.handlers.steamcontent.CDNAuthToken;
import in.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.DepotManifest;
import in.dragonbra.javasteam.types.FileData;
import kotlinx.coroutines.Deferred;
import kotlinx.coroutines.GlobalScope;

/**
 * One Workshop item's files from Steam's depots, the same for the anonymous download
 * (SteamAnonModDownloader) and the signed-in one (SteamDownloadSpike).
 *
 * <p>Chunks go several at a time from any file, as in Zomdroid: the time goes to round trips to the
 * servers, and a mod of a few big files (Moono, 396 MB) crawled at one chunk at a time. Each chunk
 * is written at its own place through its own file handle; memory is one chunk per worker.
 */
final class WorkshopContent {
    private static final String TAG = "OxyDroid/WorkshopDL";
    private static final int PARALLEL_CHUNKS = 8;
    private static final int MAX_CHUNK_TRIES = 30;

    interface Progress {
        void line(String message);
        void percent(int percent);
    }

    private static final class ChunkJob {
        final File file;
        final ChunkData chunk;
        ChunkJob(File file, ChunkData chunk) { this.file = file; this.chunk = chunk; }
    }

    private final SteamContent content;
    private final Client cdn;
    private final int appId, depot;
    private final byte[] depotKey;
    private final BooleanSupplier running;
    private final Progress progress;
    private final Map<String, String> tokens = new HashMap<>();
    private CdnServers servers;

    private final AtomicReference<Throwable> firstError = new AtomicReference<>();
    private final AtomicLong doneBytes = new AtomicLong();
    private long totalBytes;
    private int lastPercent = -1;
    private long lastLine;

    WorkshopContent(SteamClient steam, int appId, int depot, byte[] depotKey, BooleanSupplier running, Progress progress) {
        this.content = steam.getHandler(SteamContent.class);
        this.cdn = new Client(steam);
        this.appId = appId;
        this.depot = depot;
        this.depotKey = depotKey;
        this.running = running;
        this.progress = progress;
    }

    /**
     * The item's files into {@code work}; false when that could not start (said in the log) or was
     * cancelled. A chunk no server gives throws. No worker is left running on return.
     */
    boolean download(long manifestGid, File work) throws Exception {
        servers = CdnServers.fetch(content);
        if (servers == null || servers.isEmpty()) { progress.line("✗ no CDN servers"); return false; }
        long requestCode = await(content.getManifestRequestCode(
                depot, appId, manifestGid, "public", null, GlobalScope.INSTANCE), 30000);
        DepotManifest manifest;
        try {
            manifest = servers.firstAnswer("workshop manifest", running, s ->
                    cdn.downloadManifestFuture(depot, manifestGid, requestCode, s, depotKey, null, tokenFor(s))
                            .get(90, TimeUnit.SECONDS));
        } catch (InterruptedException cancelled) {
            return false;
        } catch (Exception e) {
            if (running.getAsBoolean()) progress.line("✗ manifest download failed: " + describe(e));
            return false;
        }

        List<ChunkJob> jobs = new ArrayList<>();
        int files = 0;
        for (FileData f : manifest.getFiles()) {
            String rel = SteamAnonModDownloader.sanitizeRel(f.getFileName());
            if (rel == null) continue;
            File out = new File(work, rel);
            if (f.getFlags().contains(EDepotFileFlag.Directory)) { //noinspection ResultOfMethodCallIgnored
                out.mkdirs(); continue; }
            File parent = out.getParentFile();
            if (parent != null) //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            try (RandomAccessFile raf = new RandomAccessFile(out, "rw")) {
                raf.setLength(Math.max(f.getTotalSize(), 0));
            }
            files++;
            totalBytes += f.getTotalSize();
            for (ChunkData c : f.getChunks()) jobs.add(new ChunkJob(out, c));
        }
        progress.line(files + " file(s), " + size(totalBytes) + " — downloading…");

        ConcurrentLinkedQueue<ChunkJob> queue = new ConcurrentLinkedQueue<>(jobs);
        CountDownLatch latch = new CountDownLatch(PARALLEL_CHUNKS);
        List<Thread> pool = new ArrayList<>(PARALLEL_CHUNKS);
        for (int w = 0; w < PARALLEL_CHUNKS; w++) {
            Thread t = new Thread(() -> {
                try {
                    ChunkJob job;
                    while (running.getAsBoolean() && firstError.get() == null && (job = queue.poll()) != null)
                        fetch(job);
                } catch (Throwable e) {
                    firstError.compareAndSet(null, e);
                } finally {
                    latch.countDown();
                }
            }, "oxy-mod-dl-" + w);
            t.setDaemon(true);
            pool.add(t);
            t.start();
        }
        boolean cancelled = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                // cancel() interrupts this thread. The workers stop too, and this waits for them: the
                // caller deletes the work folder next.
                cancelled = true;
                firstError.compareAndSet(null, e);
                for (Thread t : pool) t.interrupt();
            }
        }
        if (cancelled || !running.getAsBoolean()) return false;
        Throwable error = firstError.get();
        if (error != null) throw error instanceof Exception ? (Exception) error : new IOException(error);
        progress.percent(100);
        return true;
    }

    /** One chunk, retried across the servers. Runs on a pool thread. */
    private void fetch(ChunkJob job) throws Exception {
        ChunkData chunk = job.chunk;
        Exception last = null;
        for (int t = 0; t < MAX_CHUNK_TRIES; t++) {
            if (!running.getAsBoolean() || firstError.get() != null) return;
            Server s = servers.next(t);
            // An incompressible chunk can be stored larger than it is: room for either. New for each
            // try: a request that timed out may still be writing into the last one.
            byte[] dest = new byte[Math.max(chunk.getCompressedLength(), chunk.getUncompressedLength())];
            int written;
            try {
                written = cdn.downloadDepotChunkFuture(depot, chunk, s, dest, depotKey, null, tokenFor(s))
                        .get(120, TimeUnit.SECONDS);
            } catch (InterruptedException cancelled) {
                throw cancelled;
            } catch (Exception e) {
                last = e;
                servers.failed(s, e);
                Log.w(TAG, "chunk via " + CdnServers.host(s) + " failed (try " + (t + 1) + "): " + describe(e));
                Thread.sleep(Math.min(400L * (t + 1), 5000L));
                continue;
            }
            servers.succeeded(s);
            try (RandomAccessFile raf = new RandomAccessFile(job.file, "rw")) {
                raf.seek(chunk.getOffset());
                raf.write(dest, 0, written);
            }
            report(doneBytes.addAndGet(written));
            return;
        }
        throw last != null ? last : new IOException("chunk download failed");
    }

    private synchronized void report(long done) {
        int pct = totalBytes > 0 ? (int) Math.min(100, done * 100 / totalBytes) : 0;
        if (pct <= lastPercent) return;
        lastPercent = pct;
        progress.percent(pct);
        long now = System.currentTimeMillis();
        if (now - lastLine < 1000) return;
        lastLine = now;
        progress.line(pct + "%  (" + size(done) + " / " + size(totalBytes) + ")");
    }

    /** The server's access token, asked once per server; null when it needs none. */
    private String tokenFor(Server s) throws InterruptedException {
        String host = CdnServers.host(s);
        synchronized (tokens) {   // held across the request: the workers all want the same one
            if (tokens.containsKey(host)) return tokens.get(host);
            String token = null;
            try {
                CDNAuthToken t = await(content.getCDNAuthToken(appId, depot, host, GlobalScope.INSTANCE), 15000);
                if (t != null && t.getResult() == EResult.OK) token = t.getToken();
            } catch (InterruptedException cancelled) {
                throw cancelled;
            } catch (Exception ignored) { /* Workshop content usually needs none */ }
            tokens.put(host, token);
            return token;
        }
    }

    private static String size(long bytes) {
        return bytes < 1024 * 1024 ? Math.max(1, bytes / 1024) + " KB" : bytes / (1024 * 1024) + " MB";
    }

    private static String describe(Throwable t) {
        while (t instanceof java.util.concurrent.ExecutionException && t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
    }

    @SuppressWarnings("unchecked")
    private static <T> T await(Deferred<T> d, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!d.isCompleted()) {
            if (System.currentTimeMillis() > deadline) throw new TimeoutException("no answer from Steam");
            Thread.sleep(40);
        }
        return (T) d.getCompleted();
    }
}
