package com.ccrstech.openandroiddex.wmd;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

/**
 * v20.25: the phone's gravity orientation, for mirror mode's "follow phone gravity"
 * external rotation. Uses the accelerometer directly (same quarter logic as
 * android.view.OrientationEventListener) so it follows the phone's physical attitude even
 * when the phone's own display rotation is locked by a foreground app or the system.
 *
 * <p>Sensor events arrive on their own HandlerThread; callbacks call
 * {@link DisplayMirror#onPhoneGravityQuarter(int)}.
 */
final class MirrorOrientation {

    interface Listener {
        void onQuarter(int quarter);
    }

    private static Listener listener;
    private static volatile int lastQuarter = -1;
    private static HandlerThread thread;
    private static SensorManager sensorManager;
    private static SensorEventListener sensorListener;
    private static int pendingQuarter = -1;
    private static int pendingCount;

    private MirrorOrientation() {
    }

    /** Starts the accelerometer listener once; safe to call repeatedly. */
    static synchronized void start(Listener l) {
        listener = l;
        if (thread != null) return;
        try {
            final Context ctx = PhoneContext.get();
            thread = new HandlerThread("oad-mirror-orient");
            thread.start();
            final Handler h = new Handler(thread.getLooper());
            h.post(() -> {
                try {
                    sensorManager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
                    Sensor accel = sensorManager == null ? null
                            : sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                    if (accel == null) {
                        System.out.println("mirror orient: no accelerometer");
                        System.out.flush();
                        return;
                    }
                    sensorListener = new SensorEventListener() {
                        @Override
                        public void onSensorChanged(SensorEvent event) {
                            handleSensor(event.values);
                        }

                        @Override
                        public void onAccuracyChanged(Sensor sensor, int accuracy) {
                        }
                    };
                    sensorManager.registerListener(sensorListener, accel,
                            SensorManager.SENSOR_DELAY_NORMAL, h);
                    System.out.println("mirror orient: accelerometer listening");
                    System.out.flush();
                } catch (Throwable t) {
                    System.out.println("mirror orient: sensor start failed " + t);
                    System.out.flush();
                }
            });
        } catch (Throwable t) {
            System.out.println("mirror orient: no sensor service (" + t + ")");
            System.out.flush();
        }
    }

    /** Last stable quarter (0=portrait, 1=90, 2=180, 3=270), or -1 before the first reading. */
    static int lastQuarter() {
        return lastQuarter;
    }

    /** Same math as AOSP OrientationEventListener.SensorEventListenerImpl.onSensorChanged. */
    private static void handleSensor(float[] values) {
        try {
            if (values == null || values.length < 3) return;
            float X = -values[0];
            float Y = -values[1];
            float Z = -values[2];
            float magnitude = X * X + Y * Y;
            if (magnitude * 4 < Z * Z) return;
            float oneEightyOverPi = 57.29577957855f;
            float angle = (float) Math.atan2(-Y, X) * oneEightyOverPi;
            int degrees = 90 - (int) Math.round(angle);
            while (degrees >= 360) degrees -= 360;
            while (degrees < 0) degrees += 360;
            int q = ((degrees + 45) / 90) % 4;
            if (q == lastQuarter) {
                pendingQuarter = -1;
                pendingCount = 0;
                return;
            }
            if (q != pendingQuarter) {
                pendingQuarter = q;
                pendingCount = 1;
                return;
            }
            if (++pendingCount < 3) return;   // ~600 ms at NORMAL rate: ignore transients
            lastQuarter = q;
            pendingQuarter = -1;
            pendingCount = 0;
            System.out.println("mirror orient: degrees=" + degrees + " quarter=" + q);
            System.out.flush();
            Listener l = listener;
            if (l != null) l.onQuarter(q);
        } catch (Throwable t) {
            System.out.println("mirror orient: " + t);
        }
    }

    /** Debug/test injection: feed a gravity angle (0/90/180/270...) as if the sensor saw it. */
    static void injectDegrees(int degrees) {
        int d = ((degrees % 360) + 360) % 360;
        int q = ((d + 45) / 90) % 4;
        lastQuarter = q;
        pendingQuarter = -1;
        pendingCount = 0;
        System.out.println("mirror orient: injected degrees=" + d + " quarter=" + q);
        System.out.flush();
        Listener l = listener;
        if (l != null) l.onQuarter(q);
    }
}
