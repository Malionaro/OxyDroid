/* The "friends" overlay of the libsteam_api stand-in. There is no Steam client on the device, so
 * ActivateGameOverlay("friends") opens the launcher's own window (SteamFriendsWindow.java), and a
 * friend picked there comes back to the game as Steam's own GameRichPresenceJoinRequested_t. */
#include <jni.h>
#include <pthread.h>
#include <string.h>
#include <strings.h>

#include "steam_overlay.h"

static JavaVM* vm;
static jclass window_class;
static jmethodID open_method;

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static vd_RichPresenceJoin_t join;
static int join_pending;

JNIEXPORT void JNICALL Java_com_oxydroid_SteamFriendsWindow_nativeAttach(JNIEnv* env, jclass cls)
{
    if (window_class) return;
    open_method = (*env)->GetStaticMethodID(env, cls, "open", "()V");
    if (!open_method || (*env)->GetJavaVM(env, &vm) != JNI_OK) return;
    window_class = (jclass)(*env)->NewGlobalRef(env, cls);
}

/* From the window (Android's UI thread); the game's thread picks it up in vd_overlay_take_join. */
JNIEXPORT void JNICALL Java_com_oxydroid_SteamFriendsWindow_nativeJoin(JNIEnv* env, jclass cls,
                                                                      jlong friend_id, jstring connect)
{
    (void)cls;
    const char* text = (*env)->GetStringUTFChars(env, connect, NULL);
    if (!text) return;
    size_t len = strlen(text);
    if (len < sizeof(join.connect)) {
        pthread_mutex_lock(&lock);
        memset(&join, 0, sizeof(join));
        join.friend_id = (uint64_t)friend_id;
        memcpy(join.connect, text, len);
        join_pending = 1;
        pthread_mutex_unlock(&lock);
    }
    (*env)->ReleaseStringUTFChars(env, connect, text);
}

int vd_overlay_take_join(vd_RichPresenceJoin_t* out)
{
    pthread_mutex_lock(&lock);
    int taken = join_pending;
    if (taken) *out = join;
    join_pending = 0;
    pthread_mutex_unlock(&lock);
    return taken;
}

__attribute__((visibility("default"))) void SteamAPI_ISteamFriends_ActivateGameOverlay(void* self, const char* dialog)
{
    (void)self;
    JNIEnv* env = NULL;
    if (!window_class || !dialog || strcasecmp(dialog, "friends") != 0) return;
    /* The game calls this on Unity's main thread, which is a Java thread. */
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) return;
    (*env)->CallStaticVoidMethod(env, window_class, open_method);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}
