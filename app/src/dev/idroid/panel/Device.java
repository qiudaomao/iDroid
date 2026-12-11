// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The devices this app can be: an iPhone, an iPad, an Apple Watch, or a Mac. Each has its own
 * firmware (one build, for one model; tools/fwprep/install.go has the same members) and its
 * own place under files/: the phone's is files/ itself, the iPad's files/ipados/, the
 * watch's files/watch/, and the Mac's files/macos/. One runs at a time; files/device names
 * the selected model (absent for the phone).
 */
enum Device {
    PHONE("iPhone14,7", "D27AP", "iPhone 14", "iOS", "27.2.1", "24B156", null,
            "https://updates.cdn-apple.com/2026FallFCS/c88fcdd7-5c0b-4f57-81f3-42fc081327fc/"
                    + "iPhone14,7_27.2.1_24B156_Restore.ipsw",
            11435790353L,
            new String[] {"Firmware/all_flash/DeviceTree.d27ap.im4p", "141-09773-235.dmg.aea", "141-10327-223.dmg.aea"},
            new long[] {51588L, 2415919104L, 8388608000L},
            new long[] {14_487_942_246L, 7_641_786_443L, 1_500_000_000L, 10_000_000L, 300_000_000L},
            50_000_000_000L, 1170, 2532, 460),
    /** iPad mini (6th gen, A15 Bionic, J310AP). */
    IPAD("iPad14,1", "J310AP", "iPad mini (6th gen)", "iPadOS", "27.2.1", "24B156", "ipados",
            "https://updates.cdn-apple.com/2026FallFCS/fullrestores/142-69156/85CF3BE5-ED5B-4510-B1CD-37B02D7C0358/"
                    + "iPad_Fall_2021_27.2.1_24B156_Restore.ipsw",
            11076975641L,
            new String[] {"Firmware/all_flash/DeviceTree.j310ap.im4p", "141-09336-234.dmg.aea", "141-10472-224.dmg.aea"},
            new long[] {40094L, 2415919104L, 8053063680L},
            new long[] {14_000_000_000L, 7_641_786_443L, 1_500_000_000L, 10_000_000L, 300_000_000L},
            50_000_000_000L, 1488, 2266, 326),
    /** Apple Watch Series 9, 41 mm. Its firmware has no OS cryptex: the shared cache is on the System volume. */
    WATCH("Watch7,1", "N207sAP", "Apple Watch Series 9", "watchOS", "27.2", "24S118", "watch",
            "https://updates.cdn-apple.com/2026FallFCS/fullrestores/142-48899/8300757E-0764-4393-ACB8-F3B486BF7D19/"
                    + "Watch7,1_27.2_24S118_Restore.ipsw",
            5578255034L,
            new String[] {"Firmware/all_flash/DeviceTree.n207sap.im4p", "141-08453-168.dmg.aea"},
            new long[] {39628L, 5033164800L},
            new long[] {11_201_016_522L, 0L, 1_200_000_000L, 10_000_000L, 300_000_000L},
            24_000_000_000L, 352, 430, 326),
    /** MacBook Air (M2, J413AP), landscape 1440×900 Retina desktop. */
    MAC("Mac14,2", "J413AP", "MacBook Air (M2)", "macOS", "27.2.1", "26B131", "macos",
            "https://updates.cdn-apple.com/2026FallFCS/c202a724-db7e-4d56-917b-110aa0226507/"
                    + "UniversalMac_27.2.1_26B131_Restore.ipsw",
            25595954706L,
            new String[] {"Firmware/all_flash/DeviceTree.j413ap.im4p", "141-12233-179.dmg",
                    "141-12293-176.dmg.aea", "141-12228-174.dmg.aea"},
            new long[] {45081L, 32865328L, 2415919104L, 11274289152L},
            new long[] {16_000_000_000L, 7_641_786_443L, 1_500_000_000L, 10_000_000L, 300_000_000L},
            60_000_000_000L, 1440, 900, 224);

    /** Resolved portrait panel geometry passed to ikernel (--panel) and gpu-host (--mode). */
    static final class Panel {
        static final int KIND_DEFAULT = 0, KIND_NATIVE = 1, KIND_CUSTOM = 2;

        final int width, height, ppi, kind;

        Panel(int width, int height, int ppi, int kind) {
            this.width = width;
            this.height = height;
            this.ppi = ppi;
            this.kind = kind;
        }

        float aspect() {
            return (float) width / height;
        }

        String panelSpec() {
            return width + "x" + height + "@" + ppi;
        }

        String modeSpec() {
            return width + "x" + height;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Panel)) return false;
            Panel p = (Panel) o;
            return width == p.width && height == p.height && ppi == p.ppi;
        }

        @Override
        public int hashCode() {
            return (width * 31 + height) * 31 + ppi;
        }
    }

    /** The model, board, and what the guide calls the device and its system. */
    final String model, board, name, system, version, build;
    private final String subdirectory;  // of files/, or null for files/ itself
    final String ipswUrl;
    final long ipswSize;
    /** The IPSW's members the app downloads, the device tree first, with their sizes in the archive. */
    final String[] members;
    final long[] sizes;
    /** FirmwareInstall's weights of fwprep's steps: system, cryptex, cache, registry, data. */
    final long[] installWeights;
    /** Free storage the whole installation needs (Setup.storageNeededWhole). */
    final long storageNeeded;
    /** Default portrait panel geometry in pixels and PPI. */
    final int panelWidth, panelHeight, panelPpi;
    /** The panel's shape until the first frame says. */
    final float aspect;

    Device(String model, String board, String name, String system, String version, String build, String subdirectory,
           String ipswUrl, long ipswSize, String[] members, long[] sizes, long[] installWeights, long storageNeeded,
           int panelWidth, int panelHeight, int panelPpi) {
        this.model = model;
        this.board = board;
        this.name = name;
        this.system = system;
        this.version = version;
        this.build = build;
        this.subdirectory = subdirectory;
        this.ipswUrl = ipswUrl;
        this.ipswSize = ipswSize;
        this.members = members;
        this.sizes = sizes;
        this.installWeights = installWeights;
        this.storageNeeded = storageNeeded;
        this.panelWidth = panelWidth;
        this.panelHeight = panelHeight;
        this.panelPpi = panelPpi;
        this.aspect = (float) panelWidth / panelHeight;
    }

    boolean isMacOS() {
        return this == MAC;
    }

    Panel defaultPanel() {
        return new Panel(panelWidth, panelHeight, panelPpi, Panel.KIND_DEFAULT);
    }

    /** Native Android physical display pixels normalized to portrait (or landscape for macOS). */
    @SuppressWarnings("deprecation")
    Panel nativePanel(Context c) {
        DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
        Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        int pw = 0, ph = 0;
        if (display != null) {
            Display.Mode mode = display.getMode();
            if (mode != null) {
                pw = mode.getPhysicalWidth();
                ph = mode.getPhysicalHeight();
            }
            if (pw <= 0 || ph <= 0) {
                DisplayMetrics rm = new DisplayMetrics();
                display.getRealMetrics(rm);
                pw = rm.widthPixels;
                ph = rm.heightPixels;
            }
        }
        int shortSide = Math.min(pw, ph) & ~1;
        int longSide = Math.max(pw, ph) & ~1;
        int w = isMacOS() ? longSide : shortSide;
        int h = isMacOS() ? shortSide : longSide;
        if (w < 320 || h < 320) return defaultPanel();
        return new Panel(w, h, nativePpi(display), Panel.KIND_NATIVE);
    }

    @SuppressWarnings("deprecation")
    private int nativePpi(Display display) {
        if (display != null) {
            DisplayMetrics rm = new DisplayMetrics();
            display.getRealMetrics(rm);
            float avg = (rm.xdpi + rm.ydpi) * 0.5f;
            if (avg >= 120f && avg <= 800f) return Math.round(avg);
        }
        return panelPpi;
    }

    Panel customPanel(Context c, int width, int height) {
        int shortSide = Math.max(320, Math.min(8192, Math.min(width, height))) & ~1;
        int longSide = Math.max(320, Math.min(8192, Math.max(width, height))) & ~1;
        int w = isMacOS() ? longSide : shortSide;
        int h = isMacOS() ? shortSide : longSide;
        DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
        Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        return new Panel(w, h, nativePpi(display), Panel.KIND_CUSTOM);
    }

    Panel effectivePanel(Context c) {
        if (this == WATCH) return defaultPanel();
        String mode = SettingsActivity.resolutionMode(c);
        if (SettingsActivity.RES_CUSTOM.equals(mode)) {
            int cw = SettingsActivity.customWidth(c);
            int ch = SettingsActivity.customHeight(c);
            if (cw >= 320 && ch >= 320) return customPanel(c, cw, ch);
        }
        if (SettingsActivity.RES_NATIVE.equals(mode)) return nativePanel(c);
        if (SettingsActivity.RES_DEVICE.equals(mode)) return defaultPanel();
        return this == IPAD ? nativePanel(c) : defaultPanel();
    }

    String deviceSpec() {
        return model + ":" + board;
    }

    /** What is downloaded, in all. */
    long downloadTotal() {
        long n = 0;
        for (long s : sizes) n += s;
        return n;
    }

    /** The device tree's file name (the download keeps the base name). */
    String deviceTree() {
        return members[0].substring(members[0].lastIndexOf('/') + 1);
    }

    /** Where this device's root, firmware and logs are. */
    File home(Context c) {
        if (subdirectory == null) return c.getFilesDir();
        File d = new File(c.getFilesDir(), subdirectory);
        d.mkdirs();
        return d;
    }

    File root(Context c) {
        return new File(home(c), "root");
    }

    boolean installed(Context c) {
        return new File(root(c), "sbin/launchd").exists();
    }

    static boolean anyInstalled(Context c) {
        for (Device d : values()) if (d.installed(c)) return true;
        return false;
    }

    static Device fromModel(String model) {
        if (model != null) {
            for (Device d : values()) if (d.model.equals(model)) return d;
        }
        return PHONE;
    }

    /**
     * The guide's words are about iOS on an iPhone; for another device they name its system
     * and it instead (styles kept).
     */
    CharSequence words(CharSequence text) {
        if (this == PHONE || text == null) return text;
        android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(text);
        String shortDevice = this == IPAD ? "iPad" : this == MAC ? "Mac" : "Apple Watch";
        String[][] swaps = {{PHONE.name, name}, {"iPhone", shortDevice}, {PHONE.system, system}};
        for (String[] swap : swaps)
            for (int at = 0; (at = b.toString().indexOf(swap[0], at)) >= 0; at += swap[1].length())
                b.replace(at, at + swap[0].length(), swap[1]);
        return b;
    }

    private static volatile Device current;

    private static File choice(Context c) {
        return new File(c.getFilesDir(), "device");
    }

    /** The device the app is now. */
    static Device current(Context c) {
        Device d = current;
        if (d != null) return d;
        d = PHONE;
        try {
            String name = new String(Files.readAllBytes(choice(c).toPath()), StandardCharsets.UTF_8).trim();
            for (Device x : values()) if (x.model.equals(name)) d = x;
        } catch (IOException e) {
            // Migrate legacy pre-rebase OsProfile selection if present.
            String legacy = c.getSharedPreferences("os", Context.MODE_PRIVATE).getString("selected", null);
            if ("ipados".equals(legacy) && IPAD.installed(c)) d = IPAD;
            else if ("macos".equals(legacy) && MAC.installed(c)) d = MAC;
        }
        current = d;
        return d;
    }

    /** Makes the app this device from now on; through Kernel.switchTo, which ends the one that runs. */
    static void select(Context c, Device d) {
        try {
            if (d == PHONE) Files.deleteIfExists(choice(c).toPath());
            else Files.write(choice(c).toPath(), d.model.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            android.util.Log.w("iDroid", "cannot keep the choice of device", e);
            return;
        }
        current = d;
    }
}
