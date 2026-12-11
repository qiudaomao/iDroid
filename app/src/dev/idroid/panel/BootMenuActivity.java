// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Boot-up OS selector: lets the user boot into iOS (iPhone 14), iPadOS (iPad mini 6), or
 * watchOS (Apple Watch Series 9), choose pre-boot resolution, or install another system.
 */
public final class BootMenuActivity extends Activity {
    private static final int WHITE = 0xFFF5F5F7, GREY = 0xFF8E8E93, GREEN = 0xFF3DDC84,
            BLUE = 0xFF0A84FF, CARD = 0xFF1C1C1E, CARD_ACTIVE = 0xFF242428, BORDER = 0xFF38383A;

    private final Handler main = new Handler(Looper.getMainLooper());
    private LinearLayout cards;
    private String lastState = "";

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            String now = stateKey();
            if (!now.equals(lastState) || DownloadService.running()) render();
            main.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (!Setup.baseReady(this)) {
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);
        int pad = dp(24);
        root.setPadding(pad, dp(28), pad, dp(20));

        TextView title = label(root, getString(R.string.boot_menu_title), 30, WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        TextView sub = label(root, getString(R.string.boot_menu_subtitle), 15, GREY);
        sub.setPadding(0, dp(4), 0, dp(20));

        ScrollView scroll = new ScrollView(this);
        cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(cards);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(0, dp(12), 0, 0);

        Button settings = new Button(this);
        settings.setText(R.string.settings_title);
        settings.setTextColor(GREY);
        settings.setBackground(null);
        settings.setAllCaps(false);
        settings.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        settings.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        footer.addView(settings);

        footer.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        TextView space = label(footer, getString(R.string.device_storage_ok,
                Setup.bytes(Setup.freeStorage(this))), 13, GREY);
        space.setGravity(Gravity.END);
        root.addView(footer);

        setContentView(root);
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
        main.post(tick);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(tick);
        super.onPause();
    }

    private String stateKey() {
        Device active = Kernel.runningDevice();
        Device.Panel runningPanel = Kernel.runningPanel();
        Device dl = DownloadService.activeDevice();
        return Device.PHONE.installed(this) + "/" + Device.IPAD.installed(this) + "/"
                + Device.WATCH.installed(this) + "/" + Device.MAC.installed(this)
                + "/" + (active == null ? "none" : active.model)
                + "/" + (runningPanel == null ? "none" : runningPanel.panelSpec())
                + "/" + SettingsActivity.resolutionStateKey(this)
                + "/" + DownloadService.running() + "/" + (dl == null ? "none" : dl.model)
                + "/" + DownloadService.installing();
    }

    private void render() {
        lastState = stateKey();
        cards.removeAllViews();
        addDeviceCard(Device.PHONE, R.string.boot_ios_desc);
        addDeviceCard(Device.IPAD, R.string.boot_ipados_desc);
        addDeviceCard(Device.WATCH, R.string.boot_watch_desc);
        addDeviceCard(Device.MAC, R.string.boot_macos_desc);
        addResolutionCard();
    }

    private void addResolutionCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(16), dp(20), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), BORDER);
        card.setBackground(bg);

        String cur = SettingsActivity.resolutionMode(this);
        Device.Panel nat = Device.IPAD.nativePanel(this);
        String natStr = nat.width + "×" + nat.height;

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label(header, getString(R.string.settings_res), 17, WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        String badgeText;
        if (SettingsActivity.RES_NATIVE.equals(cur)) badgeText = natStr;
        else if (SettingsActivity.RES_DEVICE.equals(cur)) badgeText = getString(R.string.boot_res_device);
        else if (SettingsActivity.RES_CUSTOM.equals(cur) && SettingsActivity.customWidth(this) >= 320)
            badgeText = SettingsActivity.customWidth(this) + "×" + SettingsActivity.customHeight(this);
        else badgeText = getString(R.string.boot_res_auto);
        TextView badge = label(header, badgeText, 13, GREEN);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(header);

        String descText;
        if (SettingsActivity.RES_NATIVE.equals(cur)) {
            descText = getString(R.string.boot_res_desc_native, natStr, nat.ppi);
        } else if (SettingsActivity.RES_DEVICE.equals(cur)) {
            descText = getString(R.string.settings_res_device);
        } else if (SettingsActivity.RES_CUSTOM.equals(cur) && SettingsActivity.customWidth(this) >= 320) {
            descText = getString(R.string.boot_res_desc_custom,
                    SettingsActivity.customWidth(this) + "×" + SettingsActivity.customHeight(this));
        } else {
            descText = getString(R.string.settings_res_auto, natStr);
        }
        TextView desc = label(card, descText, 13, GREY);
        desc.setPadding(0, dp(4), 0, dp(12));

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        addResChip(chips, R.string.boot_res_auto, SettingsActivity.RES_AUTO.equals(cur), false, () -> {
            SettingsActivity.setResolutionMode(this, SettingsActivity.RES_AUTO);
            render();
        });
        addResChip(chips, R.string.boot_res_native, SettingsActivity.RES_NATIVE.equals(cur), false, () -> {
            SettingsActivity.setResolutionMode(this, SettingsActivity.RES_NATIVE);
            render();
        });
        addResChip(chips, R.string.boot_res_device, SettingsActivity.RES_DEVICE.equals(cur), false, () -> {
            SettingsActivity.setResolutionMode(this, SettingsActivity.RES_DEVICE);
            render();
        });
        addResChip(chips, R.string.boot_res_custom, SettingsActivity.RES_CUSTOM.equals(cur), true,
                () -> SettingsActivity.promptCustomResolution(this, this::render));
        card.addView(chips, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(16);
        cards.addView(card, lp);
    }

    private void addResChip(LinearLayout row, int labelRes, boolean selected, boolean last, Runnable onClick) {
        TextView chip = new TextView(this);
        chip.setText(labelRes);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        chip.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        chip.setTextColor(selected ? Color.BLACK : WHITE);
        chip.setPadding(dp(6), dp(10), dp(6), dp(10));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(selected ? GREEN : 0xFF2C2C2E);
        shape.setCornerRadius(dp(10));
        chip.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null));
        chip.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        if (!last) lp.rightMargin = dp(8);
        row.addView(chip, lp);
    }

    private void addDeviceCard(final Device device, int descRes) {
        boolean installed = device.installed(this);
        Device runningDev = Kernel.runningDevice();
        boolean isRunning = runningDev == device;
        Device dl = DownloadService.activeDevice();
        boolean downloadingThis = DownloadService.running() && dl == device;
        boolean downloadingOther = DownloadService.running() && dl != device;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(isRunning ? CARD_ACTIVE : CARD);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), isRunning ? GREEN : BORDER);
        card.setBackground(bg);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = label(header, device.system + " " + device.version, 22, WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        String badgeText = isRunning ? getString(R.string.boot_status_running)
                : installed ? getString(R.string.boot_status_installed)
                : downloadingThis ? getString(R.string.boot_status_installing)
                : getString(R.string.boot_status_not_installed);
        int badgeColor = isRunning || installed ? GREEN : downloadingThis ? BLUE : GREY;
        TextView badge = label(header, badgeText, 13, badgeColor);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(header);

        Device.Panel panel = device.effectivePanel(this);
        String tag = panel.kind == Device.Panel.KIND_NATIVE
                ? " (" + getString(R.string.boot_res_native) + ")"
                : panel.kind == Device.Panel.KIND_CUSTOM
                ? " (" + getString(R.string.boot_res_custom) + ")"
                : "";
        String res = panel.width + "×" + panel.height + tag;
        TextView spec = label(card, device.name + " (" + device.model + ") · " + res, 14, GREY);
        spec.setPadding(0, dp(4), 0, 0);

        TextView desc = label(card, getString(descRes), 14, WHITE);
        desc.setPadding(0, dp(8), 0, dp(14));

        if (downloadingThis) {
            ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            bar.setProgressTintList(ColorStateList.valueOf(GREEN));
            if (DownloadService.installing()) {
                long total = FirmwareInstall.total();
                bar.setProgress(total > 0 ? (int) (FirmwareInstall.status.done * 1000 / total) : 0);
                label(card, SetupActivity.installStep(this) + " · "
                        + (total > 0 ? (FirmwareInstall.status.done * 100 / total) : 0) + "%", 13, GREY);
            } else {
                long total = device.downloadTotal();
                long done = FirmwareDownload.status.done;
                bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
                label(card, getString(R.string.firmware_progress,
                        Setup.bytes(done), Setup.bytes(total)), 13, GREY);
            }
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.bottomMargin = dp(10);
            card.addView(bar, blp);
        }

        Button action = new Button(this);
        action.setAllCaps(false);
        action.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        action.setPadding(dp(18), dp(12), dp(18), dp(12));
        if (installed) {
            boolean sameConfig = isRunning && panel.equals(Kernel.runningPanel())
                    && Gpu.targetRefreshHz(this) == Kernel.runningRefreshHz();
            action.setText(sameConfig ? getString(R.string.boot_resume, device.system)
                    : isRunning ? getString(R.string.boot_restart, device.system)
                    : getString(R.string.boot_start, device.system));
            styleButton(action, GREEN, Color.BLACK);
            action.setOnClickListener(v -> launchDevice(device));
        } else if (downloadingThis) {
            action.setText(R.string.boot_view_progress);
            styleButton(action, BLUE, Color.WHITE);
            action.setOnClickListener(v -> openInstaller(device));
        } else {
            long have = FirmwareDownload.have(this, device);
            action.setText(have > 0
                    ? getString(R.string.boot_resume_install, device.system)
                    : getString(R.string.boot_install, device.system, Setup.bytes(device.downloadTotal())));
            styleButton(action, 0xFF2C2C2E, WHITE);
            action.setEnabled(!downloadingOther);
            action.setAlpha(downloadingOther ? 0.45f : 1f);
            action.setOnClickListener(v -> openInstaller(device));
        }
        card.addView(action, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(16);
        cards.addView(card, lp);
    }

    private void launchDevice(Device device) {
        Device.select(this, device);
        Intent i = new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_BOOT_DEVICE, device.model)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        finish();
    }

    private void openInstaller(Device device) {
        Device.select(this, device);
        Intent i = new Intent(this, SetupActivity.class)
                .putExtra(SetupActivity.EXTRA_INSTALL_ONLY, true);
        startActivity(i);
    }

    private void styleButton(Button b, int bgColor, int fgColor) {
        b.setTextColor(fgColor);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(bgColor);
        shape.setCornerRadius(dp(12));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null));
    }

    private TextView label(LinearLayout parent, CharSequence s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.15f);
        parent.addView(t);
        return t;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
