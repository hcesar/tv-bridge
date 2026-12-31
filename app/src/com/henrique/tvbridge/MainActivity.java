package com.henrique.tvbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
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
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Tela principal pensada para TV: status e botões à esquerda, QR à direita. */
public class MainActivity extends Activity {
    private TextView statusView;
    private TextView helpView;
    private long lastSelfEnable;
    private TextView adbView;
    private Button adbButton;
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
        AdbFix.scheduleKeepAlive(this);
        AdbFix.kick(this);

        // TVs de 1080p e 720p têm ~960x540 dp. Margens de 5% (48x27 dp) por
        // causa do overscan; o conteúdo cabe nos 486 dp restantes.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setPadding(dp(48), dp(27), dp(48), dp(27));

        // Coluna esquerda: título, status, botões
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));
        root.addView(left);

        TextView title = text("TV Bridge", 32, 0xFFFFFFFF, true);
        left.addView(title);
        TextView sub = text("Control this TV remotely with your AI assistant.", 16, 0xFFB9D2DB, false);
        sub.setPadding(0, dp(2), 0, dp(8));
        left.addView(sub);

        statusView = text("", 18, 0xFFFFFFFF, false);
        statusView.setLineSpacing(0, 1.1f);
        statusView.setPadding(0, 0, 0, dp(10));
        left.addView(statusView);

        // Instrução de liberação: só aparece com a acessibilidade desligada.
        helpView = text("", 13, 0xFFFFD166, false);
        helpView.setTypeface(Typeface.MONOSPACE);
        helpView.setPadding(0, 0, 0, dp(8));
        helpView.setVisibility(View.GONE);
        left.addView(helpView);

        adbView = text("", 13, 0xFFB9D2DB, false);
        adbView.setPadding(0, 0, 0, dp(8));
        left.addView(adbView);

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
        adbButton = button("Set up ADB auto-fix", v -> showAdbSetup());
        left.addView(adbButton);
        left.addView(button("Notification access", v ->
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))));
        left.addView(button("Check for updates", v ->
                Updater.checkAndInstall(this, msg -> runOnUiThread(() ->
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()))));

        TextView version = text("Version " + CommandExecutor.VERSION, 14, 0xFF7FA3B0, false);
        left.addView(version);

        // Coluna direita: cartão do QR
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f);
        rp.setMargins(dp(32), 0, 0, 0);
        right.setLayoutParams(rp);
        root.addView(right);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(rounded(0xFFFFFFFF, dp(16)));
        card.setPadding(dp(14), dp(14), dp(14), dp(12));
        // Largura fixa: sem isso o texto de ajuda alarga o cartão.
        int qrSize = dp(220);
        right.addView(card, new LinearLayout.LayoutParams(
                qrSize + dp(28), ViewGroup.LayoutParams.WRAP_CONTENT));

        qrView = new ImageView(this);
        qrView.setLayoutParams(new LinearLayout.LayoutParams(qrSize, qrSize));
        qrView.setContentDescription("QR code of the pairing URL");
        card.addView(qrView);

        TextView hint = text("Scan and give the link to your assistant", 15, 0xFF33565F, true);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(8), 0, 0);
        card.addView(hint);

        pilotUrlView = text("", 12, 0xFF9FC0CC, false);
        pilotUrlView.setTypeface(Typeface.MONOSPACE);
        pilotUrlView.setGravity(Gravity.CENTER);
        pilotUrlView.setPadding(0, dp(10), 0, 0);
        right.addView(pilotUrlView);

        pilotStatusView = text("", 14, 0xFFB9D2DB, false);
        pilotStatusView.setGravity(Gravity.CENTER);
        pilotStatusView.setPadding(0, dp(6), 0, 0);
        right.addView(pilotStatusView);

        // Rede de segurança (ex.: fonte do sistema maior): rola com o D-pad.
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF0B2530);
        scroll.setFillViewport(true);
        scroll.setDefaultFocusHighlightEnabled(false);
        // O fading edge faz o item focado parar antes da área de overscan.
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(32));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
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
        // Tenta religar a cada ~10 s enquanto a tela está aberta (barato: duas leituras).
        long now = System.currentTimeMillis();
        if (!a11y && now - lastSelfEnable > 10000) {
            lastSelfEnable = now;
            SelfEnable.tryEnable(this);
            AdbFix.kick(this);
        }
        boolean paired = AdbFix.isPaired(this);
        String result = AdbFix.lastResult(this);
        adbView.setText(result);
        adbView.setVisibility(result.isEmpty() ? View.GONE : View.VISIBLE);
        adbButton.setText(paired ? "ADB auto-fix: pair again" : "Set up ADB auto-fix");
        if (a11y) {
            helpView.setVisibility(View.GONE);
        } else {
            // Texto curto: cabe nos 486 dp úteis; o ScrollView cobre o resto.
            String help = "Android blocks accessibility after an update.\n"
                    + (paired ? "Unblocking over ADB. If it stays off, check that Network\n"
                            + "debugging is on.\n"
                            : "Press \"Set up ADB auto-fix\" once.\n");
            help += "If auto-fix fails, run over ADB:\n" + SelfEnable.ALLOW_CMD
                    + "\n" + SelfEnable.GRANT_CMD
                    + "\nTip: update via \"Check for updates\" below — file installs reset this.";
            helpView.setText(help);
            helpView.setVisibility(View.VISIBLE);
        }
        statusView.setText((a11y ? "●  Accessibility on" : "○  Accessibility off")
                + "\n" + (notif ? "●  Notification access on"
                                : "○  Notification access off")
                + "\n" + (paired ? "●  ADB auto-fix paired" : "○  ADB auto-fix not set up"));
        statusView.setTextColor(a11y ? 0xFFBFE8C8 : 0xFFFFD166);
        RemotePilot p = RemotePilot.get(this);
        pilotUrlView.setText(p.pilotUrl());
        String last = p.lastCommand();
        pilotStatusView.setText("Remote control " + (p.isEnabled() ? "on" : "off")
                + " · " + p.status()
                + (last.isEmpty() ? "" : "\nLast command: " + last));
        pilotToggleButton.setText(p.isEnabled() ? "Turn off remote control" : "Turn on remote control");
    }

    private void showAdbSetup() {
        String ip = AdbFix.localAddress();
        new AlertDialog.Builder(this)
                .setTitle("Set up ADB auto-fix (once)")
                .setMessage("1. Settings > System > About: press \"Android TV OS build\" 7 times.\n"
                        + "2. Settings > System > Developer options: turn on USB debugging and "
                        + "Network debugging. If there is a \"Disable ADB authorization timeout\" "
                        + "switch, turn it on too.\n"
                        + "3. Press Pair now. When the TV asks to allow debugging, tick "
                        + "\"Always allow from this computer\" and press Allow.\n\n"
                        + "4. Leave Network debugging on. TV Bridge will restore both permissions automatically."
                        + (ip.isEmpty() ? "" : "\nTV address (for TV Remote): " + ip))
                .setPositiveButton("Pair now", (d, w) -> AdbFix.pair(this, msg -> runOnUiThread(() -> {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                    refreshStatus();
                })))
                .setNeutralButton("Developer options", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(this, "Turn on developer options first (step 1).",
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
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
        // Altura mínima em vez de fixa: fonte grande não corta o texto.
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(12), dp(4), dp(12), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        b.setLayoutParams(lp);
        b.setOnClickListener(listener);
        return b;
    }
}
