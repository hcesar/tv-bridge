package com.henrique.tvbridge;

import java.util.ArrayList;
import java.util.List;

/** Host tests for the gate screens and the abort on a key press (tools/test_guard.sh). */
public class GuardTest {
    private static int checks;

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    private static Gate.Node label(String text) {
        return new Gate.Node(text, null, false, false);
    }

    private static String type(Gate.Node... nodes) {
        List<Gate.Node> list = new ArrayList<>();
        for (Gate.Node node : nodes) list.add(node);
        Gate.Found found = Gate.screen(list);
        return found == null ? null : found.type;
    }

    public static void main(String[] args) throws Exception {
        screens();
        purchases();
        keys();
        abort();
        System.out.println("GuardTest: " + checks + " checks passed");
    }

    private static void screens() {
        for (String text : new String[]{"Who's watching?", "Who’s Watching?",
                "Quem está assistindo?", "Escolha um perfil"}) {
            check("profile".equals(type(label(text))), text);
        }
        check("pin".equals(type(label("Enter your PIN"))), "pin keypad");
        check("pin".equals(type(label("Profile PIN"), new Gate.Node("", null, true, true))),
                "pin field");
        check("login".equals(type(new Gate.Node("••••", null, true, true))), "password field");
        check("login".equals(type(label("Sign in to continue"))), "login");
        check("purchase".equals(type(label("Confirm your purchase"))), "checkout");
        check("purchase".equals(type(label("Escolha seu plano"))), "plan");
        // Ordinary catalogue, detail, menu and search screens.
        check(type(label("Sign in"), label("Buy"), label("Home"), label("My List"),
                label("Manage profiles"), label("Switch profile")) == null, "catalogue");
        check(type(label("Assine para assistir"), label("Comprar")) == null, "detail page");
        check(type(label("Who's Watching"), new Gate.Node("who's", null, true, false)) == null,
                "search results");
        check(type(new Gate.Node("enter your password", null, true, false)) == null,
                "typed text is not a screen");
        check(type(label("The man who is watching the house and will not stop looking")) == null,
                "synopsis");
    }

    private static void purchases() {
        for (String text : new String[]{"Buy", "Rent", "Rent, button", "Buy HD $9.99",
                "Buy now", "Comprar", "Alugar por R$ 9,90", "Assinar", "Assine para assistir",
                "Subscribe to watch", "Buy or rent", "Start your free trial",
                "Comprar | Comprar filme"}) {
            check(Gate.isPurchaseAction(text, "com.amazon.avod"), text);
        }
        for (String text : new String[]{"Play", "Assistir", "Buy Me Love", "Rental Family",
                "Subscriptions", "Meus aluguéis", "Trailer"}) {
            check(!Gate.isPurchaseAction(text, "com.amazon.avod"), text);
        }
        check(!Gate.isPurchaseAction("Subscribe", "com.google.android.youtube.tv"), "channel");
        check(Gate.isPurchaseAction("Buy", "com.google.android.youtube.tv"), "youtube buy");
    }

    private static void keys() {
        int keyboard = 0x101;
        check(Abort.fromPerson(19, 103, 3, keyboard), "bluetooth remote");
        check(Abort.fromPerson(19, 0, -1, 0x02000001), "HDMI-CEC remote");
        check(Abort.fromPerson(19, 0, 5, keyboard), "device without scan code");
        check(!Abort.fromPerson(19, 0, -1, keyboard), "injected");
        try (Abort.AutoCloseableKey own = Abort.ownKeys(23)) {
            check(!Abort.fromPerson(23, 0, 5, keyboard), "our key on a real device id");
            check(Abort.fromPerson(23, 353, 5, keyboard), "the person's OK meanwhile");
        }
    }

    private static void abort() throws Exception {
        check(!Abort.userKey(), "nothing running");
        Abort.check();

        long queued = Abort.generation();
        Abort.begin(queued);
        Thread person = new Thread(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {}
            Abort.userKey();
        });
        person.start();
        long start = System.nanoTime();
        try {
            Abort.sleep(10000);
            check(false, "sleep not interrupted");
        } catch (Abort.Aborted expected) {
            check((System.nanoTime() - start) / 1_000_000 < 5000, "woke at once");
        }
        Abort.end();
        person.join();

        Abort.begin(queued); // Received before the key press.
        check(Abort.aborted(), "queued batch stops too");
        Abort.end();
        Abort.begin(Abort.generation());
        check(!Abort.aborted(), "a later batch starts clean");
        Abort.end();
    }
}
