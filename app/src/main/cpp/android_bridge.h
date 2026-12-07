#ifndef ANDROID_BRIDGE_H
#define ANDROID_BRIDGE_H

/* Functions implemented in airplay_jni.c and used by dnssd_android.c */

void android_dnssd_register(const char *type, const char *name, unsigned short port,
                            const char **keys, const char **values, int count);
void android_dnssd_unregister(const char *type);
void android_log_error(const char *fmt, ...);

#endif
