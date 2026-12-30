// OxyDroid Steam Bridge: lets the game on the headset or phone use the Steam client of this PC.
//
// The device connects over TCP (Wi-Fi, or a VPN such as Tailscale) and proves it knows the pairing
// code. Lobbies, friends and Steam's P2P connections then run here, through the game's own
// steam_api64.dll and the signed-in Steam client; the other side is app/src/main/cpp/steam_bridge.c.
// Nothing of Steam is changed or copied to the device.
//
// Every frame: u32 length, u8 type, body; little-endian; strings are u16 length + UTF-8. No request
// waits for an answer: the device picks the handles (API calls, sockets, connections) and this side
// maps them to Steam's.
using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using Microsoft.Win32;

static class Native
{
    const string D = "steam_api64";
    const CallingConvention C = CallingConvention.Cdecl;

    [DllImport("kernel32", CharSet = CharSet.Unicode, SetLastError = true)] public static extern IntPtr LoadLibraryW(string path);
    [DllImport("kernel32")] public static extern IntPtr GetStdHandle(int which);
    [DllImport("kernel32")] public static extern bool GetConsoleMode(IntPtr console, out uint mode);
    [DllImport("kernel32")] public static extern bool SetConsoleMode(IntPtr console, uint mode);
    [DllImport("winmm")] public static extern uint timeBeginPeriod(uint ms);

    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_Init();
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_Shutdown();
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_GetHSteamPipe();
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ManualDispatch_Init();
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ManualDispatch_RunFrame(int pipe);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ManualDispatch_GetNextCallback(int pipe, out CallbackMsg msg);
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ManualDispatch_FreeLastCallback(int pipe);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ManualDispatch_GetAPICallResult(int pipe, ulong call, byte[] data, int size, int callback, [MarshalAs(UnmanagedType.I1)] out bool failed);

    [DllImport(D, CallingConvention = C)] public static extern IntPtr SteamAPI_SteamUser_v021();
    [DllImport(D, CallingConvention = C)] public static extern IntPtr SteamAPI_SteamFriends_v017();
    [DllImport(D, CallingConvention = C)] public static extern IntPtr SteamAPI_SteamMatchmaking_v009();
    [DllImport(D, CallingConvention = C)] public static extern IntPtr SteamAPI_SteamNetworkingSockets_SteamAPI_v012();
    [DllImport(D, CallingConvention = C)] public static extern IntPtr SteamAPI_SteamNetworkingUtils_SteamAPI_v004();

    [DllImport(D, CallingConvention = C)] public static extern ulong SteamAPI_ISteamUser_GetSteamID(IntPtr s);

    [DllImport(D, CallingConvention = C)] public static extern IntPtr SteamAPI_ISteamFriends_GetPersonaName(IntPtr s);
    [DllImport(D, CallingConvention = C)] public static extern IntPtr SteamAPI_ISteamFriends_GetFriendPersonaName(IntPtr s, ulong id);
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_ISteamFriends_GetFriendCount(IntPtr s, int flags);
    [DllImport(D, CallingConvention = C)] public static extern ulong SteamAPI_ISteamFriends_GetFriendByIndex(IntPtr s, int i, int flags);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamFriends_GetFriendGamePlayed(IntPtr s, ulong id, out FriendGameInfo info);
    [DllImport(D, CallingConvention = C)] public static extern IntPtr SteamAPI_ISteamFriends_GetFriendRichPresence(IntPtr s, ulong id, byte[] key);
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ISteamFriends_RequestFriendRichPresence(IntPtr s, ulong id);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamFriends_SetRichPresence(IntPtr s, byte[] key, byte[] value);
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ISteamFriends_ClearRichPresence(IntPtr s);

    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ISteamMatchmaking_AddRequestLobbyListStringFilter(IntPtr s, byte[] key, byte[] value, int cmp);
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ISteamMatchmaking_AddRequestLobbyListResultCountFilter(IntPtr s, int max);
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ISteamMatchmaking_AddRequestLobbyListDistanceFilter(IntPtr s, int distance);
    [DllImport(D, CallingConvention = C)] public static extern ulong SteamAPI_ISteamMatchmaking_RequestLobbyList(IntPtr s);
    [DllImport(D, CallingConvention = C)] public static extern ulong SteamAPI_ISteamMatchmaking_GetLobbyByIndex(IntPtr s, int i);
    [DllImport(D, CallingConvention = C)] public static extern ulong SteamAPI_ISteamMatchmaking_CreateLobby(IntPtr s, int type, int max);
    [DllImport(D, CallingConvention = C)] public static extern ulong SteamAPI_ISteamMatchmaking_JoinLobby(IntPtr s, ulong lobby);
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ISteamMatchmaking_LeaveLobby(IntPtr s, ulong lobby);
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_ISteamMatchmaking_GetNumLobbyMembers(IntPtr s, ulong lobby);
    [DllImport(D, CallingConvention = C)] public static extern ulong SteamAPI_ISteamMatchmaking_GetLobbyMemberByIndex(IntPtr s, ulong lobby, int i);
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_ISteamMatchmaking_GetLobbyDataCount(IntPtr s, ulong lobby);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamMatchmaking_GetLobbyDataByIndex(IntPtr s, ulong lobby, int i, byte[] key, int keySize, byte[] value, int valueSize);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamMatchmaking_SetLobbyData(IntPtr s, ulong lobby, byte[] key, byte[] value);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamMatchmaking_RequestLobbyData(IntPtr s, ulong lobby);
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ISteamMatchmaking_SetLobbyGameServer(IntPtr s, ulong lobby, uint ip, ushort port, ulong server);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamMatchmaking_GetLobbyGameServer(IntPtr s, ulong lobby, out uint ip, out ushort port, out ulong server);
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_ISteamMatchmaking_GetLobbyMemberLimit(IntPtr s, ulong lobby);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamMatchmaking_SetLobbyType(IntPtr s, ulong lobby, int type);
    [DllImport(D, CallingConvention = C)] public static extern ulong SteamAPI_ISteamMatchmaking_GetLobbyOwner(IntPtr s, ulong lobby);

    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_ISteamNetworkingUtils_InitRelayNetworkAccess(IntPtr s);
    [DllImport(D, CallingConvention = C)] public static extern uint SteamAPI_ISteamNetworkingSockets_CreateListenSocketP2P(IntPtr s, int port, int n, byte[] options);
    [DllImport(D, CallingConvention = C)] public static extern uint SteamAPI_ISteamNetworkingSockets_ConnectP2P(IntPtr s, byte[] identity, int port, int n, byte[] options);
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_ISteamNetworkingSockets_AcceptConnection(IntPtr s, uint conn);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamNetworkingSockets_CloseConnection(IntPtr s, uint conn, int reason, byte[] debug, [MarshalAs(UnmanagedType.I1)] bool linger);
    [DllImport(D, CallingConvention = C)] [return: MarshalAs(UnmanagedType.I1)] public static extern bool SteamAPI_ISteamNetworkingSockets_CloseListenSocket(IntPtr s, uint socket);
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_ISteamNetworkingSockets_SendMessageToConnection(IntPtr s, uint conn, byte[] data, uint size, int flags, out long number);
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection(IntPtr s, uint conn, [Out] IntPtr[] messages, int max);
    [DllImport(D, CallingConvention = C)] public static extern int SteamAPI_ISteamNetworkingSockets_GetConnectionRealTimeStatus(IntPtr s, uint conn, byte[] status, int lanes, IntPtr laneStatus);
    [DllImport(D, CallingConvention = C)] public static extern void SteamAPI_SteamNetworkingMessage_t_Release(IntPtr message);

    [StructLayout(LayoutKind.Sequential, Pack = 8)] public struct CallbackMsg { public int user, id; public IntPtr data; public int size; }
    [StructLayout(LayoutKind.Sequential, Pack = 8)] public struct FriendGameInfo { public ulong game; public uint ip; public ushort port, query; public ulong lobby; }
}

/// <summary>The body of one frame to the device.</summary>
sealed class Frame : BinaryWriter
{
    public Frame(byte type) : base(new MemoryStream()) { Write(type); }
    public Frame Str(string s)
    {
        byte[] b = Encoding.UTF8.GetBytes(s ?? "");
        int n = Math.Min(b.Length, ushort.MaxValue);
        Write((ushort)n);
        Write(b, 0, n);
        return this;
    }
    public byte[] Bytes() { Flush(); return ((MemoryStream)BaseStream).ToArray(); }
}

/// <summary>One device's session: from the pairing to the end of the connection.</summary>
sealed class Session
{
    const uint App = 457140;   // Oxygen Not Included
    const int FriendsFlag = 4;   // k_EFriendFlagImmediate
    const int MaxFrame = 4 * 1024 * 1024, MaxQueued = 16 * 1024 * 1024;
    const int Reliable = 8, LimitExceeded = 25;

    sealed class Conn
    {
        public uint Steam;
        public readonly Queue<KeyValuePair<int, byte[]>> Unsent = new Queue<KeyValuePair<int, byte[]>>();
    }

    readonly NetworkStream net;
    readonly BlockingCollection<byte[]> inbox = new BlockingCollection<byte[]>();
    long queued;
    volatile bool closed;

    int pipe;
    IntPtr user, friends, lobbies, sockets, utils;
    readonly Dictionary<ulong, ulong> calls = new Dictionary<ulong, ulong>();   // Steam's call -> the device's
    readonly Dictionary<uint, uint> listens = new Dictionary<uint, uint>();     // the device's -> Steam's
    readonly Dictionary<uint, Conn> conns = new Dictionary<uint, Conn>();       // by the device's handle
    readonly Dictionary<uint, uint> connIds = new Dictionary<uint, uint>();     // Steam's -> the device's
    readonly HashSet<ulong> joined = new HashSet<ulong>();
    uint nextIncoming = 0x40000000;

    public Session(NetworkStream stream) { net = stream; }

    public void Run()
    {
        if (!Native.SteamAPI_Init())
        {
            Send(new Frame(0).Str("steam"));
            Program.Log("Steam did not answer. Is Steam running and signed in on this PC, and is Oxygen Not Included in the library?");
            return;
        }
        try
        {
            Native.SteamAPI_ManualDispatch_Init();
            pipe = Native.SteamAPI_GetHSteamPipe();
            user = Native.SteamAPI_SteamUser_v021();
            friends = Native.SteamAPI_SteamFriends_v017();
            lobbies = Native.SteamAPI_SteamMatchmaking_v009();
            sockets = Native.SteamAPI_SteamNetworkingSockets_SteamAPI_v012();
            utils = Native.SteamAPI_SteamNetworkingUtils_SteamAPI_v004();
            Native.SteamAPI_ISteamNetworkingUtils_InitRelayNetworkAccess(utils);

            var hello = new Frame(1);
            hello.Write(Native.SteamAPI_ISteamUser_GetSteamID(user));
            Send(hello.Str(Utf8(Native.SteamAPI_ISteamFriends_GetPersonaName(friends))));
            SendFriends();
            Program.Log("Connected. The game now uses Steam on this PC.");

            new Thread(Read) { IsBackground = true }.Start();
            var clock = Stopwatch.StartNew();
            long nextStatus = 0, nextPing = 0;
            while (!closed)
            {
                byte[] frame;
                int wait = 2;
                while (inbox.TryTake(out frame, wait))
                {
                    Interlocked.Add(ref queued, -frame.Length);
                    Handle(frame);
                    wait = 0;
                }
                Native.SteamAPI_ManualDispatch_RunFrame(pipe);
                Callbacks();
                foreach (var c in conns.ToArray()) { Flush(c.Value); Receive(c.Key, c.Value); }
                if (clock.ElapsedMilliseconds >= nextStatus) { nextStatus = clock.ElapsedMilliseconds + 250; Status(); }
                if (clock.ElapsedMilliseconds >= nextPing) { nextPing = clock.ElapsedMilliseconds + 5000; Send(new Frame(11)); }
            }
        }
        finally
        {
            foreach (var c in conns.Values) Native.SteamAPI_ISteamNetworkingSockets_CloseConnection(sockets, c.Steam, 0, Z("bridge closed"), false);
            foreach (uint l in listens.Values) Native.SteamAPI_ISteamNetworkingSockets_CloseListenSocket(sockets, l);
            foreach (ulong l in joined) Native.SteamAPI_ISteamMatchmaking_LeaveLobby(lobbies, l);
            Native.SteamAPI_ISteamFriends_ClearRichPresence(friends);
            Native.SteamAPI_ManualDispatch_RunFrame(pipe);
            Native.SteamAPI_Shutdown();
        }
    }

    // ---- the device's side ----

    void Read()
    {
        try
        {
            var r = new BinaryReader(net);
            while (!closed)
            {
                int n = r.ReadInt32();
                if (n < 1 || n > MaxFrame) throw new IOException("bad frame");
                byte[] b = r.ReadBytes(n);
                if (b.Length != n) throw new EndOfStreamException();
                // A slow Steam connection holds the device back instead of filling this PC's memory.
                while (Interlocked.Read(ref queued) > MaxQueued && !closed) Thread.Sleep(2);
                Interlocked.Add(ref queued, n);
                inbox.Add(b);
            }
        }
        catch (IOException) { }
        catch (ObjectDisposedException) { }
        closed = true;
    }

    void Send(Frame f)
    {
        byte[] body = f.Bytes();
        var all = new byte[4 + body.Length];
        BitConverter.GetBytes(body.Length).CopyTo(all, 0);
        body.CopyTo(all, 4);
        net.Write(all, 0, all.Length);
    }

    static string Utf8(IntPtr p)
    {
        if (p == IntPtr.Zero) return "";
        int n = 0;
        while (Marshal.ReadByte(p, n) != 0) n++;
        var b = new byte[n];
        Marshal.Copy(p, b, 0, n);
        return Encoding.UTF8.GetString(b);
    }

    static byte[] Z(string s) { return Encoding.UTF8.GetBytes(s + "\0"); }
    static byte[] Str(BinaryReader r) { byte[] b = r.ReadBytes(r.ReadUInt16()); Array.Resize(ref b, b.Length + 1); return b; }

    void Handle(byte[] frame)
    {
        var r = new BinaryReader(new MemoryStream(frame));
        switch (r.ReadByte())
        {
            case 1: Native.SteamAPI_ISteamMatchmaking_AddRequestLobbyListStringFilter(lobbies, Str(r), Str(r), r.ReadInt32()); break;
            case 2: Native.SteamAPI_ISteamMatchmaking_AddRequestLobbyListResultCountFilter(lobbies, r.ReadInt32()); break;
            case 3: { ulong id = r.ReadUInt64(); calls[Native.SteamAPI_ISteamMatchmaking_RequestLobbyList(lobbies)] = id; break; }
            case 4: { ulong id = r.ReadUInt64(); calls[Native.SteamAPI_ISteamMatchmaking_CreateLobby(lobbies, r.ReadInt32(), r.ReadInt32())] = id; break; }
            case 5: { ulong id = r.ReadUInt64(); calls[Native.SteamAPI_ISteamMatchmaking_JoinLobby(lobbies, r.ReadUInt64())] = id; break; }
            case 6: { ulong l = r.ReadUInt64(); joined.Remove(l); Native.SteamAPI_ISteamMatchmaking_LeaveLobby(lobbies, l); break; }
            case 7: { ulong l = r.ReadUInt64(); Native.SteamAPI_ISteamMatchmaking_SetLobbyData(lobbies, l, Str(r), Str(r)); break; }
            case 8: Native.SteamAPI_ISteamMatchmaking_RequestLobbyData(lobbies, r.ReadUInt64()); break;
            case 9: { ulong l = r.ReadUInt64(); Native.SteamAPI_ISteamMatchmaking_SetLobbyType(lobbies, l, r.ReadInt32()); break; }
            case 10: { ulong l = r.ReadUInt64(); Native.SteamAPI_ISteamMatchmaking_SetLobbyGameServer(lobbies, l, r.ReadUInt32(), r.ReadUInt16(), r.ReadUInt64()); break; }
            case 11: Native.SteamAPI_ISteamFriends_SetRichPresence(friends, Str(r), Str(r)); break;
            case 12: Native.SteamAPI_ISteamFriends_ClearRichPresence(friends); break;
            case 13: SendPlaying(); break;
            case 14:
            {
                uint id = r.ReadUInt32();
                int port = r.ReadInt32(), n = r.ReadInt32();
                listens[id] = Native.SteamAPI_ISteamNetworkingSockets_CreateListenSocketP2P(sockets, port, n, r.ReadBytes(16 * n));
                break;
            }
            case 15:
            {
                uint id = r.ReadUInt32();
                byte[] identity = r.ReadBytes(136);
                int port = r.ReadInt32(), n = r.ReadInt32();
                uint c = Native.SteamAPI_ISteamNetworkingSockets_ConnectP2P(sockets, identity, port, n, r.ReadBytes(16 * n));
                if (c == 0) { SendClosed(id, identity); break; }
                Add(id, c);
                break;
            }
            case 16: { Conn c; if (conns.TryGetValue(r.ReadUInt32(), out c)) Native.SteamAPI_ISteamNetworkingSockets_AcceptConnection(sockets, c.Steam); break; }
            case 17:
            {
                uint id = r.ReadUInt32();
                int reason = r.ReadInt32();
                byte[] debug = Str(r);
                Conn c;
                if (!conns.TryGetValue(id, out c)) break;
                Flush(c);
                Native.SteamAPI_ISteamNetworkingSockets_CloseConnection(sockets, c.Steam, reason, debug, r.ReadBoolean());
                conns.Remove(id);
                connIds.Remove(c.Steam);
                break;
            }
            case 18: { uint id = r.ReadUInt32(), s; if (listens.TryGetValue(id, out s)) { listens.Remove(id); Native.SteamAPI_ISteamNetworkingSockets_CloseListenSocket(sockets, s); } break; }
            case 19:
            {
                Conn c;
                if (!conns.TryGetValue(r.ReadUInt32(), out c)) break;
                int flags = r.ReadInt32();
                c.Unsent.Enqueue(new KeyValuePair<int, byte[]>(flags, r.ReadBytes(frame.Length - 9)));
                Flush(c);
                break;
            }
        }
    }

    // ---- connections ----

    void Add(uint id, uint steam)
    {
        conns[id] = new Conn { Steam = steam };
        connIds[steam] = id;
    }

    /// <summary>Sends what waits, in order; Steam's full send buffer keeps reliable messages for later.</summary>
    void Flush(Conn c)
    {
        while (c.Unsent.Count > 0)
        {
            var m = c.Unsent.Peek();
            long number;
            int result = Native.SteamAPI_ISteamNetworkingSockets_SendMessageToConnection(sockets, c.Steam, m.Value, (uint)m.Value.Length, m.Key, out number);
            if (result == LimitExceeded && (m.Key & Reliable) != 0) return;
            c.Unsent.Dequeue();
        }
    }

    readonly IntPtr[] batch = new IntPtr[64];

    void Receive(uint id, Conn c)
    {
        int n;
        do
        {
            n = Native.SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection(sockets, c.Steam, batch, batch.Length);
            for (int i = 0; i < n; i++)
            {
                // SteamNetworkingMessage_t, the same layout on both sides: the device gets the fixed
                // part and the data, and puts its own pointers in.
                var head = new byte[216];
                Marshal.Copy(batch[i], head, 0, head.Length);
                var data = new byte[BitConverter.ToInt32(head, 8)];
                Marshal.Copy(Marshal.ReadIntPtr(batch[i]), data, 0, data.Length);
                Native.SteamAPI_SteamNetworkingMessage_t_Release(batch[i]);
                var f = new Frame(8);
                f.Write(id);
                f.Write(head);
                f.Write(data);
                Send(f);
            }
        } while (n == batch.Length);
    }

    void Status()
    {
        foreach (var c in conns)
        {
            var status = new byte[120];
            if (Native.SteamAPI_ISteamNetworkingSockets_GetConnectionRealTimeStatus(sockets, c.Value.Steam, status, 0, IntPtr.Zero) != 1) continue;
            var f = new Frame(9);
            f.Write(c.Key);
            f.Write(status);
            Send(f);
        }
    }

    /// <summary>A connection Steam refused to start: the device hears it as a failed one.</summary>
    void SendClosed(uint id, byte[] identity)
    {
        var data = new byte[704];
        BitConverter.GetBytes(id).CopyTo(data, 0);
        identity.CopyTo(data, 4);
        BitConverter.GetBytes(5).CopyTo(data, 4 + 176);   // ProblemDetectedLocally
        SendCallback(1221, data);
    }

    // ---- Steam's side ----

    void Callbacks()
    {
        Native.CallbackMsg m;
        while (Native.SteamAPI_ManualDispatch_GetNextCallback(pipe, out m))
        {
            try
            {
                var data = new byte[m.size];
                Marshal.Copy(m.data, data, 0, m.size);
                if (m.id == 703) CallResult(data); else Callback(m.id, data);
            }
            finally { Native.SteamAPI_ManualDispatch_FreeLastCallback(pipe); }
        }
    }

    void CallResult(byte[] completed)
    {
        ulong call = BitConverter.ToUInt64(completed, 0), id;
        int callback = BitConverter.ToInt32(completed, 8), size = BitConverter.ToInt32(completed, 12);
        if (!calls.TryGetValue(call, out id)) return;
        calls.Remove(call);
        var data = new byte[size];
        bool failed;
        if (!Native.SteamAPI_ManualDispatch_GetAPICallResult(pipe, call, data, size, callback, out failed)) failed = true;
        if (!failed && callback == 510)
        {
            int n = BitConverter.ToInt32(data, 0);
            var list = new Frame(5);
            list.Write(n);
            for (int i = 0; i < n; i++)
            {
                ulong l = Native.SteamAPI_ISteamMatchmaking_GetLobbyByIndex(lobbies, i);
                SendLobby(l);
                list.Write(l);
            }
            Send(list);
        }
        if (!failed) Entered(callback, data);
        var f = new Frame(3);
        f.Write(id);
        f.Write(callback);
        f.Write(failed);
        f.Write(Pack4(callback, data));
        Send(f);
    }

    /// <summary>A lobby this account is now in: its data goes ahead of the news.</summary>
    void Entered(int callback, byte[] data)
    {
        ulong l;
        if (callback == 504 && BitConverter.ToInt32(data, 16) == 1) l = BitConverter.ToUInt64(data, 0);
        else if (callback == 513 && BitConverter.ToInt32(data, 0) == 1) l = BitConverter.ToUInt64(data, 8);
        else return;
        joined.Add(l);
        SendLobby(l);
    }

    void Callback(int id, byte[] data)
    {
        switch (id)
        {
            case 304: SendName(BitConverter.ToUInt64(data, 0)); break;                 // PersonaStateChange_t
            case 333: case 336: case 337: case 503: case 507: case 1281: break;
            case 504: case 513: Entered(id, data); break;                              // LobbyEnter_t, LobbyCreated_t
            case 505: case 506: case 509: SendLobby(BitConverter.ToUInt64(data, 0)); break;   // data, members, server
            case 1221:                                                                 // SteamNetConnectionStatusChangedCallback_t
            {
                uint steam = BitConverter.ToUInt32(data, 0), listen = BitConverter.ToUInt32(data, 8 + 144), known;
                if (!connIds.TryGetValue(steam, out known))
                {
                    // Not ours any more (closed by the device), or a new one on a listen socket.
                    if (listen == 0 || BitConverter.ToInt32(data, 8 + 176) != 1) return;
                    Add(known = nextIncoming++, steam);
                }
                BitConverter.GetBytes(known).CopyTo(data, 0);
                BitConverter.GetBytes(listens.FirstOrDefault(x => x.Value == listen).Key).CopyTo(data, 8 + 144);
                break;
            }
            default: return;
        }
        SendCallback(id, Pack4(id, data));
    }

    void SendCallback(int id, byte[] data)
    {
        var f = new Frame(2);
        f.Write(id);
        f.Write(data);
        Send(f);
    }

    /// <summary>
    /// The game on the device is the Linux build, whose Steam structs are packed to 4 bytes; Windows
    /// packs them to 8. Only these differ.
    /// </summary>
    internal static byte[] Pack4(int id, byte[] d)
    {
        switch (id)
        {
            case 304: return d.Take(12).ToArray();
            case 504: return d.Take(20).ToArray();
            case 505: return d.Take(20).ToArray();
            case 506: return d.Take(28).ToArray();
            case 513: return d.Take(4).Concat(d.Skip(8)).ToArray();
            case 1221: return d.Length == 712 ? d.Take(4).Concat(d.Skip(8).Take(700)).ToArray() : d;
            default: return d;
        }
    }

    // ---- lobbies and friends ----

    void SendLobby(ulong l)
    {
        uint ip; ushort port; ulong server;
        Native.SteamAPI_ISteamMatchmaking_GetLobbyGameServer(lobbies, l, out ip, out port, out server);
        int members = Native.SteamAPI_ISteamMatchmaking_GetNumLobbyMembers(lobbies, l);
        var f = new Frame(4);
        f.Write(l);
        f.Write(Native.SteamAPI_ISteamMatchmaking_GetLobbyOwner(lobbies, l));
        f.Write(Native.SteamAPI_ISteamMatchmaking_GetLobbyMemberLimit(lobbies, l));
        f.Write(server);
        f.Write(ip);
        f.Write(port);
        // Outside the lobby Steam tells how many are in it, not who.
        f.Write(members);
        for (int i = 0; i < members; i++)
        {
            ulong m = Native.SteamAPI_ISteamMatchmaking_GetLobbyMemberByIndex(lobbies, l, i);
            if (m != 0) SendName(m);
            f.Write(m);
        }
        int n = Native.SteamAPI_ISteamMatchmaking_GetLobbyDataCount(lobbies, l);
        f.Write(n);
        var key = new byte[256];
        var value = new byte[8192];
        for (int i = 0; i < n; i++)
        {
            Array.Clear(key, 0, key.Length);
            Array.Clear(value, 0, value.Length);
            Native.SteamAPI_ISteamMatchmaking_GetLobbyDataByIndex(lobbies, l, i, key, key.Length, value, value.Length);
            f.Str(Text(key)).Str(Text(value));
        }
        Send(f);
    }

    static string Text(byte[] b) { int n = Array.IndexOf(b, (byte)0); return Encoding.UTF8.GetString(b, 0, n < 0 ? b.Length : n); }

    void SendName(ulong id)
    {
        var f = new Frame(10);
        f.Write(id);
        Send(f.Str(Utf8(Native.SteamAPI_ISteamFriends_GetFriendPersonaName(friends, id))));
    }

    IEnumerable<ulong> Friends()
    {
        int n = Native.SteamAPI_ISteamFriends_GetFriendCount(friends, FriendsFlag);
        for (int i = 0; i < n; i++) yield return Native.SteamAPI_ISteamFriends_GetFriendByIndex(friends, i, FriendsFlag);
    }

    void SendFriends()
    {
        ulong[] ids = Friends().ToArray();
        foreach (ulong id in ids) SendName(id);
        var f = new Frame(6);
        f.Write(ids.Length);
        foreach (ulong id in ids) f.Write(id);
        Send(f);
    }

    /// <summary>The friends who are in the game now, for the friends window.</summary>
    void SendPlaying()
    {
        var rows = new List<string[]>();
        foreach (ulong id in Friends())
        {
            Native.FriendGameInfo g;
            if (!Native.SteamAPI_ISteamFriends_GetFriendGamePlayed(friends, id, out g) || (g.game & 0xFFFFFF) != App) continue;
            Native.SteamAPI_ISteamFriends_RequestFriendRichPresence(friends, id);
            string connect = Utf8(Native.SteamAPI_ISteamFriends_GetFriendRichPresence(friends, id, Z("connect")));
            if (g.lobby != 0) connect = "+connect_lobby " + g.lobby;
            rows.Add(new[] { id.ToString(), Utf8(Native.SteamAPI_ISteamFriends_GetFriendPersonaName(friends, id)),
                Utf8(Native.SteamAPI_ISteamFriends_GetFriendRichPresence(friends, id, Z("status"))), connect });
        }
        var f = new Frame(7);
        f.Write(rows.Count * 4);
        foreach (var row in rows) foreach (string s in row) f.Str(s);
        Send(f);
    }
}

static class Program
{
    public const int Port = 27457;
    const string Letters = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";   // no I, O, 0, 1

    public static void Log(string s) { Console.WriteLine(DateTime.Now.ToString("HH:mm:ss") + "  " + s); }

    static int Main(string[] args)
    {
        try
        {
            if (args.Length > 0 && args[0] == "--session") return Serve(Code());
            Console.Title = "OxyDroid Steam Bridge";
            // A click into the window would select text, and Windows stops the program while text is selected.
            IntPtr input = Native.GetStdHandle(-10);
            uint mode;
            if (Native.GetConsoleMode(input, out mode)) Native.SetConsoleMode(input, (mode & ~0x40u) | 0x80);   // no quick edit
            string code = Code();
            FindSteamApi();   // says what is missing before anything is started
            Console.WriteLine("OxyDroid Steam Bridge");
            Console.WriteLine();
            Console.WriteLine("Enter this in OxyDroid (side menu > Steam and multiplayer > Steam on your PC):");
            Console.WriteLine("  Address: " + string.Join("  or  ", Addresses()));
            Console.WriteLine("  Code:    " + code);
            Console.WriteLine();
            Console.WriteLine("Keep this window open and Steam running while you play. Close it to stop.");
            Console.WriteLine();
            // One process per session: Steam shows the game as running until the process ends.
            while (true)
            {
                var p = Process.Start(new ProcessStartInfo(Process.GetCurrentProcess().MainModule.FileName, "--session") { UseShellExecute = false });
                p.WaitForExit();
                if (p.ExitCode == 2) { Console.ReadLine(); return 2; }
                Thread.Sleep(300);
            }
        }
        catch (Exception e)
        {
            Console.WriteLine(e.Message);
            if (args.Length == 0) Console.ReadLine();
            return 1;
        }
    }

    /// <summary>Waits for a device with the right code, then serves it until it leaves.</summary>
    static int Serve(string code)
    {
        Environment.SetEnvironmentVariable("SteamAppId", "457140");
        Environment.SetEnvironmentVariable("SteamGameId", "457140");
        if (Native.LoadLibraryW(FindSteamApi()) == IntPtr.Zero) throw new Exception("steam_api64.dll could not be loaded.");
        Native.timeBeginPeriod(1);
        var listener = new TcpListener(IPAddress.Any, Port);
        try { listener.Start(); }
        catch (SocketException) { Console.WriteLine("Port " + Port + " is in use. Is the bridge already running?"); return 2; }
        while (true)
        {
            using (var client = listener.AcceptTcpClient())
            {
                try
                {
                    client.NoDelay = true;
                    client.ReceiveTimeout = 5000;
                    client.SendTimeout = 15000;
                    var net = client.GetStream();
                    if (!Pair(net, code))
                    {
                        Log("A device tried to connect with the wrong code.");
                        Thread.Sleep(1000);
                        continue;
                    }
                    listener.Stop();
                    client.ReceiveTimeout = 20000;   // the device answers a ping every 5 seconds
                    new Session(net).Run();
                }
                catch (IOException) { }
                if (listener.Server.IsBound) continue;   // never got as far as a session
                Log("Disconnected.");
                return 0;
            }
        }
    }

    /// <summary>Both sides prove they know the code without sending it.</summary>
    static bool Pair(NetworkStream net, string code)
    {
        var nonce = new byte[16];
        using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(nonce);
        net.Write(Encoding.ASCII.GetBytes("OXB1"), 0, 4);
        net.Write(nonce, 0, 16);
        byte[] answer = new BinaryReader(net).ReadBytes(48);
        if (answer.Length != 48) return false;
        byte[] both = nonce.Concat(answer.Take(16)).ToArray();
        byte[] expected = Mac(code, 'C', both);
        int diff = 0;
        for (int i = 0; i < 32; i++) diff |= expected[i] ^ answer[16 + i];
        if (diff != 0) return false;
        net.Write(Mac(code, 'S', both), 0, 32);
        return true;
    }

    static byte[] Mac(string code, char side, byte[] nonces)
    {
        using (var h = new HMACSHA256(Encoding.ASCII.GetBytes(code)))
            return h.ComputeHash(new[] { (byte)side }.Concat(nonces).ToArray());
    }

    static string Code()
    {
        string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "OxyDroidSteamBridge");
        string file = Path.Combine(dir, "code.txt");
        if (File.Exists(file)) { string old = File.ReadAllText(file).Trim(); if (old.Length == 12) return old; }
        var b = new byte[12];
        using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(b);
        string code = new string(b.Select(x => Letters[x % 32]).ToArray());
        Directory.CreateDirectory(dir);
        File.WriteAllText(file, code);
        return code;
    }

    static IEnumerable<string> Addresses()
    {
        return NetworkInterface.GetAllNetworkInterfaces()
            .Where(n => n.OperationalStatus == OperationalStatus.Up && n.NetworkInterfaceType != NetworkInterfaceType.Loopback)
            .SelectMany(n => n.GetIPProperties().UnicastAddresses)
            .Select(a => a.Address)
            .Where(a => a.AddressFamily == AddressFamily.InterNetwork && !a.ToString().StartsWith("169.254."))
            .Select(a => a.ToString());
    }

    static string FindSteamApi()
    {
        var steam = Registry.GetValue(@"HKEY_CURRENT_USER\Software\Valve\Steam", "SteamPath", null) as string;
        if (steam == null) throw new Exception("Steam is not installed on this PC.");
        var libraries = new List<string> { steam };
        string vdf = Path.Combine(steam, "steamapps", "libraryfolders.vdf");
        if (File.Exists(vdf))
            foreach (Match m in Regex.Matches(File.ReadAllText(vdf), "\"path\"\\s+\"([^\"]+)\""))
                libraries.Add(m.Groups[1].Value.Replace(@"\\", @"\"));
        foreach (string l in libraries)
        {
            string dll = Path.Combine(l, @"steamapps\common\OxygenNotIncluded\OxygenNotIncluded_Data\Plugins\x86_64\steam_api64.dll");
            if (File.Exists(dll)) return dll;
        }
        throw new Exception("Oxygen Not Included is not installed on this PC. Install it in Steam (it does not have to run).");
    }
}
