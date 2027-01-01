package com.ccrstech.openandroiddex.wmd;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.util.Base64;
import android.view.Surface;
import android.view.SurfaceControl;

/**
 * v20.25: images for the external mirror-mode cast bar, drawn by the launcher into bitmaps
 * (so Chinese text and rounded styling need no font in wmd) and composited on a
 * SurfaceFlinger root layer above the mirror layer (z = MIRROR_LAYER_Z + 1/2).
 *
 * <p>Why not ordinary windows: the mirror picture is a root SF layer above every
 * WindowManager window (see DisplayMirror.MIRROR_LAYER_Z); its own cast bar windows are
 * visible only when the layer is lowered, which hides the mirror. Drawing the bar images
 * here keeps the mirror on top of WMS while the bar sits on top of the mirror. Touches are
 * routed by the launcher's transparent MirrorInput overlay (it owns the same rectangles).
 */
final class MirrorBarOverlay {

    private static final int BASE_Z = 100001;
    private static final String[] NAMES = {"OAD mirror bar tab", "OAD mirror bar panel"};
    private static final SurfaceControl[] LAYERS = new SurfaceControl[2];
    private static final Surface[] SURFACES = new Surface[2];

    private MirrorBarOverlay() {
    }

    /** Show png at (x,y,w,h) on display layerStack; png == null/""/"-" clears the slot. */
    static synchronized String set(int slot, int layerStack, int x, int y, int w, int h,
                                   String b64) {
        if (slot < 0 || slot > 1) return "ERR slot";
        if (b64 == null || b64.isEmpty() || "-".equals(b64)) {
            release(slot);
            return "OK";
        }
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) return "ERR size";
        Bitmap bmp = null;
        SurfaceControl l = null;
        Surface s = null;
        try {
            byte[] png = Base64.decode(b64, Base64.DEFAULT);
            bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (bmp == null) return "ERR bad image";
            release(slot);
            l = new SurfaceControl.Builder()
                    .setName(NAMES[slot])
                    .setBufferSize(w, h)
                    .setFormat(PixelFormat.RGBA_8888)
                    .setOpaque(false)
                    .setHidden(false)
                    .build();
            s = new Surface(l);
            Canvas c = s.lockCanvas(null);
            try {
                c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
                c.drawBitmap(bmp, 0, 0, null);
            } finally {
                s.unlockCanvasAndPost(c);
            }
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            try {
                Refl.callSig(t, "setLayerStack",
                        new Class<?>[]{SurfaceControl.class, int.class}, l, layerStack);
            } catch (Throwable ignored) {
            }
            t.setLayer(l, BASE_Z + slot);
            t.setPosition(l, x, y);
            try {
                if (Refl.hasMethod(SurfaceControl.Transaction.class, "setTrustedOverlay",
                        SurfaceControl.class, boolean.class)) {
                    Refl.callSig(t, "setTrustedOverlay",
                            new Class<?>[]{SurfaceControl.class, boolean.class}, l, true);
                }
            } catch (Throwable ignored) {
            }
            t.apply();
            LAYERS[slot] = l;
            SURFACES[slot] = s;
            System.out.println("mirror bar: slot=" + slot + " at " + x + "," + y + " " + w + "x" + h);
            System.out.flush();
            return "OK";
        } catch (Throwable e) {
            try {
                if (s != null) s.release();
                if (l != null) l.release();
            } catch (Throwable ignored) {
            }
            return "ERR " + e;
        } finally {
            if (bmp != null) bmp.recycle();
        }
    }

    static synchronized void clear() {
        release(0);
        release(1);
    }

    private static void release(int slot) {
        SurfaceControl l = LAYERS[slot];
        Surface s = SURFACES[slot];
        LAYERS[slot] = null;
        SURFACES[slot] = null;
        if (l != null) {
            try {
                l.release();
            } catch (Throwable ignored) {
            }
        }
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
    }
}
