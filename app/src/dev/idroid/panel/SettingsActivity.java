// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * The app's settings: what the launcher's shortcut opens (a long press on the app's icon,
 * res/xml/shortcuts.xml). Checking for a new version (UpdateCheck), reporting a problem on
 * GitHub, about the app, and the licenses. A task of its
 * own (AndroidManifest.xml), so that opening it leaves iOS's where it is.
 */
public final class SettingsActivity extends Activity {
    private enum Page { MAIN, ABOUT, LICENSES, TEXT }

    private static final int WHITE = 0xFFF5F5F7, GREY = 0xFF8E8E93, GREEN = 0xFF3DDC84, RED = 0xFFFF453A,
            CARD = 0xFF1C1C1E, LINE = 0xFF38383A;
    private static final String UI_PREFS = "ui", KEY_NAV_MODE = "nav_mode", KEY_RES_MODE = "res_mode",
            KEY_RES_W = "res_custom_w", KEY_RES_H = "res_custom_h", KEY_REFRESH = "refresh_hz";
    private static final String MODE_FLOATING = "floating", MODE_OFF = "off";
    static final String RES_AUTO = "auto", RES_NATIVE = "native", RES_DEVICE = "device", RES_CUSTOM = "custom";
    static final int REFRESH_AUTO = 0, REFRESH_MAX = -1;
    static final String SITE = "https://idroid.run";
    static final String SOURCE = "https://github.com/" + UpdateCheck.REPO;

    /**
     * Unified floating navigation pill for iOS and iPadOS (disabled on Watch, which uses WatchCase).
     * Defaults to enabled; legacy "auto"/"bezel"/"floating" prefs all resolve to enabled, while "off" disables it.
     */
    static boolean floatingPillEnabled(android.content.Context c, Device device) {
        if (device == Device.WATCH || device == Device.MAC) return false;
        String pref = c.getSharedPreferences(UI_PREFS, MODE_PRIVATE).getString(KEY_NAV_MODE, MODE_FLOATING);
        return !MODE_OFF.equals(pref);
    }

    static String resolutionMode(android.content.Context c) {
        return c.getSharedPreferences(UI_PREFS, MODE_PRIVATE).getString(KEY_RES_MODE, RES_AUTO);
    }

    static void setResolutionMode(android.content.Context c, String mode) {
        c.getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit().putString(KEY_RES_MODE, mode).apply();
    }

    static int customWidth(android.content.Context c) {
        return c.getSharedPreferences(UI_PREFS, MODE_PRIVATE).getInt(KEY_RES_W, 0);
    }

    static int customHeight(android.content.Context c) {
        return c.getSharedPreferences(UI_PREFS, MODE_PRIVATE).getInt(KEY_RES_H, 0);
    }

    static void setCustomResolution(android.content.Context c, int width, int height) {
        int w = Math.max(320, Math.min(8192, Math.min(width, height))) & ~1;
        int h = Math.max(320, Math.min(8192, Math.max(width, height))) & ~1;
        c.getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                .putString(KEY_RES_MODE, RES_CUSTOM)
                .putInt(KEY_RES_W, w)
                .putInt(KEY_RES_H, h)
                .apply();
    }

    static int refreshCapHz(android.content.Context c) {
        return c.getSharedPreferences(UI_PREFS, MODE_PRIVATE).getInt(KEY_REFRESH, REFRESH_AUTO);
    }

    static void setRefreshCapHz(android.content.Context c, int hz) {
        c.getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit().putInt(KEY_REFRESH, hz).apply();
    }

    static String resolutionStateKey(android.content.Context c) {
        android.content.SharedPreferences sp = c.getSharedPreferences(UI_PREFS, MODE_PRIVATE);
        return sp.getString(KEY_NAV_MODE, MODE_FLOATING) + "/"
                + sp.getString(KEY_RES_MODE, RES_AUTO) + "/"
                + sp.getInt(KEY_RES_W, 0) + "x" + sp.getInt(KEY_RES_H, 0) + "/"
                + sp.getInt(KEY_REFRESH, REFRESH_AUTO);
    }

    /** Shows a dark dialog to enter any portrait W x H resolution (clamped to 320..8192, even). */
    static void promptCustomResolution(Activity activity, Runnable onChanged) {
        Device d = Device.current(activity);
        if (d == Device.WATCH) d = Device.IPAD;
        Device.Panel base = d.effectivePanel(activity);
        int initW = customWidth(activity) >= 320 ? customWidth(activity) : base.width;
        int initH = customHeight(activity) >= 320 ? customHeight(activity) : base.height;

        float dp = activity.getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(Math.round(24 * dp), Math.round(16 * dp), Math.round(24 * dp), Math.round(8 * dp));

        android.widget.EditText ew = new android.widget.EditText(activity);
        ew.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        ew.setText(String.valueOf(initW));
        ew.setHint(R.string.res_custom_width);
        ew.setSelectAllOnFocus(true);

        TextView times = new TextView(activity);
        times.setText(" × ");
        times.setTextSize(18);
        times.setTextColor(GREY);

        android.widget.EditText eh = new android.widget.EditText(activity);
        eh.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        eh.setText(String.valueOf(initH));
        eh.setHint(R.string.res_custom_height);
        eh.setSelectAllOnFocus(true);

        box.addView(ew, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        box.addView(times);
        box.addView(eh, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        new android.app.AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.res_custom_title)
                .setMessage(R.string.res_custom_hint)
                .setView(box)
                .setPositiveButton(android.R.string.ok, (dlg, which) -> {
                    try {
                        int w = Integer.parseInt(ew.getText().toString().trim());
                        int h = Integer.parseInt(eh.getText().toString().trim());
                        if (w >= 320 && h >= 320 && w <= 8192 && h <= 8192) {
                            setCustomResolution(activity, w, h);
                            if (onChanged != null) onChanged.run();
                        }
                    } catch (NumberFormatException ignored) { }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private Page page = Page.MAIN;
    private String textAsset;  // the TEXT page's: an asset of the APK (the licenses)
    private TextView back, title;
    private LinearLayout body;
    private ScrollView scroll;
    private TextView updateDetail, logsDetail, navDetail, resDetail, refreshDetail;
    private boolean checking, collecting;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(12), dp(16), dp(4));
        back = new TextView(this);
        back.setText("‹");
        back.setTextSize(34);
        back.setTextColor(GREEN);
        back.setPadding(dp(8), 0, dp(12), dp(4));
        back.setOnClickListener(v -> goBack());
        bar.addView(back);
        title = new TextView(this);
        title.setTextSize(28);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(title);
        root.addView(bar);

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        if (saved != null) {
            page = Page.valueOf(saved.getString("page", Page.MAIN.name()));
            textAsset = saved.getString("text");
        }
        if (Build.VERSION.SDK_INT >= 33) takeBack();
        render();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page.name());
        out.putString("text", textAsset);
    }

    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {  // before Android 13
        goBack();
    }

    private void goBack() {
        switch (page) {
            case MAIN: finish(); return;
            case TEXT: go(Page.LICENSES); return;
            default: go(Page.MAIN);
        }
    }

    private void go(Page p) {
        page = p;
        render();
        scroll.scrollTo(0, 0);
    }

    private void render() {
        body.removeAllViews();
        updateDetail = logsDetail = navDetail = resDetail = refreshDetail = null;
        switch (page) {
            case MAIN: main(); break;
            case ABOUT: about(); break;
            case LICENSES: licenses(); break;
            case TEXT: text(); break;
        }
    }

    // ---- the pages ----

    private void main() {
        title.setText(R.string.settings_title);
        LinearLayout g = group(null);
        row(g, getString(R.string.settings_boot_menu),
                getString(R.string.settings_boot_menu_detail, Device.current(this).system), v -> openBootMenu());
        if (Device.current(this) != Device.WATCH) {
            if (!Device.current(this).isMacOS())
                navDetail = row(g, getString(R.string.settings_floating_nav), navDetailText(), v -> toggleFloatingNav());
            resDetail = row(g, getString(R.string.settings_res), resDetailText(), v -> cycleResMode());
        }
        refreshDetail = row(g, getString(R.string.settings_refresh), refreshDetailText(), v -> cycleRefreshMode());
        g = group(null);
        updateDetail = row(g, getString(R.string.settings_update), getString(R.string.settings_version, version()), v -> checkUpdate());
        if (checking) updateDetail.setText(R.string.update_checking);
        g = group(getString(R.string.settings_device));
        for (Device d : Device.values()) {
            boolean now = d == Device.current(this);
            String detail = d.system + " " + d.version + (now ? " · " + getString(R.string.settings_device_current) : "");
            row(g, d.name, detail, v -> { if (!now) switchTo(d); });
        }
        if (Device.current(this) == Device.WATCH) {
            // On a wrist by default: a watch on its charger shows Nightstand mode when left alone.
            boolean on = BatteryLink.watchOnCharger(this);
            row(g, getString(R.string.settings_watch_charger),
                    getString(on ? R.string.settings_watch_charger_on : R.string.settings_watch_charger_off),
                    v -> { BatteryLink.setWatchOnCharger(this, !on); go(Page.MAIN); });
        }
        g = group(null);
        row(g, getString(R.string.settings_feedback), getString(R.string.settings_feedback_detail), v -> feedback());
        logsDetail = row(g, getString(R.string.settings_logs), getString(R.string.settings_logs_detail), v -> shareLogs());
        if (collecting) logsDetail.setText(R.string.logs_collecting);
        g = group(null);
        row(g, getString(R.string.settings_about), null, v -> go(Page.ABOUT));
        row(g, getString(R.string.settings_licenses), null, v -> go(Page.LICENSES));
    }

    /**
     * Makes the app the other device: the one that runs is powered off, and the app opens
     * again as the other, at the guide's firmware step if that one has none yet. Not while a
     * firmware is downloaded or installed: that is the current device's.
     */
    private void switchTo(Device d) {
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.settings_device_switch, d.name))
                .setMessage(getString(R.string.settings_device_switch_detail, Device.current(this).name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        Kernel.switchTo(app, d);
                        runOnUiThread(() -> {
                            startActivity(new android.content.Intent(app, MainActivity.class)
                                    .putExtra(MainActivity.EXTRA_BOOT_DEVICE, d.model)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
                            finish();
                        });
                    }, "switch device").start();
                })
                .show();
    }

    private void about() {
        title.setText(R.string.settings_about);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(Gravity.CENTER_HORIZONTAL);
        head.setPadding(0, dp(16), 0, dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        head.addView(icon, new LinearLayout.LayoutParams(dp(88), dp(88)));
        TextView name = label(head, "iDroid", 24, WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setPadding(0, dp(10), 0, 0);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        label(head, getString(R.string.settings_version, version()), 14, GREY).setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(head);

        paragraph(getString(R.string.about_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.about_site), "idroid.run", v -> UpdateCheck.open(this, SITE));
        row(g, getString(R.string.about_source), "github.com/" + UpdateCheck.REPO, v -> UpdateCheck.open(this, SOURCE));
        row(g, getString(R.string.about_releases), null, v -> UpdateCheck.open(this, SOURCE + "/releases"));
        paragraph(getString(R.string.about_firmware));
        paragraph(getString(R.string.about_trademark));
    }

    private void licenses() {
        title.setText(R.string.settings_licenses);
        paragraph(getString(R.string.licenses_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.licenses_gpl), "GPL-3.0-or-later", v -> showText("LICENSE"));
        if (hasAsset("NOTICES.txt"))
            row(g, getString(R.string.licenses_notices), null, v -> showText("NOTICES.txt"));

        g = group(getString(R.string.licenses_components));
        row(g, "reims-vgpu", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/reims-vgpu"));
        row(g, "metal2vulkan", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/metal2vulkan"));
        row(g, "go-apfs", "Apache-2.0", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-apfs"));
        row(g, "lzfse-cgo (LZFSE)", "MIT, BSD-3-Clause", v -> UpdateCheck.open(this, "https://github.com/blacktop/lzfse-cgo"));
        row(g, "go-plist", "BSD", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-plist"));
        row(g, "golang-lru", "MPL-2.0", v -> UpdateCheck.open(this, "https://github.com/hashicorp/golang-lru"));
        row(g, "Go", "BSD-3-Clause", v -> UpdateCheck.open(this, "https://go.dev/LICENSE"));
        row(g, getString(R.string.licenses_robot), "CC BY 3.0",
                v -> UpdateCheck.open(this, "https://developer.android.com/distribute/marketing-tools/brand-guidelines"));
    }

    private void showText(String asset) {
        textAsset = asset;
        go(Page.TEXT);
    }

    private void text() {
        title.setText("LICENSE".equals(textAsset) ? R.string.licenses_gpl : R.string.licenses_notices);
        TextView t = label(body, reflow(readAsset(textAsset)), 13, WHITE);
        t.setTextIsSelectable(true);
    }

    /**
     * A license file's lines, broken for a terminal's 80 columns, made into paragraphs that the
     * screen breaks: a line goes on the one before it unless it is blank, or indented (a
     * paragraph's or a section's start), or the one before is blank or a part's heading
     * ("== name", scripts/build-apk.sh).
     */
    static String reflow(String text) {
        StringBuilder out = new StringBuilder();
        String before = "";
        for (String line : text.replace("\r\n", "\n").split("\n", -1)) {
            boolean joins = !before.trim().isEmpty() && !line.trim().isEmpty() && !line.startsWith(" ")
                    && !line.startsWith("\t") && !line.startsWith("==") && !before.startsWith("==");
            if (joins) out.append(' ').append(line.trim());
            else out.append(out.length() > 0 ? "\n" : "").append(line.trim());
            before = line;
        }
        return out.toString();
    }

    // ---- what the rows do ----

    private void openBootMenu() {
        startActivity(new android.content.Intent(this, BootMenuActivity.class));
        finish();
    }

    private String navDetailText() {
        return getString(floatingPillEnabled(this, Device.current(this))
                ? R.string.settings_floating_nav_on : R.string.settings_floating_nav_off);
    }

    private void toggleFloatingNav() {
        boolean next = !floatingPillEnabled(this, Device.current(this));
        getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                .putString(KEY_NAV_MODE, next ? MODE_FLOATING : MODE_OFF).apply();
        if (navDetail != null) navDetail.setText(navDetailText());
    }

    private String resDetailText() {
        String mode = resolutionMode(this);
        Device.Panel nat = Device.IPAD.nativePanel(this);
        String natStr = nat.width + "×" + nat.height;
        if (RES_NATIVE.equals(mode)) return getString(R.string.settings_res_native, natStr);
        if (RES_DEVICE.equals(mode)) return getString(R.string.settings_res_device);
        if (RES_CUSTOM.equals(mode) && customWidth(this) >= 320)
            return getString(R.string.settings_res_custom, customWidth(this) + "×" + customHeight(this));
        return getString(R.string.settings_res_auto, natStr);
    }

    private void cycleResMode() {
        String cur = resolutionMode(this);
        if (RES_AUTO.equals(cur)) {
            setResolutionMode(this, RES_NATIVE);
        } else if (RES_NATIVE.equals(cur)) {
            setResolutionMode(this, RES_DEVICE);
        } else if (RES_DEVICE.equals(cur)) {
            promptCustomResolution(this, () -> {
                if (resDetail != null) resDetail.setText(resDetailText());
            });
            return;
        } else {
            setResolutionMode(this, RES_AUTO);
        }
        if (resDetail != null) resDetail.setText(resDetailText());
    }

    private String refreshDetailText() {
        int cur = refreshCapHz(this);
        int maxHz = Gpu.maxSupportedRefreshHz(this);
        if (cur == REFRESH_AUTO) return getString(R.string.settings_refresh_auto, Math.min(120, maxHz));
        if (cur == REFRESH_MAX) return getString(R.string.settings_refresh_max, maxHz);
        if (cur == 60) return getString(R.string.settings_refresh_60);
        return getString(R.string.settings_refresh_hz, Math.min(cur, maxHz));
    }

    private void cycleRefreshMode() {
        int cur = refreshCapHz(this);
        int maxHz = Gpu.maxSupportedRefreshHz(this);
        int next;
        if (cur == REFRESH_AUTO) next = 60;
        else if (cur == 60) next = maxHz >= 90 ? 90 : REFRESH_AUTO;
        else if (cur == 90) next = maxHz >= 120 ? 120 : REFRESH_AUTO;
        else if (cur == 120) next = maxHz > 120 ? REFRESH_MAX : REFRESH_AUTO;
        else next = REFRESH_AUTO;
        setRefreshCapHz(this, next);
        if (refreshDetail != null) refreshDetail.setText(refreshDetailText());
    }

    private void checkUpdate() {
        if (checking) return;
        checking = true;
        if (updateDetail != null) {
            updateDetail.setText(R.string.update_checking);
            updateDetail.setTextColor(GREY);
        }
        UpdateCheck.check(this, (newer, error) -> {
            checking = false;
            if (isFinishing() || isDestroyed()) return;
            if (updateDetail != null) {
                if (error != null) {
                    updateDetail.setText(getString(R.string.update_failed, error));
                    updateDetail.setTextColor(RED);
                } else if (newer == null) {
                    updateDetail.setText(getString(R.string.update_latest, version()));
                    updateDetail.setTextColor(GREEN);
                } else {
                    updateDetail.setText(getString(R.string.update_available, newer.version));
                    updateDetail.setTextColor(GREEN);
                }
            }
            if (newer != null) UpdateCheck.offer(this, newer, false);
        });
    }

    /** The logs in an archive (LogShare), made on a thread of its own, then the share sheet. */
    private void shareLogs() {
        if (collecting) return;
        collecting = true;
        if (logsDetail != null) {
            logsDetail.setText(R.string.logs_collecting);
            logsDetail.setTextColor(GREY);
        }
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            java.io.File zip = null;
            String error = null;
            try {
                zip = LogShare.collect(app);
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final java.io.File z = zip;
            final String err = error;
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                if (logsDetail != null) {
                    logsDetail.setText(z != null ? getString(R.string.settings_logs_detail) : getString(R.string.logs_failed, err));
                    logsDetail.setTextColor(z != null ? GREY : RED);
                }
                if (z != null) LogShare.share(this, z);
            });
        }, "logs").start();
    }

    /**
     * GitHub's chooser of what to open: the bug form (ISSUE_TEMPLATE/bug.yml), or Discussions
     * for a question or an idea. Not issues/new with a text, which opens a blank issue past the
     * form. The device's facts reach the report in the logs' device.txt.
     */
    private void feedback() {
        UpdateCheck.open(this, SOURCE + "/issues/new/choose");
    }

    /** This device and app, as a Markdown list: the logs' device.txt. */
    static String device(android.content.Context c) {
        StringBuilder s = new StringBuilder();
        s.append("- iDroid: ").append(UpdateCheck.currentVersion(c)).append('\n');
        s.append("- Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) s.append("- SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        else s.append("- Hardware: ").append(Build.HARDWARE).append('\n');
        s.append("- Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        s.append("- ROM: ").append(Build.DISPLAY).append('\n');
        s.append("- Kernel: ").append(Setup.kernelRelease()).append('\n');
        s.append("- Memory: ").append(Setup.bytes(Setup.totalMemory(c))).append('\n');
        Setup.CpuCheck cpu = Setup.checkCpu();
        String missing = cpu.missingRequired;
        s.append("- CPU: ").append(missing == null ? "ok" : missing.isEmpty() ? "not arm64" : "missing " + missing)
                .append(cpu.emulated == null ? "" : ", in software: " + cpu.emulated).append('\n');
        s.append("- Setup: ").append(Setup.needed(c) ? "not done" : "done")
                .append(", firmware ").append(Kernel.hasFirmware(c) ? "installed" : "not installed").append('\n');
        return s.toString();
    }

    private String version() {
        return UpdateCheck.currentVersion(this);
    }

    // ---- the pieces ----

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView label(LinearLayout parent, CharSequence s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.15f);
        parent.addView(t);
        return t;
    }

    private void paragraph(CharSequence s) {
        TextView t = label(body, s, 14, GREY);
        t.setPadding(dp(4), dp(16), dp(4), 0);
    }

    /** A card of rows, with a heading above it if one is given. */
    private LinearLayout group(String heading) {
        if (heading != null) {
            TextView h = label(body, heading.toUpperCase(java.util.Locale.getDefault()), 13, GREY);
            h.setPadding(dp(16), dp(24), dp(16), 0);
        }
        LinearLayout g = new LinearLayout(this);
        g.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(12));
        g.setBackground(bg);
        g.setClipToOutline(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(heading != null ? 8 : 20);
        body.addView(g, lp);
        return g;
    }

    /** A row of a card: its label, a line under it if given (returned, to change), and a chevron. */
    private TextView row(LinearLayout group, String label, String detail, View.OnClickListener click) {
        if (group.getChildCount() > 0) {
            View line = new View(this);
            line.setBackgroundColor(LINE);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1);
            lp.leftMargin = dp(16);
            group.addView(line, lp);
        }
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(12), dp(12), dp(12));
        r.setMinimumHeight(dp(52));
        r.setBackground(ripple());
        r.setOnClickListener(click);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        label(texts, label, 17, WHITE);
        TextView d = detail != null ? label(texts, detail, 13, GREY) : null;
        r.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextSize(22);
        chevron.setTextColor(GREY);
        chevron.setPadding(dp(8), 0, 0, dp(2));
        r.addView(chevron);
        group.addView(r);
        return d;
    }

    private Drawable ripple() {
        return new RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), null,
                new android.graphics.drawable.ColorDrawable(Color.WHITE));
    }

    private boolean hasAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return getString(R.string.licenses_missing, name);
        }
    }
}
