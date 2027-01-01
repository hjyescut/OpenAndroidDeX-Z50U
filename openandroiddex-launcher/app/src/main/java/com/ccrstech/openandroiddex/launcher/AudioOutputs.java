package com.ccrstech.openandroiddex.launcher;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

/**
 * v20.26: audio-output choices for the cast bars (phone 投屏中心 and the
 * external mirror panel). Speaker and HDMI use the Z50U AudioSystem force-use
 * switch through wmd (AUDIOOUT); headsets / Bluetooth / USB audio / the touch
 * monitor's USB speaker are routed with the media product-strategy pin
 * (AUDIOROUTE). Device lists come from AudioManager's connected outputs.
 */
final class AudioOutputs {

    static final int KIND_AUTO = 0;
    static final int KIND_SPEAKER = 1;
    static final int KIND_HDMI = 2;
    static final int KIND_DEVICE = 3;

    static final String KEY_PICK = "cast_audio_pick";
    static final String KEY_PICK_LABEL = "cast_audio_pick_label";

    static final class Out {
        int kind;
        int type;
        String address = "";
        String label = "";
        String id = "";
    }

    private AudioOutputs() {
    }

    private static Out simple(int kind, String id, String label) {
        Out o = new Out();
        o.kind = kind;
        o.id = id;
        o.label = label;
        return o;
    }

    static List<Out> list(Context ctx) {
        List<Out> out = new ArrayList<>();
        out.add(simple(KIND_AUTO, "auto", "自动（系统默认）"));
        out.add(simple(KIND_SPEAKER, "speaker", "手机扬声器"));
        out.add(simple(KIND_HDMI, "hdmi", "外接屏 / HDMI"));
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return out;
            for (AudioDeviceInfo dev : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int type = dev.getType();
                if (!listable(type)) continue;
                String address = "";
                if (Build.VERSION.SDK_INT >= 28) {
                    address = dev.getAddress() == null ? "" : dev.getAddress();
                }
                String name = "";
                CharSequence product = dev.getProductName();
                if (product != null) name = product.toString().trim();
                if (name.isEmpty()) name = fallbackName(ctx, type);
                boolean dup = false;
                for (Out have : out) {
                    if (have.kind != KIND_DEVICE) continue;
                    if (have.label.equalsIgnoreCase(name) && have.address.equals(address)) {
                        dup = true;
                        break;
                    }
                }
                if (dup) continue;
                Out o = new Out();
                o.kind = KIND_DEVICE;
                o.type = type;
                o.address = address;
                o.label = name;
                o.id = "route:" + type + ":" + address;
                out.add(o);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static boolean listable(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_HEARING_AID:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_LINE_DIGITAL:
                return true;
            default:
                return false;
        }
    }

    private static String fallbackName(Context ctx, int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_LINE_DIGITAL:
                return "有线音频设备";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
                return "USB 音频设备";
            default:
                return "蓝牙音频设备";
        }
    }

    static String selectedId(Context ctx) {
        try {
            String id = DexPrefs.getString(ctx, KEY_PICK, "auto");
            return id == null || id.isEmpty() ? "auto" : id;
        } catch (Throwable t) {
            return "auto";
        }
    }

    static Out find(List<Out> list, String id) {
        for (Out o : list) {
            if (o.id.equals(id)) return o;
        }
        return null;
    }

    static String selectedLabel(Context ctx, List<Out> list) {
        String id = selectedId(ctx);
        Out o = find(list, id);
        if (o != null) return o.label;
        if (id.startsWith("route:")) return "已保存的设备未连接（使用系统默认）";
        return "自动（系统默认）";
    }

    static void remember(Context ctx, Out o) {
        try {
            DexPrefs.put(ctx, KEY_PICK, o.id);
            DexPrefs.put(ctx, KEY_PICK_LABEL, o.label);
            DexMedia.setAudioMode(ctx, DexMedia.AUDIO_PHONE);
        } catch (Throwable ignored) {
        }
    }

    /** Runs on the WmClient thread; true when the daemon accepted the switch. */
    static boolean apply(WmClient wm, Out o) {
        if (wm == null || o == null) return false;
        switch (o.kind) {
            case KIND_AUTO: {
                boolean a = wm.audioOut("auto") != null;
                boolean b = wm.audioRouteClear();
                return a || b;
            }
            case KIND_SPEAKER: {
                boolean a = wm.audioOut("speaker") != null;
                wm.audioRouteClear();
                return a;
            }
            case KIND_HDMI: {
                boolean a = wm.audioOut("hdmi") != null;
                wm.audioRouteClear();
                return a;
            }
            default: {
                wm.audioOut("auto");
                return wm.audioRoute(o.type, o.address);
            }
        }
    }
}
