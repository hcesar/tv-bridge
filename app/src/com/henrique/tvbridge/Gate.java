package com.henrique.tvbridge;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Screens that automation must not cross on its own: profile picker, PIN, login and
 * purchase. Deliberately conservative: screen gates need a heading-like phrase (at the
 * start of a short label) or a password field, never a lone "Sign in" or "Buy" button.
 * Buy/rent/subscribe buttons are refused only as the target of a click.
 *
 * No Android classes here, so it is tested on the JVM.
 */
final class Gate {
    static final String PROFILE = "profile";
    static final String PIN = "pin";
    static final String LOGIN = "login";
    static final String PURCHASE = "purchase";

    /** One node of the screen. */
    static final class Node {
        final String text;
        final String desc;
        final boolean editable;
        final boolean password;

        Node(CharSequence text, CharSequence desc, boolean editable, boolean password) {
            this.text = text == null ? "" : text.toString();
            this.desc = desc == null ? "" : desc.toString();
            this.editable = editable;
            this.password = password;
        }
    }

    static final class Found {
        final String type;
        /** The phrase or button that matched; never anything typed. */
        final String detected;

        Found(String type, String detected) {
            this.type = type;
            this.detected = detected;
        }

        String question() {
            switch (type) {
                case PROFILE: return "Ask the person which profile to use.";
                case PIN: return "Ask the person to enter the PIN, or what to do. Never type it on your own.";
                case LOGIN: return "Ask the person to sign in. Never enter credentials on your own.";
                default: return "Tell the person this needs a purchase or subscription. Never buy, rent or subscribe.";
            }
        }

        String message() {
            return "needs_user: " + type + " detected (" + detected + "). " + question();
        }
    }

    private static final String[] PROFILE_PHRASES = {
            "who's watching", "who is watching", "whos watching", "quem esta assistindo",
            "quem vai assistir", "choose a profile", "choose your profile", "select a profile",
            "select your profile", "escolha um perfil", "escolha o perfil", "escolha seu perfil",
            "selecione um perfil", "selecione o perfil", "selecione seu perfil"};
    private static final String[] PIN_PHRASES = {
            "enter pin", "enter your pin", "enter profile pin", "enter your profile pin",
            "enter parental pin", "enter your parental", "digite o pin", "digite seu pin",
            "digite o seu pin", "insira o pin", "insira seu pin", "informe o pin",
            "informe seu pin"};
    private static final String[] LOGIN_PHRASES = {
            "sign in to continue", "log in to continue", "sign in to your account",
            "log in to your account", "enter your password", "enter your email",
            "digite sua senha", "insira sua senha", "digite seu e-mail", "insira seu e-mail",
            "entre na sua conta", "faca login para continuar", "inicie sessao para continuar",
            "activate your device", "ative seu dispositivo", "ative o seu dispositivo",
            "register your device", "registre seu dispositivo"};
    private static final String[] CHECKOUT_PHRASES = {
            "confirm purchase", "confirm your purchase", "confirmar compra", "confirme sua compra",
            "complete purchase", "finalizar compra", "concluir compra", "payment method",
            "forma de pagamento", "metodo de pagamento", "add a payment",
            "adicionar forma de pagamento", "choose your plan", "choose a plan",
            "escolha seu plano", "escolha um plano", "confirm and pay", "confirmar e pagar"};

    private static final Pattern BUY_VERB = Pattern.compile(
            "^(buy|rent|purchase|subscribe|pre-order|comprar|compre|alugar|alugue|assinar|assine)"
            + "($|[ ,:!.]+(\\$|r\\$|us\\$|€|£|[0-9]|now|hd\\b|sd\\b|uhd|4k|movie|film|season|episode|"
            + "button|botao|to |or |for |agora|ja\\b|filme|temporada|episodio|por |para |ou ))");
    private static final Pattern BUY_PHRASE = Pattern.compile(
            "^(start (your )?(free trial|subscription)|comecar (o )?(teste|periodo) gratis|"
            + "iniciar (o )?(teste|periodo) gratis|get premium|upgrade plan|order now)\\b");

    private Gate() {}

    static String normalize(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .replaceAll("[\\u2066-\\u2069\\u200e\\u200f\\ufeff]", "")
                .replace('’', '\'')
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    /** The phrase that starts this label, when the label is short enough to be a heading. */
    private static String heading(String label, String[] phrases) {
        for (String phrase : phrases) {
            if (!label.startsWith(phrase) || label.length() > phrase.length() + 30) continue;
            if (label.length() == phrase.length()
                    || !Character.isLetterOrDigit(label.charAt(phrase.length()))) return phrase;
        }
        return null;
    }

    /** The gate this screen is, or null. */
    static Found screen(List<Node> nodes) {
        boolean password = false;
        boolean editable = false;
        boolean pinWord = false;
        String profile = null;
        String pin = null;
        String login = null;
        String checkout = null;
        for (Node node : nodes) {
            password |= node.password;
            editable |= node.editable;
            // What was typed in a field says nothing about which screen this is.
            for (String raw : new String[]{node.editable ? "" : node.text, node.desc}) {
                String label = normalize(raw);
                if (label.isEmpty()) continue;
                if (label.matches("(?s).*\\bpin\\b.*")) pinWord = true;
                if (profile == null) profile = heading(label, PROFILE_PHRASES);
                if (pin == null) pin = heading(label, PIN_PHRASES);
                if (login == null) login = heading(label, LOGIN_PHRASES);
                if (checkout == null) checkout = heading(label, CHECKOUT_PHRASES);
            }
        }
        if (checkout != null) return new Found(PURCHASE, checkout);
        if (pin != null) return new Found(PIN, pin);
        if (password) return new Found(pinWord ? PIN : LOGIN, "password field");
        if (login != null) return new Found(LOGIN, login);
        // A search screen may list a title with these words; a profile picker has no field.
        if (profile != null && !editable) return new Found(PROFILE, profile);
        return null;
    }

    /** Whether activating a control with this label would buy, rent or subscribe. */
    static boolean isPurchaseAction(String label, String packageName) {
        boolean youtube = packageName != null && packageName.contains("youtube");
        for (String part : label.split("\\|")) {
            String text = normalize(part);
            if (text.isEmpty() || text.length() > 60) continue;
            // On YouTube "Subscribe" follows a channel, at no cost.
            if (youtube && (text.equals("subscribe") || text.startsWith("subscribe to "))) continue;
            if (BUY_VERB.matcher(text).find() || BUY_PHRASE.matcher(text).find()) return true;
        }
        return false;
    }
}
