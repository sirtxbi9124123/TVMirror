package com.tvmirror.receiver;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/** Stored settings of the receiver. */
final class Prefs {

    private static final String FILE = "settings";
    private static final String KEY_NAME = "name";
    private static final String KEY_HW = "hwaddr";
    private static final String KEY_ALWAYS_ON = "always_on";
    private static final String KEY_AUTO_OPEN = "auto_open";
    private static final String KEY_REQUIRE_PIN = "require_pin";
    private static final String KEY_DEVICES = "known_devices";

    /** A device that entered the PIN once. */
    static final class Device {
        final String publicKey;
        final String name;
        final String deviceId;
        final long addedAt;

        Device(String publicKey, String name, String deviceId, long addedAt) {
            this.publicKey = publicKey;
            this.name = name;
            this.deviceId = deviceId;
            this.addedAt = addedAt;
        }
    }

    private Prefs() {
    }

    private static SharedPreferences p(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** Receiver keeps running in the background while the box is on, started at boot. */
    static boolean alwaysOn(Context c) {
        return p(c).getBoolean(KEY_ALWAYS_ON, true);
    }

    static void setAlwaysOn(Context c, boolean on) {
        p(c).edit().putBoolean(KEY_ALWAYS_ON, on).apply();
    }

    /** On a new connection: wake the box (which turns the TV on via HDMI-CEC) and open the picture. */
    static boolean autoOpen(Context c) {
        return p(c).getBoolean(KEY_AUTO_OPEN, true);
    }

    static void setAutoOpen(Context c, boolean on) {
        p(c).edit().putBoolean(KEY_AUTO_OPEN, on).apply();
    }

    /** New devices must enter a PIN shown on the TV the first time they connect. */
    static boolean requirePin(Context c) {
        return p(c).getBoolean(KEY_REQUIRE_PIN, true);
    }

    static void setRequirePin(Context c, boolean on) {
        p(c).edit().putBoolean(KEY_REQUIRE_PIN, on).apply();
    }

    static synchronized List<Device> devices(Context c) {
        List<Device> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(p(c).getString(KEY_DEVICES, "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                out.add(new Device(o.getString("pk"), o.optString("name"), o.optString("id"), o.optLong("t")));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void saveDevices(Context c, List<Device> list) {
        JSONArray a = new JSONArray();
        try {
            for (Device d : list) {
                a.put(new JSONObject().put("pk", d.publicKey).put("name", d.name).put("id", d.deviceId)
                        .put("t", d.addedAt));
            }
        } catch (Exception ignored) {
        }
        p(c).edit().putString(KEY_DEVICES, a.toString()).commit();
    }

    static synchronized boolean isKnown(Context c, String publicKey) {
        for (Device d : devices(c)) {
            if (d.publicKey.equals(publicKey)) return true;
        }
        return false;
    }

    static synchronized void addDevice(Context c, String publicKey, String name, String deviceId) {
        List<Device> list = devices(c);
        for (int i = list.size() - 1; i >= 0; i--) {
            Device d = list.get(i);
            // a device that pairs again (e.g. after "forget") replaces its old entry
            if (d.publicKey.equals(publicKey) || (!deviceId.isEmpty() && d.deviceId.equals(deviceId))) {
                list.remove(i);
            }
        }
        String clean = name == null ? "" : name.replace('\n', ' ').replace('\r', ' ').trim();
        list.add(new Device(publicKey, clean, deviceId, System.currentTimeMillis()));
        saveDevices(c, list);
    }

    static synchronized void removeDevice(Context c, String publicKey) {
        List<Device> list = devices(c);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).publicKey.equals(publicKey)) list.remove(i);
        }
        saveDevices(c, list);
    }

    static synchronized void clearDevices(Context c) {
        saveDevices(c, new ArrayList<>());
    }

    static void setName(Context c, String name) {
        p(c).edit().putString(KEY_NAME, name == null ? null : name.trim()).apply();
    }

    static String serverName(Context c) {
        String deviceName = Settings.Global.getString(c.getContentResolver(), Settings.Global.DEVICE_NAME);
        if (deviceName == null || deviceName.trim().isEmpty()) deviceName = Build.MODEL;
        String name = p(c).getString(KEY_NAME, null);
        if (name == null || name.trim().isEmpty()) name = deviceName;
        // mDNS labels: keep it simple (no dots, max 63 bytes)
        name = name.replace('.', ' ').trim();
        if (name.length() > 50) name = name.substring(0, 50);
        // Android 14's mDNS advertiser never finishes registering a service whose name equals
        // the one the box already uses for its own services (e.g. _androidtvremote2), so the
        // AirPlay name must differ from the device name.
        if (name.equalsIgnoreCase(deviceName.replace('.', ' ').trim())) name = name + " AirPlay";
        return name;
    }

    /** A random, locally administered MAC address, stored once (Android hides the real one). */
    static byte[] hwAddr(Context c) {
        String s = p(c).getString(KEY_HW, null);
        if (s == null || s.length() != 12) {
            byte[] b = new byte[6];
            new SecureRandom().nextBytes(b);
            b[0] = (byte) ((b[0] & 0xFE) | 0x02);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            s = sb.toString();
            p(c).edit().putString(KEY_HW, s).apply();
        }
        byte[] out = new byte[6];
        for (int i = 0; i < 6; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }
}
