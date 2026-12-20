#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <locale.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

// Stable subset of the public libmpv client ABI.
struct mpv_handle;
struct MpvEvent { int event_id; int error; uint64_t reply_userdata; void *data; };
struct MpvEndFile { int reason; int error; };
struct MpvLogMessage { const char *prefix; const char *level; const char *text; int log_level; };

namespace {
constexpr const char *TAG = "BtMpv";
constexpr int MPV_FORMAT_INT64 = 4;
constexpr int MPV_EVENT_LOG_MESSAGE = 2;
// Roll back the v7 cache tuning without changing the rest of the player options.
constexpr bool EXPANDED_PLAYBACK_CACHE = true;
constexpr const char *DEMUXER_FORWARD_CACHE = EXPANDED_PLAYBACK_CACHE ? "32MiB" : "16MiB";
constexpr const char *DEMUXER_READAHEAD = EXPANDED_PLAYBACK_CACHE ? "20" : "5";
constexpr const char *DEMUXER_BACK_CACHE = "16MiB";
constexpr const char *CACHE_PAUSE_WAIT = "2";

struct MpvApi {
    mpv_handle *(*create)();
    int (*request_logs)(mpv_handle *, const char *);
    const char *(*error_string)(int);
    int (*set_option)(mpv_handle *, const char *, const char *);
    int (*set_option_typed)(mpv_handle *, const char *, int, void *);
    int (*initialize)(mpv_handle *);
    int (*command)(mpv_handle *, const char **);
    int (*set_property)(mpv_handle *, const char *, const char *);
    char *(*get_property)(mpv_handle *, const char *);
    MpvEvent *(*wait_event)(mpv_handle *, double);
    void (*destroy)(mpv_handle *);
    void (*free_value)(void *);
};

struct Player {
    mpv_handle *handle;
    jobject surfaceRef;
    bool wid_set;
};

MpvApi api{};
pthread_mutex_t initialization_lock = PTHREAD_MUTEX_INITIALIZER;
void *mpv_library = nullptr;
void *avcodec_library = nullptr;
// FFmpeg borrows this reference for the process lifetime.
jobject global_app_context = nullptr;
bool api_ready = false;

bool initialize_libraries(JNIEnv *env, jobject app_context) {
    if (api_ready) return true;
    if (setlocale(LC_NUMERIC, "C") == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "setlocale LC_NUMERIC failed");
        return false;
    }
    if (!mpv_library) mpv_library = dlopen("libmpv.so", RTLD_NOW | RTLD_LOCAL);
    if (!avcodec_library) avcodec_library = dlopen("libavcodec.so", RTLD_NOW | RTLD_LOCAL);
    if (!mpv_library || !avcodec_library) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "Could not load libmpv.so or libavcodec.so");
        return false;
    }
#define LOAD(field, symbol) \
    api.field = reinterpret_cast<decltype(api.field)>(dlsym(mpv_library, symbol)); \
    if (!api.field) { \
        __android_log_print(ANDROID_LOG_ERROR, TAG, "Missing symbol %s", symbol); \
        return false; \
    }
    LOAD(create, "mpv_create");
    LOAD(request_logs, "mpv_request_log_messages");
    LOAD(error_string, "mpv_error_string");
    LOAD(set_option, "mpv_set_option_string");
    LOAD(set_option_typed, "mpv_set_option");
    LOAD(initialize, "mpv_initialize");
    LOAD(command, "mpv_command");
    LOAD(set_property, "mpv_set_property_string");
    LOAD(get_property, "mpv_get_property_string");
    LOAD(wait_event, "mpv_wait_event");
    LOAD(destroy, "mpv_terminate_destroy");
    LOAD(free_value, "mpv_free");
#undef LOAD

    using SetJniValue = int (*)(void *, void *);
    auto set_vm = reinterpret_cast<SetJniValue>(dlsym(avcodec_library, "av_jni_set_java_vm"));
    auto set_context = reinterpret_cast<SetJniValue>(dlsym(avcodec_library, "av_jni_set_android_app_ctx"));
    JavaVM *vm = nullptr;
    if (!set_vm || !set_context || env->GetJavaVM(&vm) != JNI_OK || set_vm(vm, nullptr) < 0) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "FFmpeg JavaVM setup failed");
        return false;
    }
    jobject context_ref = env->NewGlobalRef(app_context);
    if (!context_ref) return false;
    const int rc = set_context(context_ref, nullptr);
    if (rc < 0) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "FFmpeg application Context setup failed (%d)", rc);
        env->DeleteGlobalRef(context_ref);
        return false;
    }
    global_app_context = context_ref;
    api_ready = true;
    __android_log_print(ANDROID_LOG_INFO, TAG, "Process libmpv and FFmpeg JNI initialized");
    return true;
}

bool has_sensitive_text(const char *text) {
    if (strstr(text, "://") || strstr(text, "/bt/") || strcasestr(text, "magnet:") ||
        strcasestr(text, "cookie") || strcasestr(text, "authorization") ||
        strcasestr(text, "bearer ") || strcasestr(text, "token=") || strcasestr(text, "password=")) return true;
    unsigned hex_run = 0;
    for (const char *p = text; *p; ++p) {
        const bool hex = (*p >= '0' && *p <= '9') || (*p >= 'a' && *p <= 'f') || (*p >= 'A' && *p <= 'F');
        hex_run = hex ? hex_run + 1 : 0;
        if (hex_run >= 40) return true;
    }
    return false;
}

void log_message(const MpvEvent *event) {
    if (!event->data) return;
    const auto *message = static_cast<const MpvLogMessage *>(event->data);
    const char *prefix = message->prefix ? message->prefix : "mpv";
    const char *text = message->text ? message->text : "";
    __android_log_print(ANDROID_LOG_WARN, TAG, "[%.64s] %.900s",
        has_sensitive_text(prefix) ? "mpv" : prefix,
        has_sensitive_text(text) ? "<redacted media diagnostic>" : text);
}

bool checked(const char *operation, int rc) {
    if (rc >= 0) return true;
    __android_log_print(ANDROID_LOG_ERROR, TAG, "%s failed: %s (%d)", operation, api.error_string(rc), rc);
    return false;
}

void release(JNIEnv *env, Player *player) {
    if (!player) return;
    if (player->handle) {
        __android_log_print(ANDROID_LOG_INFO, TAG, "Closing mpv client");
        if (player->wid_set) {
            int64_t zero = 0;
            checked("clear wid", api.set_option_typed(player->handle, "wid", MPV_FORMAT_INT64, &zero));
        }
        for (int i = 0; i < 128; ++i) {
            const auto *event = api.wait_event(player->handle, 0);
            if (event->event_id == 0) break;
            if (event->event_id == MPV_EVENT_LOG_MESSAGE) log_message(event);
        }
        api.destroy(player->handle);
    }
    if (player->surfaceRef) env->DeleteGlobalRef(player->surfaceRef);
    free(player);
}

jlong fail(JNIEnv *env, Player *player, const char *message) {
    __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", message);
    release(env, player);
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), message);
    return 0;
}
} // namespace

#define JNI_FN(name) Java_com_btplayer_app_engine_player_JniMpvBridge_##name

extern "C" JNIEXPORT jlong JNICALL JNI_FN(createPlayer)(
    JNIEnv *env, jobject, jobject app_context, jobject surface, jboolean hardware,
    jstring font_family, jstring font_directory
) {
    pthread_mutex_lock(&initialization_lock);
    const bool ready = initialize_libraries(env, app_context);
    pthread_mutex_unlock(&initialization_lock);
    if (!ready) return fail(env, nullptr, "Cannot initialize libmpv or FFmpeg JNI bindings");

    auto *player = static_cast<Player *>(calloc(1, sizeof(Player)));
    if (!player) return fail(env, nullptr, "Cannot allocate libmpv client");
    __android_log_print(ANDROID_LOG_INFO, TAG, "Creating mpv client hwdec=%s", hardware ? "mediacodec-copy" : "no");
    player->handle = api.create();
    if (!player->handle) return fail(env, player, "mpv_create failed");
    if (!checked("mpv_request_log_messages", api.request_logs(player->handle, "warn")))
        return fail(env, player, "Cannot subscribe to libmpv warnings");

    const struct Option { const char *name; const char *value; } options[] = {
        {"vo", "gpu"}, {"gpu-context", "android"}, {"gpu-api", "opengl"},
        {"ao", "audiotrack,opensles"}, {"hwdec", hardware ? "mediacodec-copy" : "no"},
        {"pause", "yes"}, {"config", "no"}, {"terminal", "no"},
        {"input-default-bindings", "no"}, {"audio-client-name", "BT Player"},
        {"demuxer-max-bytes", DEMUXER_FORWARD_CACHE}, {"demuxer-readahead-secs", DEMUXER_READAHEAD},
        {"force-window", "yes"},
        {"stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_on_http_error=503,reconnect_delay_max=2"},
        {"audio-pitch-correction", "yes"},
        // Built-ins use independent options. load-scripts only stops script directory loading.
        {"ytdl", "no"}, {"load-scripts", "no"}, {"osc", "no"},
        {"load-console", "no"}, {"load-stats-overlay", "no"}, {"load-auto-profiles", "no"},
        {"load-select", "no"}, {"load-positioning", "no"}, {"load-commands", "no"}, {"load-context-menu", "no"},
    };
    for (const auto &option : options) {
        if (!checked(option.name, api.set_option(player->handle, option.name, option.value)))
            return fail(env, player, "libmpv rejected playback options");
    }
    // Register the fallback before libass opens either embedded or external tracks.
    // Leave ASS styles, inline font tags and attached fonts under libass control.
    const struct FontOption { const char *name; jstring value; } fonts[] = {
        {"sub-fonts-dir", font_directory}, {"sub-font", font_family},
    };
    for (const auto &font : fonts) {
        if (!font.value) continue;
        const char *value = env->GetStringUTFChars(font.value, nullptr);
        if (!value) return fail(env, player, "Cannot read subtitle font setting");
        // Optional font settings must never block video playback.
        checked(font.name, api.set_option(player->handle, font.name, value));
        env->ReleaseStringUTFChars(font.value, value);
    }
    if (EXPANDED_PLAYBACK_CACHE) {
        const Option cache_options[] = {
            {"demuxer-max-back-bytes", DEMUXER_BACK_CACHE},
            {"cache-pause-wait", CACHE_PAUSE_WAIT},
        };
        for (const auto &option : cache_options) {
            if (!checked(option.name, api.set_option(player->handle, option.name, option.value)))
                return fail(env, player, "libmpv rejected playback cache options");
        }
    }
    if (!checked("mpv_initialize", api.initialize(player->handle)))
        return fail(env, player, "mpv_initialize failed");
    __android_log_print(ANDROID_LOG_INFO, TAG, "mpv initialized; attaching Android Surface");

    player->surfaceRef = env->NewGlobalRef(surface);
    if (!player->surfaceRef) return fail(env, player, "Playback Surface is unavailable");
    int64_t wid = reinterpret_cast<intptr_t>(player->surfaceRef);
    if (!checked("attach wid", api.set_option_typed(player->handle, "wid", MPV_FORMAT_INT64, &wid)))
        return fail(env, player, "libmpv rejected the playback Surface");
    player->wid_set = true;
    __android_log_print(ANDROID_LOG_INFO, TAG, "Android Surface attached");
    return reinterpret_cast<jlong>(player);
}

extern "C" JNIEXPORT jint JNICALL JNI_FN(command)(JNIEnv *env, jobject, jlong ref, jobjectArray args) {
    auto *player = reinterpret_cast<Player *>(ref);
    const jsize count = env->GetArrayLength(args);
    if (count < 1 || count > 16) return -1;
    const char *strings[17] = {};
    jstring values[16] = {};
    jsize acquired = 0;
    for (; acquired < count; ++acquired) {
        values[acquired] = static_cast<jstring>(env->GetObjectArrayElement(args, acquired));
        if (!values[acquired]) break;
        strings[acquired] = env->GetStringUTFChars(values[acquired], nullptr);
        if (strings[acquired] == nullptr) break;
    }
    const int result = acquired == count ? api.command(player->handle, strings) : -1;
    for (jsize i = 0; i < count && values[i] != nullptr; ++i) {
        if (strings[i] != nullptr) env->ReleaseStringUTFChars(values[i], strings[i]);
        env->DeleteLocalRef(values[i]);
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL JNI_FN(set)(JNIEnv *env, jobject, jlong ref, jstring key, jstring value) {
    auto *player = reinterpret_cast<Player *>(ref);
    const char *name = env->GetStringUTFChars(key, nullptr);
    if (name == nullptr) return -1;
    const char *setting = env->GetStringUTFChars(value, nullptr);
    const int result = setting == nullptr ? -1 : api.set_property(player->handle, name, setting);
    if (setting != nullptr && result < 0) {
        __android_log_print(ANDROID_LOG_WARN, TAG, "set %s failed: %s (%d)", name, api.error_string(result), result);
    }
    if (setting != nullptr) env->ReleaseStringUTFChars(value, setting);
    env->ReleaseStringUTFChars(key, name);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL JNI_FN(get)(JNIEnv *env, jobject, jlong ref, jstring key) {
    auto *player = reinterpret_cast<Player *>(ref);
    const char *name = env->GetStringUTFChars(key, nullptr);
    if (name == nullptr) return nullptr;
    char *value = api.get_property(player->handle, name);
    env->ReleaseStringUTFChars(key, name);
    if (value == nullptr) return nullptr;
    // libmpv strings are UTF-8; NewStringUTF expects JNI modified UTF-8.
    jclass string_class = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(string_class, "<init>", "([BLjava/lang/String;)V");
    size_t size = 0;
    while (value[size] != '\0') ++size;
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(size));
    if (bytes != nullptr) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(size),
        reinterpret_cast<const jbyte *>(value));
    api.free_value(value);
    if (bytes == nullptr || env->ExceptionCheck()) return nullptr;
    return static_cast<jstring>(env->NewObject(string_class, ctor, bytes, env->NewStringUTF("UTF-8")));
}

extern "C" JNIEXPORT jint JNICALL JNI_FN(event)(JNIEnv *, jobject, jlong ref) {
    auto *player = reinterpret_cast<Player *>(ref);
    for (int i = 0; i < 128; ++i) {
        const MpvEvent *event = api.wait_event(player->handle, 0);
        if (event->event_id == MPV_EVENT_LOG_MESSAGE) {
            log_message(event);
            continue;
        }
        if (event->event_id == 7 && event->data != nullptr) { // MPV_EVENT_END_FILE
            const auto *end = static_cast<const MpvEndFile *>(event->data);
            if (end->reason == 4 || end->error < 0) {
                __android_log_print(ANDROID_LOG_WARN, TAG, "end-file reason=%d error=%s (%d)",
                    end->reason, api.error_string(end->error), end->error);
                // Negative mpv errors are disjoint from the non-negative event IDs.
                return end->error < 0 ? end->error : -1;
            }
        }
        return event->event_id;
    }
    return MPV_EVENT_LOG_MESSAGE;
}

extern "C" JNIEXPORT void JNICALL JNI_FN(close)(JNIEnv *env, jobject, jlong ref) {
    release(env, reinterpret_cast<Player *>(ref));
}
