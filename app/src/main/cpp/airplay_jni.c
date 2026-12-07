/*
 * JNI bridge between UxPlay's AirPlay server library (lib/) and the
 * Android app. Video (H.264/H.265 Annex-B) and audio (AAC-ELD / AAC)
 * frames are handed to Java, which decodes them with MediaCodec.
 *
 * GPL-3.0 (the combined work includes GPL-licensed UxPlay code).
 */

#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "raop.h"
#include "dnssd.h"
#include "logger.h"
#include "stream.h"
#include "android_bridge.h"

#define TAG "AirPlayNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static JavaVM *g_vm = NULL;
static pthread_key_t g_env_key;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static jobject g_server = NULL;          /* global ref to AirPlayServer instance */
static jmethodID m_register, m_unregister, m_video_format, m_video_frame,
        m_audio_format, m_audio_frame, m_volume, m_conn_open, m_conn_close,
        m_client, m_reset, m_video_stopped, m_display_pin, m_register_client, m_check_register,
        m_hls_play, m_hls_scrub, m_hls_rate, m_hls_stop, m_hls_stopped, m_hls_remove, m_hls_info;

static raop_t *g_raop = NULL;
static dnssd_t *g_dnssd = NULL;
static unsigned short g_port = 0;
static double g_volume = 0.0;
static int g_log_level = LOGGER_INFO;
static bool g_use_pin = false;
static char g_lang[64] = "en";   /* preferred languages for YouTube audio/subtitles, e.g. "de-DE:de:en" */

static void rotate_pin_locked(void);

/* ------------------------------------------------------------------ */
/* JNI helpers                                                         */
/* ------------------------------------------------------------------ */

static void detach_thread(void *unused) {
    (void) unused;
    if (g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

static JNIEnv *get_env(void) {
    JNIEnv *env = NULL;
    if (!g_vm) return NULL;
    jint res = (*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6);
    if (res == JNI_OK) return env;
    if (res == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;
        pthread_setspecific(g_env_key, env);   /* detach automatically at thread exit */
        return env;
    }
    return NULL;
}

static void check_exception(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

/* returns a local ref to the server object or NULL */
static jobject server_ref(JNIEnv *env) {
    jobject obj = NULL;
    pthread_mutex_lock(&g_lock);
    if (g_server) obj = (*env)->NewLocalRef(env, g_server);
    pthread_mutex_unlock(&g_lock);
    return obj;
}

jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_vm = vm;
    pthread_key_create(&g_env_key, detach_thread);
    ntp_global_init();
    return JNI_VERSION_1_6;
}

void android_log_error(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    __android_log_vprint(ANDROID_LOG_ERROR, TAG, fmt, ap);
    va_end(ap);
}

/* ------------------------------------------------------------------ */
/* dnssd -> NsdManager                                                 */
/* ------------------------------------------------------------------ */

void android_dnssd_register(const char *type, const char *name, unsigned short port,
                            const char **keys, const char **values, int count) {
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray jkeys = (*env)->NewObjectArray(env, count, str_cls, NULL);
    jobjectArray jvals = (*env)->NewObjectArray(env, count, str_cls, NULL);
    for (int i = 0; i < count; i++) {
        jstring k = (*env)->NewStringUTF(env, keys[i]);
        jstring v = (*env)->NewStringUTF(env, values[i]);
        (*env)->SetObjectArrayElement(env, jkeys, i, k);
        (*env)->SetObjectArrayElement(env, jvals, i, v);
        (*env)->DeleteLocalRef(env, k);
        (*env)->DeleteLocalRef(env, v);
    }
    jstring jtype = (*env)->NewStringUTF(env, type);
    jstring jname = (*env)->NewStringUTF(env, name);
    (*env)->CallVoidMethod(env, srv, m_register, jtype, jname, (jint) port, jkeys, jvals);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jtype);
    (*env)->DeleteLocalRef(env, jname);
    (*env)->DeleteLocalRef(env, jkeys);
    (*env)->DeleteLocalRef(env, jvals);
    (*env)->DeleteLocalRef(env, str_cls);
    (*env)->DeleteLocalRef(env, srv);
}

void android_dnssd_unregister(const char *type) {
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    jstring jtype = (*env)->NewStringUTF(env, type);
    (*env)->CallVoidMethod(env, srv, m_unregister, jtype);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jtype);
    (*env)->DeleteLocalRef(env, srv);
}

/* ------------------------------------------------------------------ */
/* RAOP callbacks                                                      */
/* ------------------------------------------------------------------ */

static void call_void(jmethodID m) {
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    (*env)->CallVoidMethod(env, srv, m);
    check_exception(env);
    (*env)->DeleteLocalRef(env, srv);
}

static void cb_conn_init(void *cls) { (void) cls; call_void(m_conn_open); }
static void cb_conn_destroy(void *cls) { (void) cls; call_void(m_conn_close); }
static void cb_conn_feedback(void *cls) { (void) cls; }

static void cb_conn_reset(void *cls, int reason) {
    (void) cls;
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    (*env)->CallVoidMethod(env, srv, m_reset, (jint) reason);
    check_exception(env);
    (*env)->DeleteLocalRef(env, srv);
}

static void cb_video_reset(void *cls, reset_type_t type) {
    (void) cls;
    switch (type) {
    case RESET_TYPE_NOHOLD:              /* a new client took over */
        if (g_raop) raop_destroy_airplay_video(g_raop, -1);
        call_void(m_hls_stopped);
        call_void(m_video_stopped);
        break;
    case RESET_TYPE_HLS_EOS:
        call_void(m_hls_stopped);
        break;
    case RESET_TYPE_HLS_SHUTDOWN:        /* video sending ended (as in uxplay.cpp video_reset) */
        if (g_raop) {
            raop_destroy_airplay_video(g_raop, -1);
            raop_remove_hls_connections(g_raop);
        }
        call_void(m_hls_stopped);
        break;
    case RESET_TYPE_ON_VIDEO_PLAY:
        break;
    default:                             /* RTP_SHUTDOWN, RTP_TO_HLS_TEARDOWN: mirroring ended */
        call_void(m_video_stopped);
        break;
    }
}

static void cb_video_flush(void *cls) { (void) cls; }
static void cb_audio_flush(void *cls) { (void) cls; }
static void cb_video_pause(void *cls) { (void) cls; }
static void cb_video_resume(void *cls) { (void) cls; }

static int cb_video_set_codec_and_size(void *cls, video_codec_t codec, unsigned short width_source,
                                       unsigned short height_source, unsigned short x_offset,
                                       unsigned short y_offset, unsigned short width, unsigned short height) {
    (void) cls; (void) x_offset; (void) y_offset; (void) width_source; (void) height_source;
    JNIEnv *env = get_env();
    if (!env) return -1;
    jobject srv = server_ref(env);
    if (!srv) return -1;
    (*env)->CallVoidMethod(env, srv, m_video_format, (jboolean) (codec == VIDEO_CODEC_H265),
                           (jint) width, (jint) height);
    check_exception(env);
    (*env)->DeleteLocalRef(env, srv);
    return 0;
}

static void cb_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data) {
    (void) cls; (void) ntp;
    if (!data || !data->data || data->data_len <= 0) return;
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    jbyteArray arr = (*env)->NewByteArray(env, data->data_len);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, data->data_len, (const jbyte *) data->data);
        (*env)->CallVoidMethod(env, srv, m_video_frame, arr, (jboolean) data->is_h265,
                               (jlong) data->ntp_time_local);
        check_exception(env);
        (*env)->DeleteLocalRef(env, arr);
    } else {
        check_exception(env);
    }
    (*env)->DeleteLocalRef(env, srv);
}

static void cb_audio_get_format(void *cls, unsigned char *ct, unsigned short *spf, bool *usingScreen,
                                bool *isMedia, uint64_t *audioFormat) {
    (void) cls; (void) audioFormat;
    LOGI("audio format: ct=%d spf=%d usingScreen=%d isMedia=%d", *ct, *spf, *usingScreen, *isMedia);
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    (*env)->CallVoidMethod(env, srv, m_audio_format, (jint) *ct, (jint) *spf);
    check_exception(env);
    (*env)->DeleteLocalRef(env, srv);
}

static void cb_audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    (void) cls; (void) ntp;
    if (!data || !data->data || data->data_len <= 0) return;
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    jbyteArray arr = (*env)->NewByteArray(env, data->data_len);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, data->data_len, (const jbyte *) data->data);
        (*env)->CallVoidMethod(env, srv, m_audio_frame, arr, (jint) data->ct,
                               (jlong) data->ntp_time_local);
        check_exception(env);
        (*env)->DeleteLocalRef(env, arr);
    } else {
        check_exception(env);
    }
    (*env)->DeleteLocalRef(env, srv);
}

static double cb_audio_set_client_volume(void *cls) { (void) cls; return g_volume; }

static void cb_audio_set_volume(void *cls, float volume) {
    (void) cls;
    g_volume = volume;
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    (*env)->CallVoidMethod(env, srv, m_volume, (jfloat) volume);
    check_exception(env);
    (*env)->DeleteLocalRef(env, srv);
}

static void cb_audio_set_metadata(void *cls, const void *buffer, int buflen) { (void) cls; (void) buffer; (void) buflen; }
static void cb_audio_set_coverart(void *cls, const void *buffer, int buflen) { (void) cls; (void) buffer; (void) buflen; }
static void cb_audio_stop_coverart(void *cls) { (void) cls; }
static void cb_audio_set_progress(void *cls, uint32_t *start, uint32_t *curr, uint32_t *end) {
    (void) cls; (void) start; (void) curr; (void) end;
}

static void cb_report_client_request(void *cls, char *deviceid, char *model, char *name, bool *admit) {
    (void) cls;
    LOGI("connection request from %s (%s), deviceID %s", name ? name : "?", model ? model : "?",
         deviceid ? deviceid : "?");
    *admit = true;
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    jstring jname = (*env)->NewStringUTF(env, name ? name : "");
    jstring jmodel = (*env)->NewStringUTF(env, model ? model : "");
    (*env)->CallVoidMethod(env, srv, m_client, jname, jmodel);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jname);
    (*env)->DeleteLocalRef(env, jmodel);
    (*env)->DeleteLocalRef(env, srv);
}

/* ---- access control: on-screen PIN at the first connection, then the device is remembered ---- */

static jstring new_jstring(JNIEnv *env, const char *s) {
    return (*env)->NewStringUTF(env, s ? s : "");
}

static void cb_display_pin(void *cls, char *pin) {
    (void) cls;
    LOGI("pairing: client must enter PIN");
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    /* pin may be "1234" or "1234\0<deviceID>"; only the first 4 characters are the PIN */
    char p[5] = {0};
    if (pin) strncpy(p, pin, 4);
    jstring jpin = new_jstring(env, p);
    (*env)->CallVoidMethod(env, srv, m_display_pin, jpin);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jpin);
    (*env)->DeleteLocalRef(env, srv);
}

static void cb_register_client(void *cls, const char *device_id, const char *pk_str, const char *name) {
    (void) cls;
    LOGI("pairing: new client registered: %s", name ? name : "?");
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    jstring jid = new_jstring(env, device_id);
    jstring jpk = new_jstring(env, pk_str);
    jstring jname = new_jstring(env, name);
    (*env)->CallVoidMethod(env, srv, m_register_client, jid, jpk, jname);
    check_exception(env);
    rotate_pin_locked();
    (*env)->DeleteLocalRef(env, jid);
    (*env)->DeleteLocalRef(env, jpk);
    (*env)->DeleteLocalRef(env, jname);
    (*env)->DeleteLocalRef(env, srv);
}

static bool cb_check_register(void *cls, const char *pk_str) {
    (void) cls;
    if (!g_use_pin) return true;
    JNIEnv *env = get_env();
    if (!env) return false;
    jobject srv = server_ref(env);
    if (!srv) return false;
    jstring jpk = new_jstring(env, pk_str);
    jboolean ok = (*env)->CallBooleanMethod(env, srv, m_check_register, jpk);
    if ((*env)->ExceptionCheck(env)) {
        check_exception(env);
        ok = JNI_FALSE;
    }
    (*env)->DeleteLocalRef(env, jpk);
    (*env)->DeleteLocalRef(env, srv);
    LOGI("pairing: returning client %s", ok ? "is known" : "is NOT known, PIN required");
    return ok == JNI_TRUE;
}

/* No RTSP digest password. In PIN mode, access is controlled by the PIN pairing (pair-setup-pin)
 * and check_register; returning -2 here (as uxplay.cpp does) makes this UxPlay version answer
 * every request with 401 after pairing and crash on the client's reply (password NULL). */
static const char *cb_passwd(void *cls, int *len) {
    (void) cls;
    *len = 0;
    return NULL;
}

/* A fixed PIN (value + 10000 tells UxPlay it is fixed) stays valid for retries; it is replaced
 * after a device registered or when the PIN times out. */
static void rotate_pin_locked(void) {
    if (g_raop && g_use_pin) raop_set_plist(g_raop, "pin", 10000 + (int) arc4random_uniform(10000));
}
static void cb_export_dacp(void *cls, const char *active_remote, const char *dacp_id) {
    (void) cls; (void) active_remote; (void) dacp_id;
}
static void cb_get_custom_profile(void *cls, const char **custom_profile) { (void) cls; *custom_profile = NULL; }

/* ---- "send video": the device hands over a URL (YouTube via a local HLS playlist, or a direct
 * http(s) address); the Java side plays it with ExoPlayer ---- */

static void cb_on_video_play(void *cls, const char *location, const float start_position) {
    (void) cls;
    LOGI("send video: play %s from %.1f s", location ? location : "?", start_position);
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    jstring jloc = new_jstring(env, location);
    (*env)->CallVoidMethod(env, srv, m_hls_play, jloc, (jfloat) start_position);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jloc);
    (*env)->DeleteLocalRef(env, srv);
}

static void call_float(jmethodID m, float value) {
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    (*env)->CallVoidMethod(env, srv, m, (jfloat) value);
    check_exception(env);
    (*env)->DeleteLocalRef(env, srv);
}

static void cb_on_video_scrub(void *cls, const float position) { (void) cls; call_float(m_hls_scrub, position); }
static void cb_on_video_rate(void *cls, const float rate) { (void) cls; call_float(m_hls_rate, rate); }
static void cb_on_video_stop(void *cls) { (void) cls; call_void(m_hls_stop); }

static float cb_on_video_playlist_remove(void *cls) {
    (void) cls;
    JNIEnv *env = get_env();
    if (!env) return 0.0f;
    jobject srv = server_ref(env);
    if (!srv) return 0.0f;
    jfloat pos = (*env)->CallFloatMethod(env, srv, m_hls_remove);
    if ((*env)->ExceptionCheck(env)) {
        check_exception(env);
        pos = 0.0f;
    }
    (*env)->DeleteLocalRef(env, srv);
    return pos;
}

/* Java returns {duration, position, seekStart, seekDuration, rate, bufferEmpty, bufferFull, playing} */
static void cb_on_video_acquire_playback_info(void *cls, playback_info_t *info) {
    (void) cls;
    info->duration = -1.0;
    info->position = -1.0;
    info->seek_start = 0.0;
    info->seek_duration = 0.0;
    info->rate = 0.0f;
    info->ready_to_play = true;
    info->playback_buffer_empty = false;
    info->playback_buffer_full = true;
    info->playback_likely_to_keep_up = true;
    JNIEnv *env = get_env();
    if (!env) return;
    jobject srv = server_ref(env);
    if (!srv) return;
    jdoubleArray arr = (jdoubleArray) (*env)->CallObjectMethod(env, srv, m_hls_info);
    if ((*env)->ExceptionCheck(env)) {
        check_exception(env);
        arr = NULL;
    }
    if (arr && (*env)->GetArrayLength(env, arr) >= 8) {
        jdouble v[8];
        (*env)->GetDoubleArrayRegion(env, arr, 0, 8, v);
        if (v[7] != 0.0) {
            info->duration = v[0];
            info->position = v[1];
            info->seek_start = v[2];
            info->seek_duration = v[3];
            info->rate = (float) v[4];
            info->playback_buffer_empty = v[5] != 0.0;
            info->playback_buffer_full = v[6] != 0.0;
        }
        /* not playing any more: duration = position = -1 tells the library to end the session */
    }
    if (arr) (*env)->DeleteLocalRef(env, arr);
    (*env)->DeleteLocalRef(env, srv);
}

static void log_callback(void *cls, int level, const char *msg) {
    (void) cls;
    int prio;
    switch (level) {
    case LOGGER_EMERG:
    case LOGGER_ALERT:
    case LOGGER_CRIT:
    case LOGGER_ERR: prio = ANDROID_LOG_ERROR; break;
    case LOGGER_WARNING: prio = ANDROID_LOG_WARN; break;
    case LOGGER_NOTICE:
    case LOGGER_INFO: prio = ANDROID_LOG_INFO; break;
    default: prio = ANDROID_LOG_DEBUG; break;
    }
    __android_log_write(prio, "UxPlay", msg);
}

/* ------------------------------------------------------------------ */
/* Java API                                                            */
/* ------------------------------------------------------------------ */

static void set_features(dnssd_t *dnssd, bool h265, bool pin) {
    /* same feature set as UxPlay's defaults (see uxplay.cpp start_dnssd) */
    /* bits 0 (video) and 4 (HTTP live streaming) enable "send video" (as uxplay -hls) */
    static const int bits_on[] = {0, 1, 2, 4, 5, 6, 7, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 25, 28, 30};
    static const int bits_off[] = {3, 8, 23, 24, 26, 27, 29, 31};
    for (size_t i = 0; i < sizeof(bits_on) / sizeof(bits_on[0]); i++) dnssd_set_airplay_features(dnssd, bits_on[i], 1);
    for (size_t i = 0; i < sizeof(bits_off) / sizeof(bits_off[0]); i++) dnssd_set_airplay_features(dnssd, bits_off[i], 0);
    dnssd_set_airplay_features(dnssd, 42, h265 ? 1 : 0);   /* screen multi codec (H.265) */
    dnssd_set_airplay_features(dnssd, 27, pin ? 1 : 0);    /* legacy pairing (PIN) */
}

static void stop_locked(JNIEnv *env) {
    if (g_dnssd) {
        dnssd_unregister_raop(g_dnssd);
        dnssd_unregister_airplay(g_dnssd);
    }
    if (g_raop) {
        raop_destroy(g_raop);   /* stops httpd and joins all worker threads */
        g_raop = NULL;
    }
    if (g_dnssd) {
        dnssd_destroy(g_dnssd);
        g_dnssd = NULL;
    }
    pthread_mutex_lock(&g_lock);
    if (g_server) {
        (*env)->DeleteGlobalRef(env, g_server);
        g_server = NULL;
    }
    pthread_mutex_unlock(&g_lock);
    g_port = 0;
}

JNIEXPORT jint JNICALL
Java_com_tvmirror_receiver_AirPlayServer_nativeStart(JNIEnv *env, jobject thiz, jstring jname, jbyteArray jhw,
                                                    jstring jkeyfile, jint width, jint height, jint fps,
                                                    jboolean h265, jboolean debug, jboolean pin,
                                                    jstring jlang) {
    if (g_raop) stop_locked(env);

    jclass cls = (*env)->GetObjectClass(env, thiz);
    m_register = (*env)->GetMethodID(env, cls, "onRegisterService",
                                     "(Ljava/lang/String;Ljava/lang/String;I[Ljava/lang/String;[Ljava/lang/String;)V");
    m_unregister = (*env)->GetMethodID(env, cls, "onUnregisterService", "(Ljava/lang/String;)V");
    m_video_format = (*env)->GetMethodID(env, cls, "onVideoFormat", "(ZII)V");
    m_video_frame = (*env)->GetMethodID(env, cls, "onVideoFrame", "([BZJ)V");
    m_audio_format = (*env)->GetMethodID(env, cls, "onAudioFormat", "(II)V");
    m_audio_frame = (*env)->GetMethodID(env, cls, "onAudioFrame", "([BIJ)V");
    m_volume = (*env)->GetMethodID(env, cls, "onVolume", "(F)V");
    m_conn_open = (*env)->GetMethodID(env, cls, "onConnectionOpened", "()V");
    m_conn_close = (*env)->GetMethodID(env, cls, "onConnectionClosed", "()V");
    m_client = (*env)->GetMethodID(env, cls, "onClientRequest", "(Ljava/lang/String;Ljava/lang/String;)V");
    m_reset = (*env)->GetMethodID(env, cls, "onConnectionReset", "(I)V");
    m_video_stopped = (*env)->GetMethodID(env, cls, "onVideoStopped", "()V");
    m_display_pin = (*env)->GetMethodID(env, cls, "onDisplayPin", "(Ljava/lang/String;)V");
    m_register_client = (*env)->GetMethodID(env, cls, "onRegisterClient",
                                            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    m_check_register = (*env)->GetMethodID(env, cls, "onCheckRegister", "(Ljava/lang/String;)Z");
    m_hls_play = (*env)->GetMethodID(env, cls, "onHlsPlay", "(Ljava/lang/String;F)V");
    m_hls_scrub = (*env)->GetMethodID(env, cls, "onHlsScrub", "(F)V");
    m_hls_rate = (*env)->GetMethodID(env, cls, "onHlsRate", "(F)V");
    m_hls_stop = (*env)->GetMethodID(env, cls, "onHlsStop", "()V");
    m_hls_stopped = (*env)->GetMethodID(env, cls, "onHlsStopped", "()V");
    m_hls_remove = (*env)->GetMethodID(env, cls, "onHlsPlaylistRemove", "()F");
    m_hls_info = (*env)->GetMethodID(env, cls, "onHlsPlaybackInfo", "()[D");
    (*env)->DeleteLocalRef(env, cls);
    if ((*env)->ExceptionCheck(env)) {
        check_exception(env);
        return -10;
    }

    pthread_mutex_lock(&g_lock);
    g_server = (*env)->NewGlobalRef(env, thiz);
    pthread_mutex_unlock(&g_lock);

    g_log_level = debug ? LOGGER_DEBUG : LOGGER_INFO;

    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    const char *keyfile = (*env)->GetStringUTFChars(env, jkeyfile, NULL);
    jsize hw_len = (*env)->GetArrayLength(env, jhw);
    char hw[6] = {0};
    if (hw_len != 6) {
        (*env)->ReleaseStringUTFChars(env, jname, name);
        (*env)->ReleaseStringUTFChars(env, jkeyfile, keyfile);
        stop_locked(env);
        return -1;
    }
    (*env)->GetByteArrayRegion(env, jhw, 0, 6, (jbyte *) hw);
    char mac[18];
    snprintf(mac, sizeof(mac), "%02x:%02x:%02x:%02x:%02x:%02x",
             (unsigned char) hw[0], (unsigned char) hw[1], (unsigned char) hw[2],
             (unsigned char) hw[3], (unsigned char) hw[4], (unsigned char) hw[5]);

    int ret = 0;
    int dnssd_error = 0;
    g_use_pin = pin ? true : false;
    if (jlang) {
        const char *lang = (*env)->GetStringUTFChars(env, jlang, NULL);
        if (lang && *lang) snprintf(g_lang, sizeof(g_lang), "%s", lang);
        if (lang) (*env)->ReleaseStringUTFChars(env, jlang, lang);
    }
    g_dnssd = dnssd_init(name, (int) strlen(name), hw, 6, g_use_pin ? 1 : 0, &dnssd_error);
    if (!g_dnssd || dnssd_error) {
        LOGE("dnssd_init failed: %d", dnssd_error);
        ret = -2;
        goto out;
    }
    set_features(g_dnssd, h265, g_use_pin);

    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.conn_init = cb_conn_init;
    cbs.conn_destroy = cb_conn_destroy;
    cbs.conn_reset = cb_conn_reset;
    cbs.conn_feedback = cb_conn_feedback;
    cbs.audio_process = cb_audio_process;
    cbs.video_process = cb_video_process;
    cbs.audio_flush = cb_audio_flush;
    cbs.video_flush = cb_video_flush;
    cbs.video_pause = cb_video_pause;
    cbs.video_resume = cb_video_resume;
    cbs.audio_set_client_volume = cb_audio_set_client_volume;
    cbs.audio_set_volume = cb_audio_set_volume;
    cbs.audio_get_format = cb_audio_get_format;
    cbs.audio_set_metadata = cb_audio_set_metadata;
    cbs.audio_set_coverart = cb_audio_set_coverart;
    cbs.audio_stop_coverart_rendering = cb_audio_stop_coverart;
    cbs.audio_set_progress = cb_audio_set_progress;
    cbs.report_client_request = cb_report_client_request;
    cbs.display_pin = cb_display_pin;
    cbs.register_client = cb_register_client;
    cbs.check_register = cb_check_register;
    cbs.passwd = cb_passwd;
    cbs.export_dacp = cb_export_dacp;
    cbs.video_reset = cb_video_reset;
    cbs.video_set_codec_and_size = cb_video_set_codec_and_size;
    cbs.get_custom_profile = cb_get_custom_profile;
    cbs.on_video_play = cb_on_video_play;
    cbs.on_video_scrub = cb_on_video_scrub;
    cbs.on_video_rate = cb_on_video_rate;
    cbs.on_video_stop = cb_on_video_stop;
    cbs.on_video_acquire_playback_info = cb_on_video_acquire_playback_info;
    cbs.on_video_playlist_remove = cb_on_video_playlist_remove;

    g_raop = raop_init(&cbs);
    if (!g_raop) {
        LOGE("raop_init failed");
        ret = -3;
        goto out;
    }
    raop_set_log_callback(g_raop, log_callback, NULL);
    raop_set_log_level(g_raop, g_log_level);
    if (raop_init2(g_raop, 1, mac, keyfile)) {
        LOGE("raop_init2 failed");
        free(g_raop);   /* as in uxplay.cpp */
        g_raop = NULL;
        ret = -4;
        goto out;
    }
    if (width > 0) raop_set_plist(g_raop, "width", width);
    if (height > 0) raop_set_plist(g_raop, "height", height);
    if (fps > 0) {
        raop_set_plist(g_raop, "refreshRate", fps);
        raop_set_plist(g_raop, "maxFPS", fps);
    }
    rotate_pin_locked();
    raop_set_plist(g_raop, "hls", 1);
    /* the HLS playlist filter needs the system language (uxplay.cpp sets it from $LANGUAGE/$LANG);
     * without it select_master_playlist_language() crashes on a NULL string */
    raop_set_lang(g_raop, g_lang, NULL, g_lang);

    unsigned short tcp[3] = {0, 0, 0};
    unsigned short udp[3] = {0, 0, 0};
    raop_set_tcp_ports(g_raop, tcp);
    raop_set_udp_ports(g_raop, udp);

    g_port = raop_get_port(g_raop);
    if (raop_start_httpd(g_raop, &g_port) < 0) {
        LOGE("raop_start_httpd failed");
        ret = -5;
        goto out;
    }
    raop_set_port(g_raop, g_port);
    raop_set_dnssd(g_raop, g_dnssd);   /* also hands the public key to dnssd */

    if (dnssd_register_raop(g_dnssd, g_port) || dnssd_register_airplay(g_dnssd, g_port)) {
        LOGE("dnssd registration failed");
        ret = -6;
        goto out;
    }
    LOGI("AirPlay server running on port %u", g_port);
    ret = g_port;

out:
    (*env)->ReleaseStringUTFChars(env, jname, name);
    (*env)->ReleaseStringUTFChars(env, jkeyfile, keyfile);
    if (ret < 0) stop_locked(env);
    return ret;
}

JNIEXPORT void JNICALL
Java_com_tvmirror_receiver_AirPlayServer_nativeStop(JNIEnv *env, jobject thiz) {
    (void) thiz;
    stop_locked(env);
}

/* called (from a Java worker thread) after conn_reset: drop all connections, restart httpd */
JNIEXPORT void JNICALL
Java_com_tvmirror_receiver_AirPlayServer_nativeResetConnections(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    if (!g_raop) return;
    raop_stop_httpd(g_raop);
    raop_remove_known_connections(g_raop);
    unsigned short port = g_port;
    raop_start_httpd(g_raop, &port);
    raop_set_port(g_raop, port);
    if (port != g_port) {
        LOGI("httpd restarted on new port %u (was %u)", port, g_port);
        g_port = port;
        if (g_dnssd) {
            dnssd_unregister_raop(g_dnssd);
            dnssd_unregister_airplay(g_dnssd);
            dnssd_register_raop(g_dnssd, port);
            dnssd_register_airplay(g_dnssd, port);
        }
    }
}

/* called after the PIN was shown for a while without a device pairing */
JNIEXPORT void JNICALL
Java_com_tvmirror_receiver_AirPlayServer_nativeRotatePin(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    rotate_pin_locked();
}
