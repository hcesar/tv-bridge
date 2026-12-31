package com.henrique.tvbridge;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class TvAccessibilityService extends AccessibilityService {
    public static volatile TvAccessibilityService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private TextView overlayButton;
    private WindowManager.LayoutParams overlayParams;
    private int nodeCount;
    private volatile String lastForegroundPackage = "";

    /** Avisado quando a automação do Max termina (pilotagem remota espera nisto). */
    public volatile java.util.function.BiConsumer<Boolean, String> autoDoneListener;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        showOverlay();
        toast("TV Bridge: acessibilidade ativa");
        // Pilotagem remota religa sozinha com a acessibilidade.
        RemotePilot.get(this).start();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getPackageName() != null) {
            lastForegroundPackage = event.getPackageName().toString();
        }
    }

    public String foregroundPackage() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && root.getPackageName() != null) {
            return root.getPackageName().toString();
        }
        return lastForegroundPackage;
    }

    public boolean isAutoRunning() { return autoStep != 0; }
    public String autoLogText() { return autoLog.toString(); }
    public void postToMain(Runnable runnable) { handler.post(runnable); }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        hideOverlay();
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    // ---------- overlay ----------

    private void showOverlay() {
        if (overlayButton != null) return;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        overlayButton = new TextView(this);
        overlayButton.setText("LER\nTELA");
        overlayButton.setTextColor(Color.WHITE);
        overlayButton.setTextSize(13);
        overlayButton.setGravity(Gravity.CENTER);
        overlayButton.setPadding(22, 16, 22, 16);
        overlayButton.setBackgroundColor(0xCC1565C0);

        overlayParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        overlayParams.gravity = Gravity.TOP | Gravity.END;
        overlayParams.x = 24;
        overlayParams.y = 160;

        overlayButton.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private int startX, startY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = overlayParams.x;
                        startY = overlayParams.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - downX;
                        float dy = e.getRawY() - downY;
                        if (Math.abs(dx) > 18 || Math.abs(dy) > 18) moved = true;
                        if (moved) {
                            // gravity END: arrastar para a direita diminui x
                            overlayParams.x = Math.max(0, startX - (int) dx);
                            overlayParams.y = Math.max(0, startY + (int) dy);
                            windowManager.updateViewLayout(overlayButton, overlayParams);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) capture("botão flutuante");
                        return true;
                    default:
                        return false;
                }
            }
        });

        try {
            windowManager.addView(overlayButton, overlayParams);
        } catch (Exception ex) {
            overlayButton = null;
        }
    }

    private void hideOverlay() {
        if (overlayButton != null && windowManager != null) {
            try { windowManager.removeView(overlayButton); } catch (Exception ignored) {}
        }
        overlayButton = null;
    }

    public void setOverlayVisible(boolean visible) {
        if (visible) showOverlay(); else hideOverlay();
    }

    public boolean isOverlayVisible() {
        return overlayButton != null;
    }

    // ---------- ações agendadas (a partir da tela do app) ----------

    public void scheduleCapture(long delayMs) {
        handler.postDelayed(() -> capture("agendado"), delayMs);
    }

    public void scheduleClickText(String text, long delayMs) {
        handler.postDelayed(() -> clickText(text), delayMs);
    }

    public void scheduleGlobal(int action, long delayMs) {
        handler.postDelayed(() -> {
            boolean ok = performGlobalAction(action);
            Store.lastAction = "global " + action + " -> " + ok;
            toast("TV Bridge: " + Store.lastAction);
        }, delayMs);
    }

    // ---------- leitura da tela ----------

    public void capture(String reason) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        StringBuilder sb = new StringBuilder();
        sb.append("TV Bridge 1.0 — leitura de tela (").append(reason).append(")\n");
        sb.append("Quando: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append("\n");
        if (root == null) {
            sb.append("Sem janela ativa (rootInActiveWindow nulo).\n");
        } else {
            sb.append("Pacote: ").append(root.getPackageName()).append("\n");
            sb.append("Janela: ").append(root.getWindowId()).append("\n\n");
            nodeCount = 0;
            dumpNode(root, 0, sb);
            sb.append("\nTotal de nós: ").append(nodeCount).append("\n");
        }
        String report = sb.toString();
        Store.lastReport = report;
        String saved = saveText(report);
        Store.lastAction = "leitura salva em " + saved;
        toast("TV Bridge: tela lida (" + nodeCount + " nós). Volte ao app para ver.");
        takeShot();
    }

    private void dumpNode(AccessibilityNodeInfo node, int depth, StringBuilder sb) {
        if (node == null || nodeCount >= 900 || depth > 24) return;
        nodeCount++;
        for (int i = 0; i < depth; i++) sb.append("  ");
        String cls = node.getClassName() == null ? "?" : node.getClassName().toString();
        int dot = cls.lastIndexOf('.');
        if (dot >= 0) cls = cls.substring(dot + 1);
        sb.append(cls);
        CharSequence text = node.getText();
        CharSequence desc = node.getContentDescription();
        if (text != null && text.length() > 0) sb.append(" \"").append(text).append("\"");
        if (desc != null && desc.length() > 0) sb.append(" [desc: ").append(desc).append("]");
        String viewId = node.getViewIdResourceName();
        if (viewId != null) sb.append(" #").append(viewId);
        List<String> flags = new ArrayList<>();
        if (node.isClickable()) flags.add("clicável");
        if (node.isFocusable()) flags.add("focável");
        if (node.isFocused()) flags.add("FOCADO");
        if (node.isSelected()) flags.add("selecionado");
        if (node.isScrollable()) flags.add("rolável");
        if (node.isCheckable()) flags.add(node.isChecked() ? "marcado" : "desmarcado");
        if (!node.isEnabled()) flags.add("desabilitado");
        if (!flags.isEmpty()) sb.append(" {").append(String.join(", ", flags)).append("}");
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        sb.append(" (").append(b.left).append(",").append(b.top)
          .append("-").append(b.right).append(",").append(b.bottom).append(")\n");
        for (int i = 0; i < node.getChildCount(); i++) {
            dumpNode(node.getChild(i), depth + 1, sb);
        }
    }

    private void takeShot() {
        boolean wasVisible = overlayButton != null;
        if (wasVisible) overlayButton.setVisibility(View.INVISIBLE);
        handler.postDelayed(() -> {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult result) {
                        if (wasVisible && overlayButton != null) overlayButton.setVisibility(View.VISIBLE);
                        try {
                            HardwareBuffer buffer = result.getHardwareBuffer();
                            Bitmap hw = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                            Bitmap bmp = hw == null ? null : hw.copy(Bitmap.Config.ARGB_8888, false);
                            buffer.close();
                            if (bmp != null) {
                                String saved = savePng(bmp);
                                Store.lastAction += " | screenshot em " + saved;
                            } else {
                                Store.lastAction += " | screenshot vazio";
                            }
                        } catch (Exception ex) {
                            Store.lastAction += " | screenshot falhou: " + ex.getMessage();
                        }
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        if (wasVisible && overlayButton != null) overlayButton.setVisibility(View.VISIBLE);
                        Store.lastAction += " | screenshot recusado, código " + errorCode;
                    }
                });
            } catch (Exception ex) {
                if (wasVisible && overlayButton != null) overlayButton.setVisibility(View.VISIBLE);
                Store.lastAction += " | screenshot exceção: " + ex.getMessage();
            }
        }, 350);
    }

    // ---------- clique por texto ----------

    public void clickText(String needle) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            Store.lastAction = "clique: sem janela ativa";
            toast("TV Bridge: sem janela ativa");
            return;
        }
        AccessibilityNodeInfo found = findByText(root, needle.toLowerCase(Locale.ROOT));
        if (found == null) {
            Store.lastAction = "clique: não achei \"" + needle + "\" em " + root.getPackageName();
            toast("TV Bridge: não achei \"" + needle + "\"");
            capture("clique falhou");
            return;
        }
        String label = labelOf(found);
        AccessibilityNodeInfo target = found;
        while (target != null && !target.isClickable()) target = target.getParent();
        boolean ok = false;
        String how = "";
        if (target != null) {
            ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            how = "ACTION_CLICK";
        }
        if (!ok) {
            Rect b = new Rect();
            found.getBoundsInScreen(b);
            ok = tapAt(b.centerX(), b.centerY());
            how = "gesto em (" + b.centerX() + "," + b.centerY() + ")";
        }
        Store.lastAction = "clique \"" + needle + "\" -> " + label + " via " + how + " = " + ok;
        toast("TV Bridge: " + Store.lastAction);
        handler.postDelayed(() -> capture("depois do clique"), 2500);
    }

    private AccessibilityNodeInfo findByText(AccessibilityNodeInfo node, String needleLower) {
        if (node == null) return null;
        CharSequence text = node.getText();
        CharSequence desc = node.getContentDescription();
        if ((text != null && text.toString().toLowerCase(Locale.ROOT).contains(needleLower))
                || (desc != null && desc.toString().toLowerCase(Locale.ROOT).contains(needleLower))) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findByText(node.getChild(i), needleLower);
            if (r != null) return r;
        }
        return null;
    }

    private String labelOf(AccessibilityNodeInfo node) {
        CharSequence t = node.getText();
        if (t != null && t.length() > 0) return "\"" + t + "\"";
        CharSequence d = node.getContentDescription();
        if (d != null && d.length() > 0) return "[desc: " + d + "]";
        return String.valueOf(node.getClassName());
    }

    private boolean tapAt(int x, int y) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 90))
                .build();
        return dispatchGesture(gesture, null, null);
    }

    // ---------- automação: abrir o Max e tocar sem o usuário tocar em nada ----------

    private static final int AUTO_HOME = 1;
    private static final int AUTO_DETAIL = 2;
    private static final int AUTO_SEARCH = 3;
    private static final int AUTO_RESULTS = 4;
    private static final int AUTO_PLAYER = 5;
    private static final int AUTO_OPEN_SEARCH = 6;

    private final List<String> autoVariants = new ArrayList<>();
    private final StringBuilder autoLog = new StringBuilder();
    private int autoStep = 0;
    private long autoDeadline = 0;
    private long autoStepSince = 0;
    private int autoDetailClicks = 0;
    private boolean autoSearched = false;
    private String autoQuery = "";
    private String autoSearchText = "";
    private final java.util.Set<String> autoTriedCards = new java.util.HashSet<>();

    private final Runnable autoPoll = new Runnable() {
        @Override public void run() { autoTick(); }
    };

    public void playOnMax(String queryRaw) {
        playOnMax(queryRaw, false);
    }

    public void searchAndPlayOnMax(String queryRaw) {
        playOnMax(queryRaw, true);
    }

    private void playOnMax(String queryRaw, boolean searchFirst) {
        autoQuery = queryRaw == null ? "" : queryRaw.trim();
        autoVariants.clear();
        String norm = normalize(autoQuery);
        if (!norm.isEmpty()) autoVariants.add(norm);
        // Apelidos pt-BR -> título como o Max rotula
        if (norm.contains("largados e pelados")) autoVariants.add("naked and afraid");
        if (norm.contains("naked and afraid")) autoVariants.add("largados e pelados");
        // Na busca digita o título em inglês quando há apelido; senão, como escrito.
        autoSearchText = norm.contains("largados e pelados") ? "Naked and Afraid" : autoQuery;
        autoLog.setLength(0);
        autoTriedCards.clear();
        autoDetailClicks = 0;
        autoSearched = searchFirst;
        autoDeadline = SystemClock.uptimeMillis() + 60000;
        autoStepSince = SystemClock.uptimeMillis();
        autoStep = searchFirst ? AUTO_OPEN_SEARCH : AUTO_HOME;
        logAuto("Pedido: " + (autoQuery.isEmpty() ? "(retomar Continue Watching)" : autoQuery)
                + " | modo: " + (searchFirst ? "busca no Max" : "Continue Watching/home")
                + " | variantes: " + autoVariants);
        Intent intent = getPackageManager().getLaunchIntentForPackage("com.wbd.stream");
        if (intent == null) intent = getPackageManager().getLeanbackLaunchIntentForPackage("com.wbd.stream");
        if (intent == null) { finishAuto(false, "Max não encontrado neste aparelho"); return; }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
        logAuto("Max aberto; procurando o cartão…");
        setOverlayStatus("MAX…");
        handler.removeCallbacks(autoPoll);
        handler.postDelayed(autoPoll, 1800);
    }

    private void logAuto(String msg) {
        autoLog.append("• ").append(msg).append("\n");
        Store.lastAction = msg;
    }

    private void setOverlayStatus(String text) {
        if (overlayButton != null) overlayButton.setText(text);
    }

    private void finishAuto(boolean ok, String msg) {
        autoStep = 0;
        handler.removeCallbacks(autoPoll);
        logAuto((ok ? "SUCESSO: " : "FALHOU: ") + msg);
        setOverlayStatus("LER\nTELA");
        toast("TV Bridge: " + msg);
        // Relatório final = log da automação + leitura da tela onde parou
        String log = "TV Bridge 1.0 — automação Max\n" + autoLog + "\n";
        capture("fim da automação");
        Store.lastReport = log + Store.lastReport;
        java.util.function.BiConsumer<Boolean, String> listener = autoDoneListener;
        if (listener != null) listener.accept(ok, msg);
    }

    private void autoTick() {
        if (autoStep == 0) return;
        if (SystemClock.uptimeMillis() > autoDeadline) {
            finishAuto(false, "tempo esgotado na etapa " + autoStep);
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        String pkg = root == null || root.getPackageName() == null ? "" : root.getPackageName().toString();
        if (root == null || !pkg.equals("com.wbd.stream")) {
            handler.postDelayed(autoPoll, 900);
            return;
        }
        long inStep = SystemClock.uptimeMillis() - autoStepSince;

        // Tocando? Sessão de mídia é a prova mais forte.
        String playing = mediaPlayingTitle();
        if (playing != null && (autoStep == AUTO_DETAIL || autoStep == AUTO_PLAYER)) {
            finishAuto(true, "tocando no Max: " + playing);
            return;
        }
        // Controles do player visíveis também provam reprodução.
        if (autoStep == AUTO_PLAYER && findExactLabel(root, "pause", "pausar") != null) {
            finishAuto(true, "player do Max tocando (botão Pause visível)");
            return;
        }

        switch (autoStep) {
            case AUTO_HOME: {
                AccessibilityNodeInfo card = findCard(root);
                if (card != null) {
                    logAuto("Cartão encontrado: " + labelOf(card));
                    markTried(card);
                    if (clickNode(card)) {
                        autoStep = AUTO_DETAIL;
                        autoStepSince = SystemClock.uptimeMillis();
                        setOverlayStatus("ABRIU…");
                    }
                } else if (inStep > 7000 && !autoSearched && !autoVariants.isEmpty()) {
                    AccessibilityNodeInfo search = findExactLabel(root, "search", "buscar");
                    if (search != null && clickNode(search)) {
                        autoSearched = true;
                        autoStep = AUTO_SEARCH;
                        autoStepSince = SystemClock.uptimeMillis();
                        logAuto("Não estava na home; abrindo a busca do Max…");
                        setOverlayStatus("BUSCA…");
                    } else if (inStep > 15000) {
                        finishAuto(false, "não achei o programa nem o botão de busca na home do Max");
                        return;
                    }
                } else if (inStep > 20000) {
                    finishAuto(false, "não achei \"" + autoQuery + "\" na home do Max");
                    return;
                }
                break;
            }
            case AUTO_OPEN_SEARCH: {
                if (findSearchField(root) != null) {
                    autoStep = AUTO_SEARCH;
                    autoStepSince = SystemClock.uptimeMillis();
                } else {
                    AccessibilityNodeInfo search = findExactLabel(root, "search", "buscar");
                    if (search != null && clickNode(search)) {
                        logAuto("Abrindo a busca do Max…");
                        setOverlayStatus("BUSCA…");
                        autoStep = AUTO_SEARCH;
                        autoStepSince = SystemClock.uptimeMillis();
                    } else if (inStep > 20000) {
                        finishAuto(false, "abri o Max, mas não achei o botão Search");
                        return;
                    }
                }
                break;
            }
            case AUTO_SEARCH: {
                AccessibilityNodeInfo field = findSearchField(root);
                if (field != null) {
                    clickNode(field);
                    Bundle args = new Bundle();
                    args.putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            autoSearchText);
                    boolean ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                    logAuto("Busca digitada (" + ok + "): " + autoSearchText);
                    autoStep = AUTO_RESULTS;
                    autoStepSince = SystemClock.uptimeMillis();
                } else if (inStep > 12000) {
                    finishAuto(false, "abri a busca, mas não achei o campo de texto");
                    return;
                }
                break;
            }
            case AUTO_RESULTS: {
                AccessibilityNodeInfo card = findCard(root);
                if (card != null && inStep > 1500) {
                    logAuto("Resultado encontrado: " + labelOf(card));
                    markTried(card);
                    if (clickNode(card)) {
                        autoStep = AUTO_DETAIL;
                        autoStepSince = SystemClock.uptimeMillis();
                    }
                } else if (inStep > 15000) {
                    finishAuto(false, "a busca do Max não mostrou \"" + autoQuery + "\"");
                    return;
                }
                break;
            }
            case AUTO_DETAIL: {
                if (isSearchScreen(root) && inStep > 2500) {
                    logAuto("O clique não saiu da busca; tentando o próximo resultado…");
                    autoStep = AUTO_RESULTS;
                    autoStepSince = SystemClock.uptimeMillis() - 2000;
                    break;
                }
                AccessibilityNodeInfo play = findPlayButton(root);
                if (play != null) {
                    logAuto("Botão de tocar: " + labelOf(play));
                    if (clickNode(play)) {
                        autoStep = AUTO_PLAYER;
                        autoStepSince = SystemClock.uptimeMillis();
                        setOverlayStatus("PLAY…");
                    }
                } else if (inStep > 6000 && autoDetailClicks < 1) {
                    // Sem botão Play visível: pode ser lista de episódios.
                    AccessibilityNodeInfo ep = findEpisode(root);
                    if (ep != null) {
                        autoDetailClicks++;
                        logAuto("Clicando no episódio: " + labelOf(ep));
                        clickNode(ep);
                        autoStepSince = SystemClock.uptimeMillis();
                    } else if (inStep > 15000) {
                        finishAuto(false, "abri o programa, mas não achei Play nem episódio");
                        return;
                    }
                } else if (inStep > 20000) {
                    // Cartão do Continue Watching costuma tocar direto;
                    // se nada provou reprodução até aqui, reporta onde parou.
                    finishAuto(false, "cliquei, mas não confirmei reprodução (sem sessão de mídia nem Pause)");
                    return;
                }
                break;
            }
            case AUTO_PLAYER: {
                if (inStep > 15000) {
                    finishAuto(false, "apertei Play, mas não confirmei reprodução");
                    return;
                }
                break;
            }
        }
        handler.postDelayed(autoPoll, 900);
    }

    private String normalize(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD);
        n = n.replaceAll("\\p{M}", "");
        n = n.replaceAll("[\\u2066-\\u2069\\u200e\\u200f\\ufeff]", "");
        return n.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    private void collect(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out) {
        if (node == null || out.size() > 1200) return;
        out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) collect(node.getChild(i), out);
    }

    private String nodeLabelNorm(AccessibilityNodeInfo node) {
        CharSequence t = node.getText();
        CharSequence d = node.getContentDescription();
        String s = (t == null ? "" : t.toString()) + " | " + (d == null ? "" : d.toString());
        return normalize(s);
    }

    private boolean hasClickableAncestor(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo n = node;
        while (n != null) {
            if (n.isClickable()) return true;
            n = n.getParent();
        }
        return false;
    }

    private AccessibilityNodeInfo findCard(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        AccessibilityNodeInfo best = null;
        int bestScore = -1;
        for (AccessibilityNodeInfo node : all) {
            String label = nodeLabelNorm(node);
            String cls = node.getClassName() == null ? "" : node.getClassName().toString();
            // Nunca o próprio campo de busca nem o anúncio de resultados:
            // na 0.3 ele clicou no EditText "happy feet" achando que era o filme.
            if (label.isEmpty() || node.isEditable() || cls.endsWith("EditText")
                    || label.contains("results found") || label.contains("resultados")
                    || label.contains("text input field") || label.contains("clear search")
                    || label.startsWith("menu for") || label.startsWith("menu de")) continue;
            Rect tb = new Rect();
            node.getBoundsInScreen(tb);
            if (autoTriedCards.contains(label + "@" + tb.top)) continue;
            int score = -1;
            if (autoVariants.isEmpty()) {
                if (label.contains("continue watching") || label.contains("continuar assistindo")) score = 10;
            } else {
                for (String v : autoVariants) {
                    if (label.contains(v)) { score = 10; break; }
                }
            }
            if (score < 0) continue;
            for (String v : autoVariants) {
                if (label.equals(v) || label.startsWith(v + " button") || label.startsWith(v + ",")
                        || label.startsWith(v + " season") || label.startsWith(v + " temporada")) {
                    score += 40; // título exato vence variantes (ex.: Latam)
                }
            }
            if (label.contains(", button,")) score += 30; // cartão de resultado do Max
            if (label.contains("latam") && !normalize(autoQuery).contains("latam")) score -= 20;
            if (label.contains("continue watching") || label.contains("continuar assistindo")) score += 100;
            if (label.contains("season") || label.contains("temporada")) score += 5;
            if (!hasClickableAncestor(node)) continue;
            Rect b = new Rect();
            node.getBoundsInScreen(b);
            if (b.width() < 80 || b.height() < 40) continue;
            if (score > bestScore) { bestScore = score; best = node; }
        }
        return best;
    }

    private AccessibilityNodeInfo findExactLabel(AccessibilityNodeInfo root, String... labels) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        for (AccessibilityNodeInfo node : all) {
            String label = nodeLabelNorm(node);
            for (String wanted : labels) {
                if (label.equals(wanted) && hasClickableAncestor(node)) return node;
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findPlayButton(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        String[] starts = {"play", "resume", "watch now", "assistir", "continuar", "retomar", "tocar"};
        AccessibilityNodeInfo best = null;
        int bestScore = -1;
        for (AccessibilityNodeInfo node : all) {
            String label = nodeLabelNorm(node);
            if (label.isEmpty() || label.contains("continue watching")
                    || label.contains("continuar assistindo")) continue;
            int score = -1;
            for (String s : starts) {
                if (label.equals(s)) score = 50;
                else if (label.startsWith(s + " ") || label.startsWith(s + ":")) score = 30;
            }
            if (score < 0 || !hasClickableAncestor(node)) continue;
            Rect b = new Rect();
            node.getBoundsInScreen(b);
            if (b.width() < 40 || b.height() < 24) continue;
            if (score > bestScore) { bestScore = score; best = node; }
        }
        return best;
    }

    private AccessibilityNodeInfo findEpisode(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        for (AccessibilityNodeInfo node : all) {
            String label = nodeLabelNorm(node);
            boolean episode = (label.contains("season") || label.contains("temporada"))
                    && (label.contains("episode") || label.contains("episodio"));
            if (episode && hasClickableAncestor(node)) return node;
        }
        return null;
    }

    private AccessibilityNodeInfo findSearchField(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        for (AccessibilityNodeInfo node : all) {
            String cls = node.getClassName() == null ? "" : node.getClassName().toString();
            if (cls.endsWith("EditText") || node.isEditable()) return node;
        }
        return null;
    }

    private void markTried(AccessibilityNodeInfo node) {
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        autoTriedCards.add(nodeLabelNorm(node) + "@" + b.top);
    }

    private boolean isSearchScreen(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        for (AccessibilityNodeInfo node : all) {
            String label = nodeLabelNorm(node);
            if (label.contains("results found") || label.contains("text input field")) return true;
        }
        return false;
    }

    private boolean clickNode(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo target = node;
        while (target != null && !target.isClickable()) target = target.getParent();
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        int w = getResources().getDisplayMetrics().widthPixels;
        int h = getResources().getDisplayMetrics().heightPixels;
        int x = Math.max(10, Math.min(w - 10, b.centerX()));
        int y = Math.max(10, Math.min(h - 10, b.centerY()));
        return tapAt(x, y);
    }

    private String mediaPlayingTitle() {
        try {
            MediaSessionManager manager =
                    (MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
            List<MediaController> sessions = manager.getActiveSessions(
                    new ComponentName(this, MediaListener.class));
            for (MediaController c : sessions) {
                if (!"com.wbd.stream".equals(c.getPackageName())) continue;
                PlaybackState state = c.getPlaybackState();
                if (state != null && (state.getState() == PlaybackState.STATE_PLAYING
                        || state.getState() == PlaybackState.STATE_BUFFERING)) {
                    MediaMetadata md = c.getMetadata();
                    String title = md == null ? null
                            : md.getString(MediaMetadata.METADATA_KEY_TITLE);
                    return title == null || title.isEmpty() ? "(sem título na sessão)" : title;
                }
            }
        } catch (Exception ignored) {
            // Sem acesso a notificações: a prova vem do botão Pause.
        }
        return null;
    }

    // ---------- API para a pilotagem remota (CommandExecutor) ----------

    public void collectPublic(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out) {
        collect(node, out);
    }

    public List<android.view.accessibility.AccessibilityWindowInfo> windowsPublic() {
        try { return getWindows(); } catch (Exception e) { return new ArrayList<>(); }
    }

    public String normalizePublic(String s) { return normalize(s); }
    public String nodeLabelNormPublic(AccessibilityNodeInfo node) { return nodeLabelNorm(node); }
    public boolean clickNodePublic(AccessibilityNodeInfo node) { return clickNode(node); }
    public boolean tapAtPublic(int x, int y) { return tapAt(x, y); }
    public boolean swipePublic(int x1, int y1, int x2, int y2, int durationMs) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(
                        path, 0, Math.max(50, Math.min(2000, durationMs))))
                .build();
        return dispatchGesture(gesture, null, null);
    }
    public AccessibilityNodeInfo findSearchFieldPublic(AccessibilityNodeInfo root) {
        return findSearchField(root);
    }

    public static String labelOfNode(AccessibilityNodeInfo node) {
        CharSequence t = node.getText();
        CharSequence d = node.getContentDescription();
        StringBuilder sb = new StringBuilder();
        if (t != null && t.length() > 0) sb.append(t);
        if (d != null && d.length() > 0) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(d);
        }
        return sb.length() > 0 ? sb.toString() : String.valueOf(node.getClassName());
    }

    public AccessibilityNodeInfo focusedNode() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused != null) return focused;
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        for (AccessibilityNodeInfo node : all) {
            if (node.isAccessibilityFocused() || node.isFocused()) return node;
        }
        return null;
    }

    public AccessibilityNodeInfo focusedEditable(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused != null && focused.isEditable()) return focused;
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        for (AccessibilityNodeInfo node : all) {
            if (node.isEditable() && (node.isFocused() || node.isAccessibilityFocused())) {
                return node;
            }
        }
        return null;
    }

    /**
     * Melhor elemento clicável cujo texto/descrição contém o termo.
     * Exclui campo editável (lição da 0.3: o campo de busca contém o termo).
     */
    public AccessibilityNodeInfo findClickableByText(AccessibilityNodeInfo root, String text) {
        String needle = normalize(text);
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        AccessibilityNodeInfo best = null;
        int bestScore = -1;
        for (AccessibilityNodeInfo node : all) {
            if (node.isEditable()) continue;
            String label = nodeLabelNorm(node);
            if (label.isEmpty() || !label.contains(needle)) continue;
            if (label.startsWith("menu for") || label.startsWith("menu de")) continue;
            if (!hasClickableAncestor(node)) continue;
            int score = 10;
            if (label.equals(needle)) score += 80;
            else {
                // "e | e" (tecla do teclado na tela) tem que vencer "espaco".
                for (String part : label.split("\\|")) {
                    if (part.trim().equals(needle)) score += 70;
                }
                if (label.startsWith(needle)) score += 30;
                score -= Math.min(20, label.length() / 12);
            }
            if (label.contains(", button,")) score += 20;
            Rect b = new Rect();
            node.getBoundsInScreen(b);
            if (b.width() < 24 || b.height() < 16) continue;
            if (score > bestScore) { bestScore = score; best = node; }
        }
        return best;
    }

    /** Screenshot JPEG reduzido em base64 (limite ~450 KB), bloqueante. */
    public org.json.JSONObject screenshotJpeg(int maxWidth) throws Exception {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final Bitmap[] holder = new Bitmap[1];
        final String[] error = {null};
        boolean wasVisible = overlayButton != null;
        handler.post(() -> {
            if (wasVisible && overlayButton != null) overlayButton.setVisibility(View.INVISIBLE);
            handler.postDelayed(() -> {
                try {
                    takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(ScreenshotResult result) {
                            try {
                                HardwareBuffer buffer = result.getHardwareBuffer();
                                Bitmap hw = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                                holder[0] = hw == null ? null : hw.copy(Bitmap.Config.ARGB_8888, false);
                                buffer.close();
                                if (holder[0] == null) error[0] = "screenshot vazio";
                            } catch (Exception e) {
                                error[0] = "screenshot falhou: " + e.getMessage();
                            } finally {
                                if (wasVisible && overlayButton != null) {
                                    overlayButton.setVisibility(View.VISIBLE);
                                }
                                latch.countDown();
                            }
                        }

                        @Override
                        public void onFailure(int errorCode) {
                            error[0] = "screenshot recusado pelo sistema, código " + errorCode
                                    + " (vídeo com DRM pode vir preto/recusado)";
                            if (wasVisible && overlayButton != null) {
                                overlayButton.setVisibility(View.VISIBLE);
                            }
                            latch.countDown();
                        }
                    });
                } catch (Exception e) {
                    error[0] = "screenshot exceção: " + e.getMessage();
                    if (wasVisible && overlayButton != null) overlayButton.setVisibility(View.VISIBLE);
                    latch.countDown();
                }
            }, 300);
        });
        if (!latch.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new Exception("screenshot não respondeu em 10s");
        }
        if (error[0] != null) throw new Exception(error[0]);
        Bitmap bmp = holder[0];
        int width = Math.min(Math.max(320, maxWidth), 1280);
        int quality = 70;
        byte[] jpeg = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            Bitmap scaled = bmp;
            if (bmp.getWidth() > width) {
                int height = Math.max(1, bmp.getHeight() * width / bmp.getWidth());
                scaled = Bitmap.createScaledBitmap(bmp, width, height, true);
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out);
            jpeg = out.toByteArray();
            if (jpeg.length <= 450 * 1024) {
                org.json.JSONObject data = new org.json.JSONObject();
                data.put("format", "jpeg");
                data.put("width", scaled.getWidth());
                data.put("height", scaled.getHeight());
                data.put("bytes", jpeg.length);
                data.put("base64", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP));
                return data;
            }
            width = width * 3 / 4;
            quality = Math.max(30, quality - 15);
        }
        throw new Exception("screenshot grande demais mesmo reduzido ("
                + (jpeg == null ? 0 : jpeg.length) + " bytes)");
    }

    // ---------- salvar em Downloads/TVBridge e Pictures/TVBridge ----------

    private String stamp() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
    }

    private String saveText(String content) {
        try {
            ContentValues values = new ContentValues();
            String name = "tvbridge-" + stamp() + ".txt";
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TVBridge");
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return "(falhou)";
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            return "Downloads/TVBridge/" + name;
        } catch (Exception ex) {
            return "(falhou: " + ex.getMessage() + ")";
        }
    }

    private String savePng(Bitmap bmp) {
        try {
            ContentValues values = new ContentValues();
            String name = "tvbridge-" + stamp() + ".png";
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/TVBridge");
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return "(falhou)";
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            return "Pictures/TVBridge/" + name;
        } catch (Exception ex) {
            return "(falhou: " + ex.getMessage() + ")";
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
