package com.henrique.tvremote;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.util.Base64;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

/** Connect screen and remote-control screen. */
public class MainActivity extends Activity {
    private static final int SCAN_REQUEST = 1;
    private static final String PREFS = "remote";
    private static final String KEY_URL = "pairingUrl";

    private Pairing pairing;
    private Session session;
    private boolean resumed;

    // Control screen views; kept across rotations.
    private ScreenView screen;
    private TextView status;
    private TextView message;
    private Button disconnect;
    private LinearLayout pad;
    private boolean online;
    private EditText textBox;
    private Button textSend;
    /** The text being typed on the TV, or null. */
    private String sendingText;
    /** Same limit as TV Bridge's type_text. */
    private static final int MAX_TEXT = 200;
    private AdbFix adbFix;
    private Button tvSetup;
    private Button graphButton;
    private GraphDialog graphDialog;

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        pairing = Pairing.parse(prefs().getString(KEY_URL, null));
        adbFix = new AdbFix(this, text -> runOnUiThread(() -> showAdbMessage(text)));
        show();
        if (savedState == null
                && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            handleIntent(getIntent());
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        startSession();
        adbFix.keepAlive();
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopSession();
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (pairing != null) arrange();
    }

    // ---------- pairing ----------

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void handleIntent(Intent intent) {
        String text = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            text = intent.getDataString();
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            text = intent.getStringExtra(Intent.EXTRA_TEXT);
        } else {
            return;
        }
        setIntent(new Intent(this, MainActivity.class));
        final Pairing next = Pairing.parse(Pairing.find(text));
        if (next == null) {
            alert("That is not a TV Bridge pairing link. It must include the part after #.");
        } else if (pairing == null || !pairing.url().equals(next.url())) {
            // Any app can send us a link, so the user confirms it.
            new AlertDialog.Builder(this)
                    .setTitle("Connect to this TV?")
                    .setMessage("Relay: " + next.host()
                            + (pairing == null ? "" : "\nThis replaces the current TV."))
                    .setPositiveButton("Connect", (d, w) -> connect(next))
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    private void connect(Pairing next) {
        stopSession();
        if (graphDialog != null) graphDialog.dismiss();
        pairing = next;
        prefs().edit().putString(KEY_URL, next.url()).apply();
        show();
        startSession();
    }

    private void forget() {
        stopSession();
        pairing = null;
        prefs().edit().remove(KEY_URL).apply();
        show();
    }

    private void scan() {
        try {
            startActivityForResult(new Intent("com.google.zxing.client.android.SCAN")
                    .putExtra("SCAN_MODE", "QR_CODE_MODE")
                    .putExtra("SAVE_HISTORY", false), SCAN_REQUEST);
        } catch (ActivityNotFoundException e) {
            alert("No QR scanner app found.\n\nScan the code on the TV with your camera or "
                    + "Google Lens, then choose Share and pick TV Remote (or Copy the link and "
                    + "paste it here).");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != SCAN_REQUEST || result != RESULT_OK || data == null) return;
        Pairing next = Pairing.parse(data.getStringExtra("SCAN_RESULT"));
        if (next == null) alert("That QR code is not a TV Bridge pairing link.");
        else connect(next);
    }

    private void alert(String text) {
        new AlertDialog.Builder(this).setMessage(text).setPositiveButton("OK", null).show();
    }

    // ---------- TV setup over ADB ----------

    private void showTvSetup() {
        LinearLayout column = column();
        column.setPadding(dp(20), dp(8), dp(20), 0);
        column.addView(text("Phone and TV must be on the same Wi-Fi.\n"
                + "1. On the TV: Settings > System > About, press \"Android TV OS build\" 7 times.\n"
                + "2. Developer options: turn on USB debugging and Network debugging. If there is a "
                + "\"Disable ADB authorization timeout\" switch, turn it on too.\n"
                + "3. Type the TV's address (TV Bridge shows it under \"Set up ADB auto-fix\") and "
                + "tap Pair.\n"
                + "4. On the TV, tick \"Always allow from this computer\" and press Allow.", 14));
        final EditText input = new EditText(this);
        input.setHint("TV address, e.g. 192.168.1.20");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setText(adbFix.host());
        column.addView(input);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(column);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle("Automatic accessibility fix")
                .setView(scroll)
                .setPositiveButton("Pair", (d, w) -> adbFix.pair(input.getText().toString().trim()))
                .setNegativeButton("Close", null);
        if (adbFix.isPaired()) dialog.setNeutralButton("Unblock now", (d, w) -> adbFix.unblockNow());
        dialog.show();
    }

    private void showAdbMessage(String text) {
        if (isFinishing() || isDestroyed()) return;
        // Without a connected TV there is no message line.
        if (pairing != null) message.setText(text);
        else Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    // ---------- session ----------

    private void startSession() {
        if (!resumed || pairing == null || session != null) return;
        final Session[] self = new Session[1];
        self[0] = new Session(pairing, new Session.Listener() {
            @Override
            public void onState(Session.State state, String detail) {
                ui(() -> showState(state, detail));
            }

            @Override
            public void onScreenshot(String jpegBase64) {
                Bitmap bitmap;
                try {
                    byte[] jpeg = Base64.decode(jpegBase64, Base64.DEFAULT);
                    bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                } catch (IllegalArgumentException e) {
                    return;
                }
                if (bitmap != null) ui(() -> screen.setImageBitmap(bitmap));
            }

            @Override
            public void onMessage(String text) {
                ui(() -> message.setText(text));
            }

            @Override
            public void onTextDone(boolean clear, String text) {
                ui(() -> {
                    if (clear && textBox.getText().toString().equals(sendingText)) {
                        textBox.setText("");
                    }
                    sendingText = null;
                    message.setText(text);
                    updateEnabled();
                });
            }

            @Override
            public void onGraph(GraphText graph, String json, String error) {
                ui(() -> {
                    if (graphDialog != null) graphDialog.display(graph, json, error);
                });
            }

            @Override
            public void onAccessibility(boolean off) {
                ui(off ? adbFix::unblockIfDue : adbFix::accessibilityBack);
            }

            /** Drops updates from a session that was already replaced. */
            private void ui(Runnable action) {
                runOnUiThread(() -> {
                    if (session == self[0]) action.run();
                });
            }
        });
        session = self[0];
        showState(Session.State.CONNECTING, "");
        session.start();
    }

    private void stopSession() {
        if (session != null) session.stop();
        session = null;
        if (graphDialog != null && graphDialog.loading) {
            graphDialog.display(null, null, "Reading interrupted. Tap Refresh to retry.");
        }
        // The answer for a text in flight is lost with the session: keep it in the box.
        if (sendingText != null) {
            sendingText = null;
            message.setText("Text not confirmed. Check the TV before resending.");
            updateEnabled();
        }
    }

    /** Keys wait while a text is being typed: they would land in the middle of it. */
    private void updateEnabled() {
        boolean ready = online && sendingText == null;
        enable(pad, ready);
        textSend.setEnabled(ready);
        graphButton.setEnabled(ready);
    }

    private void sendText() {
        String text = textBox.getText().toString();
        if (text.trim().isEmpty()) {
            message.setText("Type some text first");
        } else if (sendingText != null) {
            message.setText("Still typing the previous text");
        } else if (session == null || !session.sendText(text)) {
            message.setText("Text not sent: the TV is not ready");
        } else {
            sendingText = text;
            message.setText("Typing on the TV…");
            updateEnabled();
        }
    }

    private void showState(Session.State state, String detail) {
        String text;
        int color;
        switch (state) {
            case ONLINE: text = "● Online"; color = Color.rgb(102, 222, 130); break;
            case OFFLINE: text = "● TV offline. Wake it and open TV Bridge."; color = Color.rgb(255, 180, 80); break;
            case NOT_RESPONDING: text = "● TV not responding"; color = Color.rgb(255, 180, 80); break;
            case ERROR: text = "● Error"; color = Color.rgb(255, 110, 110); break;
            default: text = "● Connecting…"; color = Color.LTGRAY;
        }
        status.setText(detail.isEmpty() ? text : text + "\n" + detail);
        status.setTextColor(color);
        online = state == Session.State.ONLINE;
        updateEnabled();
        // A dimmed picture is an old one.
        screen.setAlpha(online ? 1f : 0.4f);
    }

    private static void enable(View view, boolean enabled) {
        if (view instanceof LinearLayout) {
            LinearLayout group = (LinearLayout) view;
            for (int i = 0; i < group.getChildCount(); i++) enable(group.getChildAt(i), enabled);
        } else {
            view.setEnabled(enabled);
        }
    }

    // ---------- UI ----------

    private void show() {
        if (pairing == null) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            showConnect();
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            buildControls();
            arrange();
        }
    }

    private void showConnect() {
        LinearLayout column = column();
        column.setPadding(dp(24), dp(32), dp(24), dp(24));

        TextView title = text("TV Remote", 28);
        column.addView(title);
        column.addView(text("Paste the pairing link shown by TV Bridge on the TV, or scan its QR code. "
                + "The link is a password: it stays only on this phone.", 16));

        final EditText input = new EditText(this);
        input.setHint("https://…/r/…#…");
        input.setSingleLine(true);
        // "Visible password" keeps keyboards from learning or suggesting the token.
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setSaveEnabled(false);
        if (Build.VERSION.SDK_INT >= 26) input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        column.addView(input);

        column.addView(button("Connect", "Connect", v -> {
            Pairing next = Pairing.parse(input.getText().toString());
            if (next == null) input.setError("Paste the full https:// link, including the part after #");
            else connect(next);
        }), new LinearLayout.LayoutParams(-1, dp(64)));
        column.addView(button("Scan QR code", "Scan QR code", v -> scan()),
                new LinearLayout.LayoutParams(-1, dp(64)));
        column.addView(button("TV setup (ADB auto-fix)", "TV setup", v -> showTvSetup()),
                new LinearLayout.LayoutParams(-1, dp(64)));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(column);
        setContentView(scroll);
    }

    // The Activity handles rotations in place. This window stays open while arrange()
    // rebuilds the controls underneath it, including during a pending read.
    private final class GraphDialog extends Dialog {
        private final TextView heading = text("", 14);
        private final TextView tree = text("", 12);
        private final ScrollView scroll = new ScrollView(MainActivity.this);
        private final Button refresh, copy, copyJson, share;
        private boolean loading;
        private GraphText graph;
        private String json;

        GraphDialog() {
            super(MainActivity.this, android.R.style.Theme_Material_NoActionBar);
            LinearLayout root = column();
            root.setPadding(dp(8), dp(4), dp(8), dp(4));
            Button close = button("Close", "Close graph", v -> dismiss());
            close.setTextSize(14);
            LinearLayout top = new LinearLayout(MainActivity.this);
            top.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
            top.addView(close, -2, dp(48));
            root.addView(top);
            refresh = button("Refresh", "Read the TV graph again", v -> refresh());
            copy = button("Copy", "Copy formatted graph", v -> copy(graph.toString()));
            copyJson = button("Copy JSON", "Copy graph as JSON", v -> copy(json));
            share = button("Share", "Share formatted graph", v -> share());
            LinearLayout actions = row(refresh, copy, copyJson, share);
            for (int i = 0; i < actions.getChildCount(); i++) {
                ((Button) actions.getChildAt(i)).setTextSize(13);
            }
            root.addView(actions, -1, dp(48));
            tree.setTypeface(Typeface.MONOSPACE);
            tree.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
            scroll.addView(tree);
            root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
            setContentView(root);
            setOnDismissListener(d -> {
                if (graphDialog == this) graphDialog = null;
            });
        }

        void refresh() {
            if (loading) return;
            if (!online || session == null) {
                display(null, null, "TV unavailable. Reconnect and tap Refresh.");
                return;
            }
            display(null, null, null);
            session.requestGraph();
        }

        void display(GraphText result, String raw, String error) {
            graph = result;
            json = raw;
            loading = result == null && error == null;
            refresh.setEnabled(!loading);
            copy.setEnabled(result != null);
            copyJson.setEnabled(result != null);
            share.setEnabled(result != null);
            heading.setText(result == null ? "TV graph" : result.header);
            scroll.scrollTo(0, 0);
            if (result == null) {
                tree.setText(loading ? "Reading TV graph…" : error);
                return;
            }
            SpannableString body = new SpannableString(result.body);
            for (int start : result.focused) {
                body.setSpan(new BackgroundColorSpan(Color.rgb(0, 89, 105)), start,
                        result.body.indexOf('\n', start), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            tree.setText(body);
            if (!result.focused.isEmpty()) {
                tree.post(() -> {
                    android.text.Layout layout = tree.getLayout();
                    if (graph != result || layout == null) return;
                    int line = layout.getLineForOffset(result.focused.get(0));
                    scroll.scrollTo(0, Math.max(0, layout.getLineTop(line) - scroll.getHeight() / 3));
                });
            }
        }

        private void copy(String value) {
            try {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("TV graph", value));
                Toast.makeText(MainActivity.this, "Graph copied", Toast.LENGTH_SHORT).show();
            } catch (RuntimeException e) {
                Toast.makeText(MainActivity.this, "Could not copy this graph", Toast.LENGTH_LONG).show();
            }
        }

        private void share() {
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, graph.toString());
            try {
                startActivity(Intent.createChooser(send, "Share TV graph"));
            } catch (RuntimeException e) {
                Toast.makeText(MainActivity.this, "Could not share this graph", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void buildControls() {
        screen = new ScreenView(this);
        screen.setBackgroundColor(Color.BLACK);
        screen.setTapListener((nx, ny) -> {
            if (sendingText != null) return;
            screen.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            try {
                send("Tap", new JSONObject().put("cmd", "click_xy").put("nx", nx).put("ny", ny));
            } catch (JSONException ignored) {
            }
        });
        status = text("", 16);
        message = text("", 14);
        message.setMaxLines(3);
        textBox = new EditText(this);
        textBox.setHint("Text to type on the TV");
        textBox.setContentDescription("Text to type on the TV");
        textBox.setSingleLine(true);
        textBox.setImeOptions(EditorInfo.IME_ACTION_SEND);
        textBox.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_TEXT)});
        // It may hold a password: not saved in instance state, not offered to autofill.
        textBox.setSaveEnabled(false);
        if (Build.VERSION.SDK_INT >= 26) textBox.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        textBox.setOnEditorActionListener((view, action, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER;
            if (!enter && action != EditorInfo.IME_ACTION_SEND && action != EditorInfo.IME_ACTION_DONE) {
                return false;
            }
            // A hardware Enter reports down and up: send once.
            if (event == null || event.getAction() == KeyEvent.ACTION_DOWN) sendText();
            return true;
        });
        textSend = button("Send", "Send text to the TV", v -> sendText());
        textSend.setTextSize(16);
        graphButton = button("Graph", "Inspect the TV accessibility graph", v -> {
            graphDialog = new GraphDialog();
            graphDialog.show();
            graphDialog.refresh();
        });
        graphButton.setTextSize(14);
        tvSetup = button("TV setup", "Set up automatic accessibility fix", v -> showTvSetup());
        tvSetup.setTextSize(14);
        disconnect = button("Disconnect", "Disconnect and forget this TV", v ->
                new AlertDialog.Builder(this)
                        .setMessage("Forget this TV? You will need the pairing link again.")
                        .setPositiveButton("Disconnect", (d, w) -> forget())
                        .setNegativeButton("Cancel", null)
                        .show());
        disconnect.setTextSize(14);
    }

    /** (Re)places the control views for the current orientation. */
    private void arrange() {
        detach(screen);
        detach(status);
        detach(message);
        detach(disconnect);
        detach(textBox);
        detach(textSend);
        detach(tvSetup);
        detach(graphButton);
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(tvSetup, new LinearLayout.LayoutParams(-2, dp(48)));
        header.addView(disconnect, new LinearLayout.LayoutParams(-2, dp(48)));

        LinearLayout dpad = column();
        int dpadHeight = dpadRowHeight();
        dpad.addView(row(null, key("▲", "Up", "up"), null), rowParams(landscape, dpadHeight));
        dpad.addView(row(key("◀", "Left", "left"), key("OK", "OK", "ok"), key("▶", "Right", "right")),
                rowParams(landscape, dpadHeight));
        dpad.addView(row(null, key("▼", "Down", "down"), null), rowParams(landscape, dpadHeight));
        dpad.addView(row(key("Back", "Back", "back"), key("Home", "Home", "home"),
                key("⏯", "Play or pause", "play_pause")), rowParams(landscape, dpadHeight));
        dpad.addView(row(volume("Vol −", "Volume down", -1), volume("Vol +", "Volume up", 1)),
                rowParams(landscape, dpadHeight));

        LinearLayout numbers = column();
        int numberHeight = numberRowHeight();
        numbers.addView(row(digit(1), digit(2), digit(3)), rowParams(landscape, numberHeight));
        numbers.addView(row(digit(4), digit(5), digit(6)), rowParams(landscape, numberHeight));
        numbers.addView(row(digit(7), digit(8), digit(9)), rowParams(landscape, numberHeight));
        numbers.addView(row(null, digit(0), null), rowParams(landscape, numberHeight));

        LinearLayout textRow = new LinearLayout(this);
        textRow.setGravity(Gravity.CENTER_VERTICAL);
        textRow.addView(textBox, new LinearLayout.LayoutParams(0, -2, 1));
        textRow.addView(textSend, new LinearLayout.LayoutParams(-2, dp(48)));

        textRow.addView(graphButton, new LinearLayout.LayoutParams(-2, dp(48)));

        // Landscape has little height: the number keys sit beside the D-pad, not under it.
        if (landscape) {
            pad = new LinearLayout(this);
            pad.addView(dpad, new LinearLayout.LayoutParams(0, -1, 1));
            LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(0, -1, 1);
            beside.leftMargin = dp(8);
            pad.addView(numbers, beside);
        } else {
            pad = column();
            pad.addView(dpad);
            pad.addView(numbers);
        }
        updateEnabled();

        LinearLayout root = new LinearLayout(this);
        // Takes the initial focus, so the phone keyboard only opens when the box is tapped.
        root.setFocusableInTouchMode(true);
        root.setPadding(dp(8), dp(8), dp(8), dp(8));
        if (landscape) {
            root.setOrientation(LinearLayout.HORIZONTAL);
            root.addView(screen, new LinearLayout.LayoutParams(0, -1, 1));
            LinearLayout side = column();
            side.setPadding(dp(8), 0, 0, 0);
            side.addView(header);
            side.addView(textRow);
            side.addView(message);
            side.addView(pad, new LinearLayout.LayoutParams(-1, 0, 1));
            root.addView(side, new LinearLayout.LayoutParams(0, -1, 1));
        } else {
            root.setOrientation(LinearLayout.VERTICAL);
            root.addView(header);
            root.addView(screen, new LinearLayout.LayoutParams(-1, 0, 1));
            root.addView(textRow);
            root.addView(message);
            root.addView(pad);
        }
        setContentView(root);
        root.requestFocus();
    }

    private static void detach(View view) {
        if (view.getParent() != null) {
            ((android.view.ViewGroup) view.getParent()).removeView(view);
        }
    }

    private LinearLayout.LayoutParams rowParams(boolean landscape, int portraitHeight) {
        // Landscape shares the height; portrait uses fixed rows.
        return landscape ? new LinearLayout.LayoutParams(-1, 0, 1)
                : new LinearLayout.LayoutParams(-1, dp(portraitHeight));
    }

    // Shorter rows on short phones, so the TV picture keeps some room in portrait.
    private int dpadRowHeight() {
        return getResources().getConfiguration().screenHeightDp >= 720 ? 60 : 48;
    }

    private int numberRowHeight() {
        return getResources().getConfiguration().screenHeightDp >= 720 ? 44 : 36;
    }

    private LinearLayout row(View... cells) {
        LinearLayout row = new LinearLayout(this);
        for (View cell : cells) {
            row.addView(cell == null ? new View(this) : cell, new LinearLayout.LayoutParams(0, -1, 1));
        }
        return row;
    }

    private Button key(String label, String description, String key) {
        return command(label, description, "key", "key", key);
    }

    private Button digit(int number) {
        String value = String.valueOf(number);
        return key(value, "Number " + number, value);
    }

    private Button volume(String label, String description, int delta) {
        return command(label, description, "volume", "delta", delta);
    }

    private Button command(String label, String description, String cmd, String param, Object value) {
        return button(label, description, v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            try {
                send(description, new JSONObject().put("cmd", cmd).put(param, value));
            } catch (JSONException ignored) {
            }
        });
    }

    private void send(String label, JSONObject command) {
        if (session != null) session.send(label, command);
    }

    private Button button(String label, String description, View.OnClickListener click) {
        Button button = new Button(this);
        button.setText(label);
        button.setContentDescription(description);
        button.setAllCaps(false);
        button.setTextSize(20);
        button.setPadding(dp(4), 0, dp(4), 0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setOnClickListener(click);
        return button;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private TextView text(String value, int sp) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setPadding(dp(4), dp(4), dp(4), dp(4));
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
