package com.henrique.tvbridge;

import android.accessibilityservice.InputMethod;
import android.annotation.TargetApi;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;

/**
 * The focused editor as the accessibility input method sees it (flagInputMethodEditor).
 * Android 13+ only; see {@link TvTextScreen#editor}.
 */
@TargetApi(33)
final class ImeEditor implements TextTyper.Editor {
    /** Enough for the longest text type_text writes, in UTF-16 units. */
    private static final int WINDOW = TextTyper.MAX_LENGTH * 2;

    private final InputMethod.AccessibilityInputConnection connection;
    private final EditorInfo info;

    private ImeEditor(InputMethod.AccessibilityInputConnection connection, EditorInfo info) {
        this.connection = connection;
        this.info = info;
    }

    static ImeEditor open(TvAccessibilityService svc) throws Exception {
        InputMethod method = svc.getInputMethod();
        if (method == null) throw new Exception("the accessibility input method is not active");
        InputMethod.AccessibilityInputConnection connection =
                method.getCurrentInputStarted() ? method.getCurrentInputConnection() : null;
        EditorInfo info = method.getCurrentInputEditorInfo();
        // TYPE_NULL: not a text editor, only something that listens to keys.
        if (connection == null || info == null || info.inputType == InputType.TYPE_NULL) {
            throw new Exception("no focused text editor");
        }
        return new ImeEditor(connection, info);
    }

    @Override
    public boolean password() {
        int kind = info.inputType & (InputType.TYPE_MASK_CLASS | InputType.TYPE_MASK_VARIATION);
        return kind == (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                || kind == (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                || kind == (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
                || kind == (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
    }

    @Override
    public TextTyper.Surrounding read() {
        SurroundingText around = connection.getSurroundingText(WINDOW, WINDOW, 0);
        if (around == null) return null;
        return new TextTyper.Surrounding(around.getText().toString(),
                around.getSelectionStart(), around.getSelectionEnd(), around.getOffset());
    }

    @Override
    public void commit(String text) {
        connection.commitText(text, 1, null);
    }

    @Override
    public void delete(int before, int after) {
        connection.deleteSurroundingText(before, after);
    }

    @Override
    public void select(int start, int end) {
        connection.setSelection(start, end);
    }

    @Override
    public boolean action() {
        int action = info.imeOptions & EditorInfo.IME_MASK_ACTION;
        if (action == EditorInfo.IME_ACTION_UNSPECIFIED || action == EditorInfo.IME_ACTION_NONE) {
            return false;
        }
        connection.performEditorAction(action);
        return true;
    }

    @Override
    public void enter() {
        connection.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
        connection.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
    }
}
