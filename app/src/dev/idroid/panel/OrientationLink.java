// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.FileObserver;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Two-way screen orientation bridge with guest idroid-installd (guest/installer/idroid-installd.m):
 * - Host -> Guest: writes the physical device orientation (1=Portrait, 2=UpsideDown,
 *   3=LandscapeLeft, 4=LandscapeRight) into /private/var/idroid/orient/device and pokes
 *   .wake so backboardd rotates SpringBoard and apps.
 * - Guest -> Host: watches /private/var/idroid/orient/ui to learn the active iOS/iPadOS
 *   interface orientation so portrait-only apps and Rotation Lock stay upright instead of sideways.
 */
final class OrientationLink {
    private static final String TAG = "OrientationLink";
    private static final String DEV_NAME = "device";
    private static final String WAKE_NAME = ".wake";
    private static final String UI_NAME = "ui";

    static final int PORTRAIT = 1;
    static final int PORTRAIT_UPSIDE_DOWN = 2;
    static final int LANDSCAPE_LEFT = 3;
    static final int LANDSCAPE_RIGHT = 4;

    interface Listener {
        void onUiOrientation(int orientation);
    }

    private static final ExecutorService writer = Executors.newSingleThreadExecutor();

    private static File dir(Context c, Device device) {
        // Dedicated subdirectory so our FileObserver never collides with HomeReady's watch on private/var/idroid.
        return new File(device.root(c), "private/var/idroid/orient");
    }

    /** Clears stale UI orientation from a previous boot. */
    static void forget(Context c, Device device) {
        new File(dir(c, device), UI_NAME).delete();
    }

    private final File dir;
    private final Listener listener;
    private FileObserver observer;
    private int lastDeviceOrient = 0;
    private int lastUiOrient = PORTRAIT;

    OrientationLink(Context c, Device device, Listener listener) {
        this.dir = dir(c, device);
        this.listener = listener;
    }

    @SuppressWarnings("deprecation")  // FileObserver(String, int) works from API 26
    synchronized void start() {
        stop();
        dir.mkdirs();
        observer = new FileObserver(dir.getPath(),
                FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE | FileObserver.CREATE) {
            @Override
            public void onEvent(int event, String path) {
                if (UI_NAME.equals(path)) readUiOrientation();
            }
        };
        observer.startWatching();
        readUiOrientation();
        if (lastDeviceOrient >= 1 && lastDeviceOrient <= 4) {
            final int o = lastDeviceOrient;
            writer.execute(() -> writeDeviceOrientation(o));
        }
    }

    synchronized void stop() {
        if (observer != null) observer.stopWatching();
        observer = null;
    }

    synchronized void setDeviceOrientation(int orientation) {
        if (orientation < 1 || orientation > 4) return;
        if (orientation == lastDeviceOrient) return;
        lastDeviceOrient = orientation;
        final int o = orientation;
        writer.execute(() -> writeDeviceOrientation(o));
    }

    private void writeDeviceOrientation(int orientation) {
        try {
            dir.mkdirs();
            File part = new File(dir, DEV_NAME + ".part");
            File target = new File(dir, DEV_NAME);
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write((orientation + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            if (!part.renameTo(target)) {
                Log.w(TAG, "cannot rename " + part);
                return;
            }
            wake(new File(dir, WAKE_NAME));
        } catch (IOException e) {
            Log.w(TAG, "cannot write device orientation: " + e.getMessage());
        }
    }

    private static void wake(File fifo) {
        try {
            FileDescriptor fd = Os.open(fifo.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
            try {
                Os.write(fd, new byte[] {'\n'}, 0, 1);
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException | IOException ignored) {
            // Guest daemon not running yet; it reads device orientation on startup.
        }
    }

    private void readUiOrientation() {
        File f = new File(dir, UI_NAME);
        if (!f.isFile()) return;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16];
            int n = in.read(buf);
            if (n <= 0) return;
            String s = new String(buf, 0, n, StandardCharsets.US_ASCII).trim();
            int orient = Integer.parseInt(s);
            if (orient < 1 || orient > 4) return;
            synchronized (this) {
                if (orient == lastUiOrient) return;
                lastUiOrient = orient;
            }
            Log.i(TAG, "guest UI orientation -> " + orient);
            listener.onUiOrientation(orient);
        } catch (IOException | NumberFormatException ignored) {
        }
    }
}
