/* The device's side of the Steam bridge: ISteamMatchmaking, ISteamNetworkingSockets and the friend
 * names of the libsteam_api stand-in, answered by the Steam client of the player's PC
 * (tools/steam-bridge/SteamBridge.cs, which also describes the frames).
 *
 * The game never waits for the network. The PC sends lobbies, names, messages and connection states
 * by itself and they are kept here; what the game asks for is answered from that. Handles the game
 * gets at once (calls, sockets, connections) are made up here and mapped to Steam's on the PC.
 * SteamBridge.java connects, pairs and runs the reader on a thread of its own. */
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#include "steam_bridge.h"

#define API __attribute__((visibility("default")))
#define MAX_FRAME (4 * 1024 * 1024)
#define MAX_LOBBIES 512
#define INFO_SIZE 696             /* SteamNetConnectionInfo_t */
#define STATUS_SIZE 120           /* SteamNetConnectionRealTimeStatus_t */
#define MESSAGE_SIZE 216          /* SteamNetworkingMessage_t */
#define IDENTITY_SIZE 136         /* SteamNetworkingIdentity */
#define INFO_STATE 176            /* offsets in SteamNetConnectionInfo_t */
#define INFO_END_REASON 180
#define STATUS_CHANGED 1221       /* SteamNetConnectionStatusChangedCallback_t, packed to 4 bytes: */
#define STATUS_CHANGED_SIZE 704   /* connection, info, old state */
#define CALL_COMPLETED 703        /* SteamAPICallCompleted_t */
#define RELAY_STATUS 1281         /* SteamRelayNetworkStatus_t */
#define RESULT_OK 1
#define RESULT_NO_CONNECTION 3
#define RESULT_INVALID_PARAM 8
#define PROBLEM_DETECTED_LOCALLY 5

/* A received block in a list: a callback, call result, lobby, name or message. */
typedef struct Item {
    struct Item* next;
    uint64_t key;                 /* callback id, call, lobby, SteamID or connection */
    int32_t id, size;             /* call results: callback id; the data's size */
    uint8_t failed;
    uint8_t* data;                /* in the same allocation, 8-aligned */
} Item;
typedef struct { Item* first; Item* last; } List;

typedef struct Conn {
    struct Conn* next;
    uint32_t handle, group;
    uint8_t info[INFO_SIZE], status[STATUS_SIZE];
    uint8_t has_status;
} Conn;

/* state: everything below; writing: the socket's outgoing side. Never the first while holding the second. */
static pthread_mutex_t state = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t writing = PTHREAD_MUTEX_INITIALIZER;
static int sock = -1;
static volatile int expected;     /* SteamBridge.java is connecting */
static volatile int online;
static int started_without;      /* the game began before a PC answered: its account stays the stand-in's */
static uint64_t steam_id;
static char persona[256];
static List callbacks, results, lobbies, names, messages;
static Conn* conns;
static uint64_t* friend_ids;
static int friend_count;
static uint64_t* found;           /* the last lobby list */
static int found_count;
static uint8_t* playing;          /* friends in the game: count, strings */
static int playing_size;
static uint8_t relay_status[272];
static uint64_t next_call = 0x4F58000000000001ULL;
static uint32_t next_handle = 1;

/* ---- lists ---- */

static Item* add(List* l, uint64_t key, const void* data, int32_t size)
{
    Item* it = calloc(1, sizeof(Item) + 8 + (size_t)size);
    if (!it) return NULL;
    it->key = key;
    it->size = size;
    it->data = (uint8_t*)(((uintptr_t)(it + 1) + 7) & ~(uintptr_t)7);
    memcpy(it->data, data, (size_t)size);
    if (l->last) l->last->next = it; else l->first = it;
    l->last = it;
    return it;
}

static Item* find(const List* l, uint64_t key)
{
    for (Item* it = l->first; it; it = it->next)
        if (it->key == key) return it;
    return NULL;
}

/* Takes one item out of the list; the caller frees it. */
static Item* take(List* l, Item* which)
{
    Item* before = NULL;
    for (Item* it = l->first; it; before = it, it = it->next) {
        if (it != which) continue;
        if (before) before->next = it->next; else l->first = it->next;
        if (l->last == it) l->last = before;
        return it;
    }
    return NULL;
}

static void clear(List* l)
{
    while (l->first) free(take(l, l->first));
}

static Conn* conn(uint32_t handle, int create)
{
    for (Conn* c = conns; c; c = c->next)
        if (c->handle == handle) return c;
    if (!create || !handle) return NULL;
    Conn* c = calloc(1, sizeof(Conn));
    if (!c) return NULL;
    c->handle = handle;
    c->next = conns;
    conns = c;
    return c;
}

/* ---- frames to the PC ---- */

typedef struct { uint8_t* data; size_t size, room; } Out;

static void put(Out* o, const void* data, size_t size)
{
    if (o->size + size > o->room) {
        size_t room = (o->size + size) * 2 + 64;
        uint8_t* bigger = realloc(o->data, room);
        if (!bigger) { free(o->data); o->data = NULL; o->size = 0; o->room = 0; return; }
        o->data = bigger;
        o->room = room;
    }
    memcpy(o->data + o->size, data, size);
    o->size += size;
}

static Out frame(uint8_t type)
{
    Out o = {0};
    uint32_t length = 0;
    put(&o, &length, 4);
    put(&o, &type, 1);
    return o;
}

static void put32(Out* o, uint32_t v) { put(o, &v, 4); }
static void put64(Out* o, uint64_t v) { put(o, &v, 8); }

static void put_text(Out* o, const char* s)
{
    size_t n = s ? strlen(s) : 0;
    uint16_t size = (uint16_t)(n > 0xFFFF ? 0xFFFF : n);
    put(o, &size, 2);
    put(o, s ? s : "", size);
}

static int send_frame(Out* o)
{
    int ok = 0;
    if (o->data) {
        uint32_t length = (uint32_t)(o->size - 4);
        memcpy(o->data, &length, 4);
        pthread_mutex_lock(&writing);
        size_t sent = 0;
        while (sock >= 0 && sent < o->size) {
            ssize_t n = send(sock, (const void*)(o->data + sent), o->size - sent, MSG_NOSIGNAL);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) { shutdown(sock, SHUT_RDWR); break; }   /* half a frame is out: the reader ends the session */
            sent += (size_t)n;
        }
        ok = sent == o->size;
        pthread_mutex_unlock(&writing);
    }
    free(o->data);
    o->data = NULL;
    return ok;
}

/* ---- frames from the PC ---- */

typedef struct { const uint8_t* p; const uint8_t* end; int bad; } In;

static void get(In* in, void* out, size_t size)
{
    if ((size_t)(in->end - in->p) < size) { in->bad = 1; memset(out, 0, size); return; }
    memcpy(out, in->p, size);
    in->p += size;
}

static uint32_t get32(In* in) { uint32_t v; get(in, &v, 4); return v; }
static uint64_t get64(In* in) { uint64_t v; get(in, &v, 8); return v; }

static uint64_t* get_ids(In* in, int* count)
{
    uint32_t n = get32(in);
    *count = 0;
    if ((size_t)(in->end - in->p) / 8 < n) { in->bad = 1; return NULL; }
    uint64_t* ids = malloc((size_t)n * 8 + 1);
    if (!ids) return NULL;
    get(in, ids, (size_t)n * 8);
    *count = (int)n;
    return ids;
}

/* In a lobby's block, after the id: owner, member limit, game server (id, address, port), members, data. */
#define LOBBY_OWNER 8
#define LOBBY_LIMIT 16
#define LOBBY_SERVER 20
#define LOBBY_MEMBERS 34

static int lobby_ok(const uint8_t* data, int32_t size)
{
    if (size < LOBBY_MEMBERS + 4) return 0;
    In in = { data + LOBBY_MEMBERS, data + size, 0 };
    uint32_t members = get32(&in);
    if ((size_t)(in.end - in.p) / 8 < members) return 0;
    in.p += (size_t)members * 8;
    uint32_t pairs = get32(&in);
    for (uint32_t i = 0; i < pairs && !in.bad; i++)
        for (int k = 0; k < 2; k++) {
            uint16_t n;
            get(&in, &n, 2);
            if (in.end - in.p < n) return 0;
            in.p += n;
        }
    return !in.bad;
}

/* 0 ends the session. */
static int handle(uint8_t type, const uint8_t* data, int32_t size)
{
    In in = { data, data + size, 0 };
    switch (type) {
        case 1: {                                  /* the account */
            uint64_t id = get64(&in);
            if (in.bad || started_without || (steam_id && steam_id != id)) return 0;
            steam_id = id;
            uint16_t n;
            get(&in, &n, 2);
            if (n >= sizeof(persona)) n = sizeof(persona) - 1;
            memset(persona, 0, sizeof(persona));
            get(&in, persona, n);
            online = !in.bad;
            break;
        }
        case 2: {                                  /* a callback */
            int32_t id = (int32_t)get32(&in);
            int32_t n = (int32_t)(in.end - in.p);
            if (in.bad) break;
            if (id == STATUS_CHANGED && n == STATUS_CHANGED_SIZE) {
                uint32_t h;
                memcpy(&h, in.p, 4);
                int32_t now;
                memcpy(&now, in.p + 4 + INFO_STATE, 4);
                Conn* c = conn(h, now == 1);          /* 1 = a new one wants in */
                if (!c) break;                        /* closed here meanwhile */
                memcpy(c->info, in.p + 4, INFO_SIZE);
            }
            if (id == RELAY_STATUS && n == (int32_t)sizeof(relay_status)) memcpy(relay_status, in.p, (size_t)n);
            add(&callbacks, (uint64_t)id, in.p, n);
            break;
        }
        case 3: {                                  /* the answer of a call */
            uint64_t call = get64(&in);
            int32_t id = (int32_t)get32(&in);
            uint8_t failed;
            get(&in, &failed, 1);
            if (in.bad) break;
            Item* it = add(&results, call, in.p, (int32_t)(in.end - in.p));
            if (!it) break;
            it->id = id;
            it->failed = failed;
            struct { uint64_t call; int32_t id, size; } done = { call, id, it->size };
            add(&callbacks, CALL_COMPLETED, &done, sizeof(done));
            break;
        }
        case 4: {                                  /* a lobby */
            if (!lobby_ok(data, size)) break;
            uint64_t id = get64(&in);
            free(take(&lobbies, find(&lobbies, id)));
            add(&lobbies, id, data, size);
            int n = 0;
            for (Item* it = lobbies.first; it; it = it->next) n++;
            if (n > MAX_LOBBIES) free(take(&lobbies, lobbies.first));
            break;
        }
        case 5: free(found); found = get_ids(&in, &found_count); break;
        case 6: free(friend_ids); friend_ids = get_ids(&in, &friend_count); break;
        case 7: {
            uint8_t* copy = malloc((size_t)size + 1);
            if (!copy) break;
            memcpy(copy, data, (size_t)size);
            free(playing);
            playing = copy;
            playing_size = size;
            break;
        }
        case 8: {                                  /* a message: connection, SteamNetworkingMessage_t, data */
            uint32_t h = get32(&in);
            if (in.end - in.p < MESSAGE_SIZE || !conn(h, 0)) break;
            Item* it = add(&messages, h, in.p, (int32_t)(in.end - in.p));
            if (!it) break;
            void* body = it->data + MESSAGE_SIZE;
            int32_t n = it->size - MESSAGE_SIZE;
            memcpy(it->data, &body, 8);
            memcpy(it->data + 8, &n, 4);
            memcpy(it->data + 12, &h, 4);
            memset(it->data + 176, 0, 16);         /* the PC's function pointers */
            break;
        }
        case 9: {
            Conn* c = conn(get32(&in), 0);
            if (!c || in.end - in.p < STATUS_SIZE) break;
            get(&in, c->status, STATUS_SIZE);
            c->has_status = 1;
            break;
        }
        case 10: {                                 /* a player's name */
            uint64_t id = get64(&in);
            uint16_t n;
            get(&in, &n, 2);
            if (in.bad || in.end - in.p < n) break;
            free(take(&names, find(&names, id)));
            Item* it = add(&names, id, in.p - 2, n + 2);   /* two bytes more, for the 0 at the end */
            if (!it) break;
            memmove(it->data, it->data + 2, n);
            it->data[n] = 0;
            break;
        }
        default: break;
    }
    return 1;
}

static int read_all(int fd, void* out, size_t size)
{
    uint8_t* p = out;
    while (size) {
        ssize_t n = recv(fd, (void*)p, size, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return 0;
        p += n;
        size -= (size_t)n;
    }
    return 1;
}

/* The PC is gone: every open connection fails, as when Steam loses it. */
static void offline(void)
{
    pthread_mutex_lock(&state);
    online = 0;
    for (Conn* c = conns; c; c = c->next) {
        uint8_t event[STATUS_CHANGED_SIZE];
        int32_t now = PROBLEM_DETECTED_LOCALLY, reason = 4001;   /* k_ESteamNetConnectionEnd_Remote_Timeout */
        memcpy(event, &c->handle, 4);
        memcpy(event + 4 + INFO_SIZE, c->info + INFO_STATE, 4);
        memcpy(c->info + INFO_STATE, &now, 4);
        memcpy(c->info + INFO_END_REASON, &reason, 4);
        memcpy(event + 4, c->info, INFO_SIZE);
        c->has_status = 0;
        add(&callbacks, STATUS_CHANGED, event, sizeof(event));
    }
    clear(&lobbies);
    found_count = 0;
    playing_size = 0;
    memset(relay_status, 0, sizeof(relay_status));
    pthread_mutex_unlock(&state);
}

/* ---- SteamBridge.java ---- */

JNIEXPORT void JNICALL Java_com_oxydroid_SteamBridge_nativeExpect(JNIEnv* env, jclass cls, jboolean on)
{
    (void)env; (void)cls;
    expected = on;
}

/* Serves one paired connection until it ends, and closes it; false when the PC's Steam was never ready. */
JNIEXPORT jboolean JNICALL Java_com_oxydroid_SteamBridge_nativeRun(JNIEnv* env, jclass cls, jint fd)
{
    (void)env; (void)cls;
    int ready = 0;
    struct timeval in = { 20, 0 }, out = { 10, 0 };   /* the PC pings every 5 seconds */
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) & ~O_NONBLOCK);
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, (const void*)&in, sizeof(in));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, (const void*)&out, sizeof(out));
    pthread_mutex_lock(&writing);
    sock = fd;
    pthread_mutex_unlock(&writing);
    for (;;) {
        uint32_t size;
        if (!read_all(fd, &size, 4) || size < 1 || size > MAX_FRAME) break;
        uint8_t* body = malloc(size);
        if (!body) break;
        if (!read_all(fd, body, size)) { free(body); break; }
        if (body[0] == 11) {                          /* ping */
            Out o = frame(20);
            send_frame(&o);
        } else {
            pthread_mutex_lock(&state);
            int go_on = handle(body[0], body + 1, (int32_t)size - 1);
            pthread_mutex_unlock(&state);
            if (!go_on) { free(body); break; }
            ready |= online;
        }
        free(body);
    }
    pthread_mutex_lock(&writing);
    sock = -1;
    close(fd);
    pthread_mutex_unlock(&writing);
    offline();
    return (jboolean)ready;
}

JNIEXPORT jboolean JNICALL Java_com_oxydroid_SteamBridge_isOnline(JNIEnv* env, jclass cls)
{
    (void)env; (void)cls;
    return (jboolean)online;
}

/* The friends in the game as the PC last sent them (u32 count, strings), or null; asks for fresh ones. */
JNIEXPORT jbyteArray JNICALL Java_com_oxydroid_SteamBridge_nativeFriends(JNIEnv* env, jclass cls)
{
    (void)cls;
    Out o = frame(13);
    send_frame(&o);
    jbyteArray out = NULL;
    pthread_mutex_lock(&state);
    if (playing_size > 0 && (out = (*env)->NewByteArray(env, playing_size)) != NULL)
        (*env)->SetByteArrayRegion(env, out, 0, playing_size, (const jbyte*)playing);
    pthread_mutex_unlock(&state);
    return out;
}

/* ---- the stand-in (steam_api_stub.c) ---- */

void vd_bridge_wait(void)
{
    for (int i = 0; i < 400 && expected && !online; i++) usleep(20000);   /* 8 seconds at most */
    pthread_mutex_lock(&state);
    started_without = !steam_id;
    pthread_mutex_unlock(&state);
}

/* Kept after a lost connection: the game cannot change its account while it runs. */
uint64_t vd_bridge_steam_id(void) { return steam_id; }
const char* vd_bridge_persona(void) { return steam_id && persona[0] ? persona : NULL; }

static Item* handed_out;   /* the game's thread only */

int vd_bridge_callback(int32_t* id, void** data, int32_t* size)
{
    if (!handed_out) {
        pthread_mutex_lock(&state);
        handed_out = take(&callbacks, callbacks.first);
        pthread_mutex_unlock(&state);
    }
    if (!handed_out) return 0;
    *id = (int32_t)handed_out->key;
    *data = handed_out->data;
    *size = handed_out->size;
    return 1;
}

int vd_bridge_free_callback(void)
{
    if (!handed_out) return 0;
    if (handed_out->key == CALL_COMPLETED) {   /* its result was for this moment only */
        uint64_t call;
        memcpy(&call, handed_out->data, 8);
        pthread_mutex_lock(&state);
        free(take(&results, find(&results, call)));
        pthread_mutex_unlock(&state);
    }
    free(handed_out);
    handed_out = NULL;
    return 1;
}

uint8_t vd_bridge_call_result(uint64_t call, void* out, int32_t size, int32_t callback, uint8_t* failed)
{
    pthread_mutex_lock(&state);
    Item* it = find(&results, call);
    int ok = it && it->id == callback && out && size >= it->size;
    if (ok) memcpy(out, it->data, (size_t)it->size);
    if (failed) *failed = !ok || it->failed;
    pthread_mutex_unlock(&state);
    return (uint8_t)ok;
}

/* ---- ISteamMatchmaking ---- */

static char text[64 * 1024];   /* the last string handed to the game, which copies it at once */

API void SteamAPI_ISteamMatchmaking_AddRequestLobbyListStringFilter(void* self, const char* key, const char* value, int32_t cmp)
{
    (void)self;
    if (!online) return;
    Out o = frame(1);
    put_text(&o, key);
    put_text(&o, value);
    put32(&o, (uint32_t)cmp);
    send_frame(&o);
}

API void SteamAPI_ISteamMatchmaking_AddRequestLobbyListResultCountFilter(void* self, int32_t max)
{
    (void)self;
    if (!online) return;
    Out o = frame(2);
    put32(&o, (uint32_t)max);
    send_frame(&o);
}

/* An asynchronous call: the number the game waits for, 0 when it could not be made. */
static uint64_t start_call(uint8_t type, const void* args, size_t size)
{
    if (!online) return 0;
    uint64_t call = next_call++;
    Out o = frame(type);
    put64(&o, call);
    put(&o, args, size);
    return send_frame(&o) ? call : 0;
}

API uint64_t SteamAPI_ISteamMatchmaking_RequestLobbyList(void* self) { (void)self; return start_call(3, "", 0); }

API uint64_t SteamAPI_ISteamMatchmaking_CreateLobby(void* self, int32_t type, int32_t max)
{
    (void)self;
    int32_t args[2] = { type, max };
    return start_call(4, args, sizeof(args));
}

API uint64_t SteamAPI_ISteamMatchmaking_JoinLobby(void* self, uint64_t lobby) { (void)self; return start_call(5, &lobby, 8); }

API uint64_t SteamAPI_ISteamMatchmaking_GetLobbyByIndex(void* self, int32_t i)
{
    (void)self;
    pthread_mutex_lock(&state);
    uint64_t id = (i >= 0 && i < found_count) ? found[i] : 0;
    pthread_mutex_unlock(&state);
    return id;
}

/* A request about one lobby, with nothing to wait for. */
static uint8_t tell_pc(uint8_t type, uint64_t lobby, const void* args, size_t size)
{
    if (!online) return 0;
    Out o = frame(type);
    put64(&o, lobby);
    put(&o, args, size);
    return (uint8_t)send_frame(&o);
}

API void SteamAPI_ISteamMatchmaking_LeaveLobby(void* self, uint64_t lobby) { (void)self; tell_pc(6, lobby, "", 0); }
API uint64_t SteamAPI_ISteamMatchmaking_RequestLobbyData(void* self, uint64_t lobby) { (void)self; return tell_pc(8, lobby, "", 0); }
API uint64_t SteamAPI_ISteamMatchmaking_SetLobbyType(void* self, uint64_t lobby, int32_t type) { (void)self; return tell_pc(9, lobby, &type, 4); }

API void SteamAPI_ISteamMatchmaking_SetLobbyGameServer(void* self, uint64_t lobby, uint32_t ip, uint16_t port, uint64_t server)
{
    (void)self;
    uint8_t args[14];
    memcpy(args, &ip, 4);
    memcpy(args + 4, &port, 2);
    memcpy(args + 6, &server, 8);
    tell_pc(10, lobby, args, sizeof(args));
}

/* Copies a fixed part of a lobby's block; 0 (and zeros) for an unknown lobby. */
static int lobby_part(uint64_t lobby, size_t offset, void* out, size_t size)
{
    memset(out, 0, size);
    pthread_mutex_lock(&state);
    Item* it = find(&lobbies, lobby);
    int ok = it && offset + size <= (size_t)it->size;
    if (ok) memcpy(out, it->data + offset, size);
    pthread_mutex_unlock(&state);
    return ok;
}

API uint64_t SteamAPI_ISteamMatchmaking_GetLobbyOwner(void* self, uint64_t lobby)
{
    (void)self;
    uint64_t v;
    lobby_part(lobby, LOBBY_OWNER, &v, 8);
    return v;
}

API int32_t SteamAPI_ISteamMatchmaking_GetLobbyMemberLimit(void* self, uint64_t lobby)
{
    (void)self;
    int32_t v;
    lobby_part(lobby, LOBBY_LIMIT, &v, 4);
    return v;
}

API int32_t SteamAPI_ISteamMatchmaking_GetNumLobbyMembers(void* self, uint64_t lobby)
{
    (void)self;
    int32_t v;
    lobby_part(lobby, LOBBY_MEMBERS, &v, 4);
    return v;
}

API uint64_t SteamAPI_ISteamMatchmaking_GetLobbyMemberByIndex(void* self, uint64_t lobby, int32_t i)
{
    uint64_t v = 0;
    if (i >= 0 && i < SteamAPI_ISteamMatchmaking_GetNumLobbyMembers(self, lobby))
        lobby_part(lobby, LOBBY_MEMBERS + 4 + (size_t)i * 8, &v, 8);
    return v;
}

API uint8_t SteamAPI_ISteamMatchmaking_GetLobbyGameServer(void* self, uint64_t lobby, uint32_t* ip, uint16_t* port, uint64_t* server)
{
    (void)self;
    uint8_t v[14];
    lobby_part(lobby, LOBBY_SERVER, v, sizeof(v));
    uint64_t id;
    uint32_t address;
    memcpy(&id, v, 8);
    memcpy(&address, v + 8, 4);
    if (server) *server = id;
    if (ip) *ip = address;
    if (port) memcpy(port, v + 12, 2);
    return id != 0 || address != 0;
}

/* Where a lobby's data pairs begin (their count). */
static In lobby_pairs(const Item* it)
{
    In in = { it->data + LOBBY_MEMBERS, it->data + it->size, 0 };
    in.p += (size_t)get32(&in) * 8;
    return in;
}

API const char* SteamAPI_ISteamMatchmaking_GetLobbyData(void* self, uint64_t lobby, const char* key)
{
    (void)self;
    text[0] = 0;
    size_t wanted = key ? strlen(key) : 0;
    pthread_mutex_lock(&state);
    Item* it = find(&lobbies, lobby);
    if (it && wanted) {
        In in = lobby_pairs(it);
        uint32_t pairs = get32(&in);
        for (uint32_t i = 0; i < pairs; i++) {
            uint16_t n;
            get(&in, &n, 2);
            int match = n == wanted && memcmp(in.p, key, n) == 0;
            in.p += n;
            get(&in, &n, 2);
            if (match) {           /* no break: a value set here is appended, and the last one counts */
                size_t size = n < sizeof(text) ? n : sizeof(text) - 1;
                memcpy(text, in.p, size);
                text[size] = 0;
            }
            in.p += n;
        }
    }
    pthread_mutex_unlock(&state);
    return text;
}

API uint8_t SteamAPI_ISteamMatchmaking_SetLobbyData(void* self, uint64_t lobby, const char* key, const char* value)
{
    (void)self;
    Out pair = {0};
    put_text(&pair, key);
    put_text(&pair, value);
    if (!pair.data) return 0;
    uint8_t ok = tell_pc(7, lobby, pair.data, pair.size);
    /* Also here, so the game reads back what it wrote; the PC's next copy of the lobby replaces it. */
    pthread_mutex_lock(&state);
    Item* it = ok ? find(&lobbies, lobby) : NULL;
    if (it) {
        Out block = {0};
        put(&block, it->data, (size_t)it->size);
        put(&block, pair.data, pair.size);
        if (block.data) {
            size_t at = (size_t)(lobby_pairs(it).p - it->data);
            uint32_t pairs;
            memcpy(&pairs, block.data + at, 4);
            pairs++;
            memcpy(block.data + at, &pairs, 4);
            free(take(&lobbies, it));
            add(&lobbies, lobby, block.data, (int32_t)block.size);
            free(block.data);
        }
    }
    pthread_mutex_unlock(&state);
    free(pair.data);
    return ok;
}

/* ---- ISteamFriends ---- */

API const char* SteamAPI_ISteamFriends_GetFriendPersonaName(void* self, uint64_t id)
{
    (void)self;
    if (!steam_id) return "Duplicant";
    if (id == steam_id) return persona;
    pthread_mutex_lock(&state);
    Item* it = find(&names, id);
    strcpy(text, it ? (const char*)it->data : "[unknown]");   /* as Steam; a name is far shorter than text */
    pthread_mutex_unlock(&state);
    return text;
}

API uint8_t SteamAPI_ISteamFriends_HasFriend(void* self, uint64_t id, int32_t flags)
{
    (void)self;
    uint8_t has = 0;
    if (!(flags & 4)) return 0;   /* k_EFriendFlagImmediate */
    pthread_mutex_lock(&state);
    for (int i = 0; i < friend_count && !has; i++) has = friend_ids[i] == id;
    pthread_mutex_unlock(&state);
    return has;
}

API uint8_t SteamAPI_ISteamFriends_SetRichPresence(void* self, const char* key, const char* value)
{
    (void)self;
    if (!online) return 0;
    Out o = frame(11);
    put_text(&o, key);
    put_text(&o, value);
    return (uint8_t)send_frame(&o);
}

API void SteamAPI_ISteamFriends_ClearRichPresence(void* self)
{
    (void)self;
    if (!online) return;
    Out o = frame(12);
    send_frame(&o);
}

/* ---- ISteamNetworkingSockets ---- */

/* The options with a number in them; strings and pointers mean nothing on the PC. */
static void put_options(Out* o, int32_t n, const uint8_t* options)
{
    uint32_t kept = 0;
    size_t at = o->size;
    put32(o, 0);
    for (int32_t i = 0; options && i < n; i++) {
        int32_t type;
        memcpy(&type, options + i * 16 + 4, 4);
        if (type < 1 || type > 3) continue;
        put(o, options + i * 16, 16);
        kept++;
    }
    if (o->data) memcpy(o->data + at, &kept, 4);
}

API uint32_t SteamAPI_ISteamNetworkingSockets_CreateListenSocketP2P(void* self, int32_t port, int32_t n, const void* options)
{
    (void)self;
    if (!online) return 0;
    uint32_t handle = next_handle++;
    Out o = frame(14);
    put32(&o, handle);
    put32(&o, (uint32_t)port);
    put_options(&o, n, options);
    return send_frame(&o) ? handle : 0;
}

API uint8_t SteamAPI_ISteamNetworkingSockets_CloseListenSocket(void* self, uint32_t socket)
{
    (void)self;
    if (!online) return 0;
    Out o = frame(18);
    put32(&o, socket);
    return (uint8_t)send_frame(&o);
}

API uint32_t SteamAPI_ISteamNetworkingSockets_ConnectP2P(void* self, const void* identity, int32_t port, int32_t n, const void* options)
{
    (void)self;
    if (!online || !identity) return 0;
    uint32_t handle = next_handle++;
    pthread_mutex_lock(&state);
    Conn* c = conn(handle, 1);
    int32_t connecting = 1;
    if (c) {
        memcpy(c->info, identity, IDENTITY_SIZE);
        memcpy(c->info + INFO_STATE, &connecting, 4);
    }
    pthread_mutex_unlock(&state);
    Out o = frame(15);
    put32(&o, handle);
    put(&o, identity, IDENTITY_SIZE);
    put32(&o, (uint32_t)port);
    put_options(&o, n, options);
    return c && send_frame(&o) ? handle : 0;
}

API int32_t SteamAPI_ISteamNetworkingSockets_AcceptConnection(void* self, uint32_t handle)
{
    (void)self;
    Out o = frame(16);
    put32(&o, handle);
    return send_frame(&o) ? RESULT_OK : RESULT_NO_CONNECTION;
}

API uint8_t SteamAPI_ISteamNetworkingSockets_CloseConnection(void* self, uint32_t handle, int32_t reason, const char* debug, uint8_t linger)
{
    (void)self;
    pthread_mutex_lock(&state);
    Conn** at = &conns;
    while (*at && (*at)->handle != handle) at = &(*at)->next;
    Conn* c = *at;
    if (c) {
        *at = c->next;
        free(c);
        for (Item* it = messages.first; it;) {
            Item* next = it->next;
            if (it->key == handle) free(take(&messages, it));
            it = next;
        }
    }
    pthread_mutex_unlock(&state);
    if (!c) return 0;
    Out o = frame(17);
    put32(&o, handle);
    put32(&o, (uint32_t)reason);
    put_text(&o, debug);
    put(&o, &linger, 1);
    send_frame(&o);
    return 1;
}

API int32_t SteamAPI_ISteamNetworkingSockets_SendMessageToConnection(void* self, uint32_t handle, const void* data, uint32_t size, int32_t flags, int64_t* number)
{
    (void)self;
    if (number) *number = 0;
    if (!data || size > MAX_FRAME / 2) return RESULT_INVALID_PARAM;
    pthread_mutex_lock(&state);
    int known = online && conn(handle, 0) != NULL;
    pthread_mutex_unlock(&state);
    if (!known) return RESULT_NO_CONNECTION;
    Out o = frame(19);
    put32(&o, handle);
    put32(&o, (uint32_t)flags);
    put(&o, data, size);
    return send_frame(&o) ? RESULT_OK : RESULT_NO_CONNECTION;
}

/* Messages of one connection, or of a poll group. */
static int32_t receive(uint32_t handle, uint32_t group, void** out, int32_t max)
{
    int32_t n = 0;
    pthread_mutex_lock(&state);
    for (Item* it = messages.first; it && n < max;) {
        Item* next = it->next;
        Conn* c = group ? conn((uint32_t)it->key, 0) : NULL;
        if (group ? (c && c->group == group) : it->key == handle) out[n++] = take(&messages, it)->data;
        it = next;
    }
    pthread_mutex_unlock(&state);
    return n;
}

API int32_t SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection(void* self, uint32_t handle, void** out, int32_t max)
{
    (void)self;
    return receive(handle, 0, out, max);
}

API int32_t SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnPollGroup(void* self, uint32_t group, void** out, int32_t max)
{
    (void)self;
    return group ? receive(0, group, out, max) : 0;
}

API void SteamAPI_SteamNetworkingMessage_t_Release(void* message)
{
    /* The Item in front of its data; add() rounds up, and sizeof(Item) is a multiple of 8. */
    if (message) free((Item*)message - 1);
}

API uint32_t SteamAPI_ISteamNetworkingSockets_CreatePollGroup(void* self)
{
    (void)self;
    return online ? next_handle++ : 0;
}

API uint8_t SteamAPI_ISteamNetworkingSockets_DestroyPollGroup(void* self, uint32_t group)
{
    (void)self;
    pthread_mutex_lock(&state);
    for (Conn* c = conns; c; c = c->next)
        if (c->group == group) c->group = 0;
    pthread_mutex_unlock(&state);
    return group != 0;
}

API uint8_t SteamAPI_ISteamNetworkingSockets_SetConnectionPollGroup(void* self, uint32_t handle, uint32_t group)
{
    (void)self;
    pthread_mutex_lock(&state);
    Conn* c = conn(handle, 0);
    if (c) c->group = group;
    pthread_mutex_unlock(&state);
    return c != NULL;
}

API uint8_t SteamAPI_ISteamNetworkingSockets_GetConnectionInfo(void* self, uint32_t handle, void* info)
{
    (void)self;
    pthread_mutex_lock(&state);
    Conn* c = conn(handle, 0);
    if (c && info) memcpy(info, c->info, INFO_SIZE);
    pthread_mutex_unlock(&state);
    return c != NULL;
}

API int32_t SteamAPI_ISteamNetworkingSockets_GetConnectionRealTimeStatus(void* self, uint32_t handle, void* status, int32_t lanes, void* lane_status)
{
    (void)self; (void)lanes; (void)lane_status;
    pthread_mutex_lock(&state);
    Conn* c = conn(handle, 0);
    int ok = c && c->has_status;
    if (ok && status) memcpy(status, c->status, STATUS_SIZE);
    pthread_mutex_unlock(&state);
    return ok ? RESULT_OK : RESULT_NO_CONNECTION;
}

API int32_t SteamAPI_ISteamNetworkingUtils_GetRelayNetworkStatus(void* self, void* details)
{
    (void)self;
    int32_t available;
    pthread_mutex_lock(&state);
    memcpy(&available, relay_status, 4);
    if (details) memcpy(details, relay_status, sizeof(relay_status));
    pthread_mutex_unlock(&state);
    return available;
}

/* ---- SteamNetworkingIdentity: type (16 = SteamID), size, value ---- */

API void SteamAPI_SteamNetworkingIdentity_SetSteamID64(void* self, uint64_t id)
{
    int32_t head[2] = { id ? 16 : 0, id ? 8 : 0 };
    memset(self, 0, IDENTITY_SIZE);
    memcpy(self, head, 8);
    memcpy((uint8_t*)self + 8, &id, 8);
}

API uint64_t SteamAPI_SteamNetworkingIdentity_GetSteamID64(const void* self)
{
    int32_t type;
    uint64_t id;
    memcpy(&type, self, 4);
    memcpy(&id, (const uint8_t*)self + 8, 8);
    return type == 16 ? id : 0;
}

API void SteamAPI_SteamNetworkingIdentity_SetSteamID(void* self, uint64_t id) { SteamAPI_SteamNetworkingIdentity_SetSteamID64(self, id); }
API uint64_t SteamAPI_SteamNetworkingIdentity_GetSteamID(const void* self) { return SteamAPI_SteamNetworkingIdentity_GetSteamID64(self); }
API void SteamAPI_SteamNetworkingIdentity_Clear(void* self) { memset(self, 0, IDENTITY_SIZE); }
API uint8_t SteamAPI_SteamNetworkingIdentity_IsInvalid(const void* self) { int32_t type; memcpy(&type, self, 4); return type == 0; }
