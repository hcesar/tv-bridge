package com.henrique.tvbridge;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {{name}} substitution in one string value of an already parsed shortcut step. */
final class ShortcutParams {
    private ShortcutParams() {}

    /**
     * One pass: a value that itself contains {{other}} is inserted as it is.
     * Placeholders without a parameter stay in the text.
     */
    static String substitute(String template, Map<String, String> params) {
        if (params.isEmpty() || !template.contains("{{")) return template;
        StringBuilder names = new StringBuilder();
        for (String name : params.keySet()) {
            if (names.length() > 0) names.append('|');
            names.append(Pattern.quote(name));
        }
        Matcher m = Pattern.compile("\\{\\{(" + names + ")\\}\\}").matcher(template);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(params.get(m.group(1))));
        }
        m.appendTail(out);
        return out.toString();
    }
}
