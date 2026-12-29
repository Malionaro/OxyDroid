package com.oxydroid;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The address in a friend's Steam rich presence "connect" value. */
final class SteamConnect {
    private static final Pattern ADDRESS = Pattern.compile(
            "(?:^|\\s)\\+connect\\s+([A-Za-z0-9.-]{1,200}|\\[[0-9A-Fa-f:.]{2,45}\\]):(\\d{1,5})(?=\\s|$)");

    private static final Pattern LOBBY = Pattern.compile("(?:^|\\s)\\+connect_lobby\\s+(\\d{1,20})(?=\\s|$)");

    private SteamConnect() {}

    /** "+connect_lobby id" on its own, or null; only Steam itself (SteamBridge) can join one. */
    static String lobby(String connect) {
        Matcher m = LOBBY.matcher(connect);
        return m.find() ? "+connect_lobby " + m.group(1) : null;
    }

    /**
     * "+connect host:port" on its own, or null. The text comes from another player, so only a plain
     * address gets through to the game.
     */
    static String address(String connect) {
        Matcher m = ADDRESS.matcher(connect);
        if (!m.find()) return null;
        int port = Integer.parseInt(m.group(2));
        return port < 1 || port > 65535 ? null : "+connect " + m.group(1) + ":" + port;
    }
}
