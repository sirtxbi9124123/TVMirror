/*
 * Android backend for UxPlay's dnssd interface.
 *
 * Instead of running an own mDNS responder on UDP 5353 (which collides with
 * the system's mDNS daemon on Android), the services are handed to Java and
 * registered with Android's NsdManager. The TXT records are also kept as raw
 * DNS-TXT bytes, because raop_handlers.h returns them in the /info response.
 *
 * Licensed under the GNU LGPL 2.1 or later (same as UxPlay's lib/dnssd*).
 */

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "dnssd.h"
#include "dnssdint.h"
#include "global.h"
#include "utils.h"

#include "android_bridge.h"

#define MAX_TXT_ENTRIES 24
#define MAX_TXT_BYTES   1024
#define MAX_NAME        256

typedef struct txt_record_s {
    int count;
    char keys[MAX_TXT_ENTRIES][32];
    char values[MAX_TXT_ENTRIES][128];
    unsigned char bytes[MAX_TXT_BYTES];
    int length;
} txt_record_t;

typedef struct dnssd_private_s {
    txt_record_t raop;
    txt_record_t airplay;
    char raop_name[MAX_NAME];
    char airplay_name[MAX_NAME];
    int raop_registered;
    int airplay_registered;
} dnssd_private_t;

static int txt_add(txt_record_t *txt, const char *key, const char *value) {
    if (!value) value = "";
    size_t klen = strlen(key), vlen = strlen(value);
    size_t entry = klen + 1 + vlen;
    if (txt->count >= MAX_TXT_ENTRIES || entry > 255 ||
        klen >= sizeof(txt->keys[0]) || vlen >= sizeof(txt->values[0]) ||
        txt->length + 1 + (int) entry > MAX_TXT_BYTES) {
        return -1;
    }
    snprintf(txt->keys[txt->count], sizeof(txt->keys[0]), "%s", key);
    snprintf(txt->values[txt->count], sizeof(txt->values[0]), "%s", value);
    txt->count++;

    txt->bytes[txt->length++] = (unsigned char) entry;
    memcpy(txt->bytes + txt->length, key, klen);
    txt->length += (int) klen;
    txt->bytes[txt->length++] = '=';
    memcpy(txt->bytes + txt->length, value, vlen);
    txt->length += (int) vlen;
    return 0;
}

static void txt_reset(txt_record_t *txt) {
    txt->count = 0;
    txt->length = 0;
}

static int build_raop_txt(dnssd_t *pub) {
    dnssd_private_t *d = (dnssd_private_t *) pub->dnssd_private;
    char features[24];
    const char *pw = "false";
    const char *sf = RAOP_SF;
    switch (pub->pin_pw) {
    case 1: pw = "true"; sf = "0x8c"; break;
    case 2:
    case 3: pw = "true"; sf = "0x84"; break;
    default: break;
    }
    snprintf(features, sizeof(features), "0x%X,0x%X", pub->features1, pub->features2);
    txt_reset(&d->raop);
    return txt_add(&d->raop, "ch", RAOP_CH) ||
           txt_add(&d->raop, "cn", RAOP_CN) ||
           txt_add(&d->raop, "da", RAOP_DA) ||
           txt_add(&d->raop, "et", RAOP_ET) ||
           txt_add(&d->raop, "vv", RAOP_VV) ||
           txt_add(&d->raop, "ft", features) ||
           txt_add(&d->raop, "am", GLOBAL_MODEL) ||
           txt_add(&d->raop, "md", RAOP_MD) ||
           txt_add(&d->raop, "rhd", RAOP_RHD) ||
           txt_add(&d->raop, "pw", pw) ||
           txt_add(&d->raop, "sr", RAOP_SR) ||
           txt_add(&d->raop, "ss", RAOP_SS) ||
           txt_add(&d->raop, "sv", RAOP_SV) ||
           txt_add(&d->raop, "tp", RAOP_TP) ||
           txt_add(&d->raop, "txtvers", RAOP_TXTVERS) ||
           txt_add(&d->raop, "sf", sf) ||
           txt_add(&d->raop, "vs", RAOP_VS) ||
           txt_add(&d->raop, "vn", RAOP_VN) ||
           txt_add(&d->raop, "pk", pub->pk);
}

static int build_airplay_txt(dnssd_t *pub) {
    dnssd_private_t *d = (dnssd_private_t *) pub->dnssd_private;
    char device_id[3 * MAX_HWADDR_LEN];
    char features[24];
    if (utils_hwaddr_airplay(device_id, sizeof(device_id), pub->hw_addr, pub->hw_addr_len) < 0) {
        return -1;
    }
    snprintf(features, sizeof(features), "0x%X,0x%X", pub->features1, pub->features2);
    txt_reset(&d->airplay);
    return txt_add(&d->airplay, "deviceid", device_id) ||
           txt_add(&d->airplay, "features", features) ||
           txt_add(&d->airplay, "pw", pub->pin_pw ? "true" : "false") ||
           txt_add(&d->airplay, "flags", "0x4") ||
           txt_add(&d->airplay, "model", GLOBAL_MODEL) ||
           txt_add(&d->airplay, "pk", pub->pk) ||
           txt_add(&d->airplay, "pi", AIRPLAY_PI) ||
           txt_add(&d->airplay, "srcvers", AIRPLAY_SRCVERS) ||
           txt_add(&d->airplay, "vv", AIRPLAY_VV);
}

void *dnssd_private_init(dnssd_t *pub, int *error) {
    char hwaddr[2 * MAX_HWADDR_LEN + 1];
    if (error) *error = DNSSD_ERROR_NOERROR;
    dnssd_private_t *d = (dnssd_private_t *) calloc(1, sizeof(dnssd_private_t));
    if (!d) {
        if (error) *error = DNSSD_ERROR_OUTOFMEM;
        return NULL;
    }
    if (utils_hwaddr_raop(hwaddr, sizeof(hwaddr), pub->hw_addr, pub->hw_addr_len) < 0) {
        free(d);
        if (error) *error = DNSSD_ERROR_HWADDRLEN;
        return NULL;
    }
    snprintf(d->raop_name, sizeof(d->raop_name), "%s@%s", hwaddr, pub->name);
    snprintf(d->airplay_name, sizeof(d->airplay_name), "%s", pub->name);
    return d;
}

static void register_service(const char *type, const char *name, unsigned short port, const txt_record_t *txt) {
    const char *keys[MAX_TXT_ENTRIES];
    const char *values[MAX_TXT_ENTRIES];
    for (int i = 0; i < txt->count; i++) {
        keys[i] = txt->keys[i];
        values[i] = txt->values[i];
    }
    android_dnssd_register(type, name, port, keys, values, txt->count);
}

int dnssd_register_raop(dnssd_t *pub, unsigned short port) {
    assert(pub && pub->dnssd_private);
    dnssd_private_t *d = (dnssd_private_t *) pub->dnssd_private;
    if (build_raop_txt(pub)) return -1;
    register_service("_raop._tcp", d->raop_name, port, &d->raop);
    d->raop_registered = 1;
    return 0;
}

int dnssd_register_airplay(dnssd_t *pub, unsigned short port) {
    assert(pub && pub->dnssd_private);
    dnssd_private_t *d = (dnssd_private_t *) pub->dnssd_private;
    if (build_airplay_txt(pub)) return -1;
    register_service("_airplay._tcp", d->airplay_name, port, &d->airplay);
    d->airplay_registered = 1;
    return 0;
}

void dnssd_unregister_raop(dnssd_t *pub) {
    dnssd_private_t *d = (dnssd_private_t *) pub->dnssd_private;
    if (d && d->raop_registered) {
        android_dnssd_unregister("_raop._tcp");
        d->raop_registered = 0;
    }
}

void dnssd_unregister_airplay(dnssd_t *pub) {
    dnssd_private_t *d = (dnssd_private_t *) pub->dnssd_private;
    if (d && d->airplay_registered) {
        android_dnssd_unregister("_airplay._tcp");
        d->airplay_registered = 0;
    }
}

void dnssd_private_unregister(void *priv) {
    dnssd_private_t *d = (dnssd_private_t *) priv;
    if (!d) return;
    if (d->raop_registered) {
        android_dnssd_unregister("_raop._tcp");
        d->raop_registered = 0;
    }
    if (d->airplay_registered) {
        android_dnssd_unregister("_airplay._tcp");
        d->airplay_registered = 0;
    }
}

void dnssd_private_destroy(void *priv) {
    if (priv) {
        dnssd_private_unregister(priv);
        free(priv);
    }
}

const char *dnssd_get_raop_txt(dnssd_t *pub, int *length) {
    dnssd_private_t *d = (dnssd_private_t *) pub->dnssd_private;
    *length = d->raop.length;
    return (const char *) d->raop.bytes;
}

const char *dnssd_get_airplay_txt(dnssd_t *pub, int *length) {
    dnssd_private_t *d = (dnssd_private_t *) pub->dnssd_private;
    *length = d->airplay.length;
    return (const char *) d->airplay.bytes;
}

int dnssd_get_service_fd(dnssd_t *pub, int service) {
    (void) pub; (void) service;
    return -1;
}

int dnssd_process_service(dnssd_t *pub, int service) {
    (void) pub; (void) service;
    return 0;
}

void dnssd_error_text(int *error, const char *appname) {
    (void) appname;
    android_log_error("dnssd (Android NsdManager backend) error %d", error ? *error : -1);
}
