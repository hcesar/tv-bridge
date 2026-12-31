package com.henrique.tvbridge;

import org.json.JSONObject;

/** A failure with a machine-readable code and extra fields for the command result. */
final class CommandError extends Exception {
    static final String ABORTED = "aborted_by_user";
    static final String NEEDS_USER = "needs_user";

    final String code;
    /** Merged into the result object. */
    final JSONObject fields;

    CommandError(String code, String message, JSONObject fields) {
        super(message);
        this.code = code;
        this.fields = fields;
    }

    static JSONObject describe(Gate.Found found, String packageName) throws Exception {
        return new JSONObject().put("type", found.type).put("detected", found.detected)
                .put("package", packageName == null ? JSONObject.NULL : packageName)
                .put("ask", found.question());
    }

    static CommandError needsUser(Gate.Found found, String packageName) throws Exception {
        return new CommandError(NEEDS_USER, found.message(),
                new JSONObject().put("needsUser", describe(found, packageName)));
    }
}
