package com.oxydroid;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import in.dragonbra.javasteam.enums.EClientPersonaStateFlag;
import in.dragonbra.javasteam.enums.EFriendRelationship;
import in.dragonbra.javasteam.enums.EPersonaState;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.handlers.steamfriends.Friend;
import in.dragonbra.javasteam.steam.handlers.steamfriends.KV;
import in.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends;
import in.dragonbra.javasteam.steam.handlers.steamfriends.callback.FriendsListCallback;
import in.dragonbra.javasteam.steam.handlers.steamfriends.callback.PersonaStateCallback;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.types.SteamID;

/**
 * Stands in for Steam's friends overlay in the game: a multiplayer mod that asks Steam to open it
 * (steam_overlay.c) gets this window with the friends who are playing Oxygen Not Included. A friend
 * whose game publishes "+connect host:port" (Steam's rich presence key "connect") can be joined: the
 * game gets the same callback the real overlay sends. Steam lobbies need Steam's own network: with
 * Steam on the PC (SteamBridge) they can be joined too, without it they are listed only.
 *
 * <p>Lives in the game's process. The friends come from the PC, or without one from a Steam session of
 * its own (the remembered sign-in), only while the window is open.
 */
final class SteamFriendsWindow {
    private static final String TAG = "OxyDroid/Friends";

    private static final class Row {
        final long id;
        String name = "", status = "", connect;
        boolean inGame;
        Row(long id) { this.id = id; }
    }

    private static Activity activity;            // the game's, set once per process
    private static SteamFriendsWindow current;   // UI thread only

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<Long, Row> friends = new HashMap<>();   // UI thread only
    private ArrayAdapter<Row> rows;
    private TextView message;
    private volatile boolean closed;

    private static native void nativeAttach();
    private static native void nativeJoin(long friendId, String connect);

    /** Called when the game's screen is created, before the game loads its Steam library. */
    static void attach(Activity game) {
        activity = game;
        try {
            System.loadLibrary("steam_api");
            nativeAttach();
            SteamBridge.start(game);
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "no friends window", e);
        }
    }

    /** From steam_overlay.c, on the game's thread. */
    @SuppressWarnings("unused")
    private static void open() {
        activity.runOnUiThread(() -> {
            if (current != null || activity.isFinishing()) return;
            current = new SteamFriendsWindow();
            current.show();
        });
    }

    private void show() {
        int pad = Math.round(20 * activity.getResources().getDisplayMetrics().density);
        AlertDialog.Builder builder =
                new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        message = new TextView(builder.getContext());
        message.setPadding(pad, pad / 2, pad, pad / 2);
        rows = new ArrayAdapter<Row>(builder.getContext(), android.R.layout.simple_list_item_2, android.R.id.text1) {
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int position) { return getItem(position).connect != null; }
            @Override public View getView(int position, View convert, ViewGroup parent) {
                View v = super.getView(position, convert, parent);
                Row row = getItem(position);
                TextView name = v.findViewById(android.R.id.text1), detail = v.findViewById(android.R.id.text2);
                name.setText(row.name);
                String join = activity.getString(row.connect != null
                        ? R.string.steam_friends_join : R.string.steam_friends_no_address);
                detail.setText(row.status.isEmpty() ? join : row.status + "\n" + join);
                name.setEnabled(row.connect != null);
                detail.setEnabled(row.connect != null);
                return v;
            }
        };
        ListView list = new ListView(builder.getContext());
        list.setAdapter(rows);
        LinearLayout box = new LinearLayout(builder.getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(message);
        box.addView(list);
        AlertDialog dialog = builder.setTitle(R.string.steam_friends_title).setView(box)
                .setNegativeButton(android.R.string.cancel, null).create();
        list.setOnItemClickListener((parent, view, position, id) -> {
            Row row = rows.getItem(position);
            nativeJoin(row.id, row.connect);
            dialog.dismiss();
        });
        dialog.setOnDismissListener(d -> { closed = true; current = null; });
        dialog.show();

        if (SteamBridge.isEnabled()) {
            fromPc();
            return;
        }
        SteamLogin login = SteamLogin.saved(activity);
        if (login == null) {
            message.setText(R.string.steam_friends_sign_in);
            return;
        }
        message.setText(R.string.crossplay_step_connect);
        new Thread(() -> session(login), "SteamFriends").start();
    }

    /** The friends as the PC knows them, asked again every second while the window is open. */
    private void fromPc() {
        if (closed) return;
        List<String[]> list = SteamBridge.isOnline() ? SteamBridge.friends() : null;
        friends.clear();
        if (list != null) {
            for (String[] f : list) {
                Row row = new Row(Long.parseUnsignedLong(f[0]));
                row.name = f[1];
                row.status = f[2];
                row.connect = SteamConnect.lobby(f[3]);
                if (row.connect == null) row.connect = SteamConnect.address(f[3]);
                row.inGame = true;
                friends.put(row.id, row);
            }
        }
        refresh();
        if (!SteamBridge.isOnline()) message.setText(R.string.steam_bridge_offline);
        else if (list == null) message.setText(R.string.crossplay_step_connect);
        ui.postDelayed(this::fromPc, 1000);
    }

    private void session(SteamLogin login) {
        SteamClient client = new SteamClient();
        try {
            CallbackManager manager = new CallbackManager(client);
            SteamUser user = client.getHandler(SteamUser.class);
            SteamFriends steamFriends = client.getHandler(SteamFriends.class);
            boolean[] ended = new boolean[1];   // this thread only
            manager.subscribe(ConnectedCallback.class, cb -> {
                try {
                    // Its own login id: the same one as another session of the app would end that one.
                    user.logOn(login.logOnDetails(client, null, 155));
                } catch (Exception e) {
                    fail(SteamLogin.authError(e));
                    ended[0] = true;
                }
            });
            manager.subscribe(DisconnectedCallback.class, cb -> {
                if (!ended[0]) fail(activity.getString(R.string.steam_friends_disconnected));
                ended[0] = true;
            });
            manager.subscribe(LoggedOnCallback.class, cb -> {
                if (cb.getResult() == EResult.OK) return;
                fail(login.logonRejected(cb.getResult()));
                ended[0] = true;
            });
            manager.subscribe(FriendsListCallback.class, cb -> {
                // Before the request: Steam says what friends are doing only to an account that is online.
                if (!cb.isIncremental()) steamFriends.setPersonaState(EPersonaState.Online);
                List<SteamID> ids = new ArrayList<>();
                for (Friend f : cb.getFriendList())
                    if (f.getRelationship() == EFriendRelationship.Friend && f.getSteamID().isIndividualAccount())
                        ids.add(f.getSteamID());
                if (!ids.isEmpty())
                    steamFriends.requestFriendInfo(ids, EClientPersonaStateFlag.code(EnumSet.of(
                            EClientPersonaStateFlag.Status, EClientPersonaStateFlag.PlayerName,
                            EClientPersonaStateFlag.Presence, EClientPersonaStateFlag.RichPresence)));
                if (!cb.isIncremental()) ui.post(this::refresh);
            });
            manager.subscribe(PersonaStateCallback.class, cb -> {
                if (!steamFriends.isLocalUser(cb.getFriendId())) ui.post(() -> update(cb));
            });
            client.connect();
            while (!closed && !ended[0]) manager.runWaitCallbacks(500L);
        } catch (Throwable t) {
            Log.e(TAG, "Steam friends session failed", t);
            fail(t.getClass().getSimpleName());
        } finally {
            client.disconnect();
        }
    }

    private void fail(String reason) {
        ui.post(() -> {
            friends.clear();
            refresh();
            message.setText(activity.getString(R.string.crossplay_failed, reason));
        });
    }

    /** One friend's news; Steam sends only the parts named in the flags. */
    private void update(PersonaStateCallback cb) {
        Row row = friends.computeIfAbsent(cb.getFriendId().convertToUInt64(), Row::new);
        EnumSet<EClientPersonaStateFlag> has = cb.getStatusFlags();
        if (has.contains(EClientPersonaStateFlag.PlayerName)) row.name = cb.getName();
        if (has.contains(EClientPersonaStateFlag.Status)) row.inGame = cb.getGameAppID() == SteamDownloadSpike.APP_ID;
        if (has.contains(EClientPersonaStateFlag.RichPresence)) {
            row.status = "";
            row.connect = null;
            for (KV kv : cb.getRichPresence()) {
                if ("status".equals(kv.getKey())) row.status = kv.getValue();
                if ("connect".equals(kv.getKey())) row.connect = SteamConnect.address(kv.getValue());
            }
        }
        refresh();
    }

    private void refresh() {
        List<Row> playing = new ArrayList<>();
        for (Row row : friends.values()) if (row.inGame) playing.add(row);
        playing.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        rows.clear();
        rows.addAll(playing);
        message.setText(playing.isEmpty() ? R.string.steam_friends_none : R.string.steam_friends_playing);
    }
}
