package com.oxydroid;

import android.app.Activity;
import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.widget.Toast;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Steam on the player's PC, used by the game here: lobbies, friends and Steam's P2P connections go
 * through a small program on the PC (tools/steam-bridge/SteamBridge.cs) to the Steam client there.
 * This class connects and pairs; the frames are steam_bridge.c's. Set up on the Multiplayer screen.
 */
public final class SteamBridge {
    private static final String TAG = "OxyDroid/SteamBridge";
    private static final int PORT = 27457;
    private static final int TIMEOUT_MS = 4000;   // with the pairing within the game's wait (vd_bridge_wait)

    /** Why the PC could not be used, in the player's language. */
    public static final class BridgeException extends IOException {
        final int text;
        BridgeException(int text) { super("bridge"); this.text = text; }
        public String text(Context c) { return c.getString(text); }
    }

    private static boolean started;   // one connection per process

    private SteamBridge() {}

    private static native void nativeExpect(boolean on);
    /** Serves the connection until it ends; false when Steam on the PC was never ready. */
    private static native boolean nativeRun(int fd);
    static native boolean isOnline();
    private static native byte[] nativeFriends();

    public static boolean isEnabled() {
        return LauncherPreferences.requireSingleton().isSteamBridge();
    }

    /** In the game's process, before the game starts: SteamAPI_Init waits for the outcome. */
    static synchronized void start(Activity game) {
        if (started || !isEnabled()) return;
        started = true;
        nativeExpect(true);
        LauncherPreferences prefs = LauncherPreferences.requireSingleton();
        String host = prefs.getSteamBridgeHost(), code = prefs.getSteamBridgeCode();
        new Thread(() -> run(game, host, code), "SteamBridge").start();
    }

    private static void run(Activity game, String host, String code) {
        boolean first = true;
        while (true) {
            try (Socket s = connect(host, code)) {
                if (first) toast(game, game.getString(R.string.steam_bridge_connected));
                if (!nativeRun(ParcelFileDescriptor.fromSocket(s).detachFd()))
                    throw new BridgeException(R.string.steam_bridge_no_steam);
                Log.i(TAG, "connection to the PC ended");
                toast(game, game.getString(R.string.steam_bridge_lost));
                first = false;
            } catch (IOException e) {
                Log.w(TAG, "no connection to the PC: " + e.getClass().getSimpleName());
                // The game has started without the PC's account and cannot change to it any more.
                if (first) {
                    nativeExpect(false);
                    toast(game, e instanceof BridgeException ? ((BridgeException) e).text(game)
                            : game.getString(R.string.steam_bridge_unreachable));
                    return;
                }
            }
            try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
        }
    }

    private static void toast(Activity game, String text) {
        game.runOnUiThread(() -> Toast.makeText(game, text, Toast.LENGTH_LONG).show());
    }

    /** Connects and pairs: each side proves that it knows the code without sending it. */
    static Socket connect(String host, String code) throws IOException {
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, PORT), TIMEOUT_MS);
            s.setSoTimeout(TIMEOUT_MS);
            DataInputStream in = new DataInputStream(s.getInputStream());
            byte[] hello = new byte[4], both = new byte[32], mine = new byte[16], proof = new byte[32];
            in.readFully(hello);
            if (!"OXB1".equals(new String(hello, StandardCharsets.US_ASCII)))
                throw new BridgeException(R.string.steam_bridge_unreachable);
            in.readFully(both, 0, 16);
            new SecureRandom().nextBytes(mine);
            System.arraycopy(mine, 0, both, 16, 16);
            s.getOutputStream().write(ByteBuffer.allocate(48).put(mine).put(mac(code, 'C', both)).array());
            try {
                in.readFully(proof);
            } catch (EOFException e) {
                throw new BridgeException(R.string.steam_bridge_wrong_code);
            }
            if (!MessageDigest.isEqual(proof, mac(code, 'S', both)))
                throw new BridgeException(R.string.steam_bridge_wrong_code);
            s.setSoTimeout(0);
            return s;
        } catch (IOException | RuntimeException e) {
            s.close();
            throw e;
        }
    }

    private static byte[] mac(String code, char side, byte[] nonces) throws IOException {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(code.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            m.update((byte) side);
            return m.doFinal(nonces);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    /** The code as typed: any case, with or without spaces. */
    public static String cleanCode(String typed) {
        return typed.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    /** For the Multiplayer screen: connects once and returns the Steam name signed in on the PC. */
    public static String test(String host, String code) throws IOException {
        if (host.isEmpty() || code.isEmpty()) throw new BridgeException(R.string.steam_bridge_fill_in);
        try (Socket s = connect(host, code)) {
            s.setSoTimeout(15000);   // the PC starts its side of Steam first
            DataInputStream in = new DataInputStream(s.getInputStream());
            int size = Integer.reverseBytes(in.readInt());
            if (size < 1 || size > 4096) throw new IOException("bad frame");
            byte[] body = new byte[size];
            in.readFully(body);
            if (body[0] != 1) throw new BridgeException(R.string.steam_bridge_no_steam);
            return string(ByteBuffer.wrap(body, 9, size - 9).order(ByteOrder.LITTLE_ENDIAN));
        }
    }

    /** The friends in the game: SteamID, name, status and connect string of each; null = not known yet. */
    static List<String[]> friends() {
        byte[] data = nativeFriends();
        return data == null ? null : rows(data);
    }

    static List<String[]> rows(byte[] data) {
        List<String[]> rows = new ArrayList<>();
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        try {
            for (int n = b.getInt() / 4; n > 0; n--)
                rows.add(new String[] { string(b), string(b), string(b), string(b) });
        } catch (BufferUnderflowException | NegativeArraySizeException e) {
            Log.w(TAG, "friends list cut short");
        }
        return rows;
    }

    private static String string(ByteBuffer b) {
        byte[] text = new byte[b.getShort() & 0xFFFF];
        b.get(text);
        return new String(text, StandardCharsets.UTF_8);
    }
}
