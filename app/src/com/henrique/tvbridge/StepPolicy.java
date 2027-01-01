package com.henrique.tvbridge;

import org.json.JSONObject;

import java.util.Locale;

/** The optional expect / retry / onFail of one shortcut step. */
final class StepPolicy {
    static final int MAX_RETRY = 5;
    static final long RETRY_DELAY_MS = 1000;

    /** wait_for conditions that must hold after the step; null when not given. */
    final JSONObject expect;
    final int retry;
    final boolean continueOnFail;
    /** Whether the step uses any of the three fields. */
    final boolean declared;

    private StepPolicy(JSONObject expect, int retry, boolean continueOnFail, boolean declared) {
        this.expect = expect;
        this.retry = retry;
        this.continueOnFail = continueOnFail;
        this.declared = declared;
    }

    /** Validates a step, on save and again before running (after {{params}}). */
    static StepPolicy of(JSONObject step) throws Exception {
        JSONObject expect = null;
        if (step.has("expect")) {
            expect = step.optJSONObject("expect");
            if (expect == null) throw new Exception("expect must be an object of wait_for conditions");
            try {
                new WaitFor(null, expect);
            } catch (IllegalArgumentException e) {
                throw new Exception("expect: " + e.getMessage());
            }
        }
        int retry = 0;
        if (step.has("retry")) {
            Object value = step.get("retry");
            if (!(value instanceof Integer || value instanceof Long)
                    || ((Number) value).longValue() < 0 || ((Number) value).longValue() > MAX_RETRY) {
                throw new Exception("retry must be an integer from 0 to " + MAX_RETRY);
            }
            retry = ((Number) value).intValue();
        }
        boolean continueOnFail = false;
        if (step.has("onFail")) {
            Object value = step.get("onFail");
            if (!"stop".equals(value) && !"continue".equals(value)) {
                throw new Exception("onFail must be \"stop\" or \"continue\" (use retry to try again)");
            }
            continueOnFail = "continue".equals(value);
        }
        if (step.has("userConfirmed")) {
            throw new Exception("userConfirmed is not allowed inside a shortcut");
        }
        String cmd = step.optString("cmd");
        if ("experiment".equals(cmd)) throw new Exception("experiment is a top-level command only");
        boolean typingKey = "key".equals(cmd) && step.optString("key").toLowerCase(Locale.ROOT)
                .matches("[0-9]+|[a-z]|space|delete|enter");
        if (retry > 0 && (typingKey || "type_prime_grid".equals(cmd)
                || "type_text".equals(cmd) || "type_keyboard".equals(cmd)
                || "type_on_keyboard".equals(cmd))) {
            throw new Exception("retry is not allowed on " + cmd
                    + " typing: it could type twice. Use ensure_text");
        }
        return new StepPolicy(expect, retry, continueOnFail,
                step.has("expect") || step.has("retry") || step.has("onFail"));
    }
}
