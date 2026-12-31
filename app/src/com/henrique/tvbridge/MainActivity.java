package com.henrique.tvbridge;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Tela principal pensada para TV: status e botões à esquerda, QR à direita. */
public class MainActivity extends Activity {
    private TextView statusView;
    private TextView pilotUrlView;
    private TextView pilotStatusView;
    private ImageView qrView;
    private Button pilotToggleButton;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override public void run() { refreshStatus(); uiHandler.postDelayed(this, 2000); }
    };

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SelfEnable.tryEnable(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(0xFF0B2530);
        root.setPadding(dp(56), dp(40), dp(56), dp(40));

        // Coluna esquerda: título, status, botões
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1.15f));
        root.addView(left);

        TextView title = text("TV Bridge", 40, 0xFFFFFFFF, true);
        left.addView(title);
        TextView sub = text("Control this TV remotely with your AI assistant.", 17, 0xFFB9D2DB, false);
        sub.setPadding(0, dp(6), 0, dp(22));
        left.addView(sub);

        statusView = text("", 18, 0xFFFFFFFF, false);
        statusView.setLineSpacing(0, 1.35f);
        statusView.setPadding(0, 0, 0, dp(26));
        left.addView(statusView);

        pilotToggleButton = button("Turn off remote control", v -> {
            RemotePilot p = RemotePilot.get(this);
            p.setEnabled(!p.isEnabled());
            refreshStatus();
        });
        left.addView(pilotToggleButton);
        left.addView(button("Generate new code", v -> {
            RemotePilot.get(this).regenerateCode();
            loadQr(); refreshStatus();
            Toast.makeText(this, "New code generated — the old one no longer works.",
                    Toast.LENGTH_LONG).show();
        }));
        left.addView(button("Accessibility", v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        left.addView(button("Notification access", v ->
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))));
        left.addView(button("Check for updates", v ->
                Updater.checkAndInstall(this, msg -> runOnUiThread(() ->
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()))));

        TextView version = text("Version 1.3", 13, 0xFF7FA3B0, false);
        version.setPadding(0, dp(18), 0, 0);
        left.addView(version);

        // Coluna direita: cartão do QR
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 0.85f);
        rp.setMargins(dp(48), 0, 0, 0);
        right.setLayoutParams(rp);
        root.addView(right);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(rounded(0xFFFFFFFF, dp(16)));
        card.setPadding(dp(24), dp(24), dp(24), dp(20));
        right.addView(card);

        qrView = new ImageView(this);
        int qrSize = dp(250);
        qrView.setLayoutParams(new LinearLayout.LayoutParams(qrSize, qrSize));
        qrView.setContentDescription("QR code of the pairing URL");
        card.addView(qrView);

        TextView hint = text("Scan and give the link to your assistant", 15, 0xFF33565F, true);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(14), 0, 0);
        card.addView(hint);

        pilotUrlView = text("", 12, 0xFF9FC0CC, false);
        pilotUrlView.setTypeface(Typeface.MONOSPACE);
        pilotUrlView.setGravity(Gravity.CENTER);
        pilotUrlView.setPadding(0, dp(18), 0, 0);
        right.addView(pilotUrlView);

        pilotStatusView = text("", 14, 0xFFB9D2DB, false);
        pilotStatusView.setGravity(Gravity.CENTER);
        pilotStatusView.setPadding(0, dp(8), 0, 0);
        right.addView(pilotStatusView);

        setContentView(root);
        pilotToggleButton.requestFocus();
    }

    @Override protected void onResume() {
        super.onResume();
        RemotePilot.get(this).start();
        loadQr();
        uiHandler.removeCallbacks(refresh);
        uiHandler.post(refresh);
    }

    @Override protected void onPause() {
        uiHandler.removeCallbacks(refresh);
        super.onPause();
    }

    private void refreshStatus() {
        boolean a11y = TvAccessibilityService.instance != null;
        boolean notif = MediaListener.instance != null;
        statusView.setText((a11y ? "●  Accessibility on" : "○  Accessibility DESLIGADA")
                + "\n" + (notif ? "●  Notification access ligado"
                                : "○  Notification access desligado"));
        statusView.setTextColor(a11y ? 0xFFBFE8C8 : 0xFFFFD166);
        RemotePilot p = RemotePilot.get(this);
        pilotUrlView.setText(p.pilotUrl());
        String last = p.lastCommand();
        pilotStatusView.setText("Remote control " + (p.isEnabled() ? "on" : "deson")
                + " · " + p.status()
                + (last.isEmpty() ? "" : "\nLast command: " + last));
        pilotToggleButton.setText(p.isEnabled() ? "Turn off remote control" : "Turn on remote control");
    }

    private void loadQr() {
        String url = RemotePilot.get(this).qrImageUrl();
        new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                try (InputStream in = conn.getInputStream()) {
                    Bitmap bmp = BitmapFactory.decodeStream(in);
                    if (bmp != null) uiHandler.post(() -> qrView.setImageBitmap(bmp));
                }
            } catch (Exception ignored) { }
        }, "tvbridge-qr").start();
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(18);
        b.setAllCaps(false);
        b.setTextColor(0xFFFFFFFF);
        StateListDrawable bg = new StateListDrawable();
        GradientDrawable focused = rounded(0xFF1D7A8C, dp(12));
        focused.setStroke(dp(3), 0xFFFFD166);
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[]{}, rounded(0xFF14404E, dp(12)));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Math.min(dp(420), ViewGroup.LayoutParams.MATCH_PARENT), dp(56));
        lp.setMargins(0, 0, 0, dp(14));
        b.setLayoutParams(lp);
        b.setOnClickListener(listener);
        return b;
    }
}
